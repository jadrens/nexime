import { existsSync } from "node:fs";
import net from "node:net";
import type { NeximeTranslator, RichCandidate, TranslationContext } from "@nexime/sdk";
import type { QwenDevice } from "../config";
import { VALID_SYLLABLES } from "../schemas";

interface QwenDaemonResponse {
  ok: boolean;
  candidates?: string[];
  segments?: string[];
  ms?: number;
  error?: string;
}

const MAX_DAEMON_RESPONSE_CHARS = 262_144;

function sleepWithAbort(ms: number, signal: AbortSignal): Promise<boolean> {
  if (signal.aborted) return Promise.resolve(false);
  return new Promise((resolve) => {
    const onAbort = () => {
      clearTimeout(timer);
      resolve(false);
    };
    const timer = setTimeout(() => {
      signal.removeEventListener("abort", onAbort);
      resolve(!signal.aborted);
    }, ms);
    signal.addEventListener("abort", onAbort, { once: true });
  });
}

export class QwenDaemonTranslator implements NeximeTranslator {
  readonly name = "qwen_daemon";
  readonly mode = "async" as const;
  readonly priority = 95;
  readonly timeoutMs: number;

  private socketPath: string;
  private debounceMs: number;
  private lastWarmupAt = new Map<string, number>();
  private activeCleanups = new Set<() => void>();
  private latencyByCtx = new WeakMap<TranslationContext, number>();
  public lastLatencyMs: number | undefined;
  public lastSegments: string[] | undefined;

  constructor(options?: { socketPath?: string; debounceMs?: number; timeoutMs?: number }) {
    const xdg = process.env.XDG_RUNTIME_DIR || `/run/user/${process.getuid?.() ?? 1000}`;
    this.socketPath =
      options?.socketPath || process.env.QWEN_PINYIN_SOCK || `${xdg}/qwen-pinyin.sock`;

    const envDebounce =
      process.env.QWEN_PINYIN_DEBOUNCE_MS !== undefined &&
      process.env.QWEN_PINYIN_DEBOUNCE_MS.trim() !== ""
        ? Number(process.env.QWEN_PINYIN_DEBOUNCE_MS)
        : NaN;
    this.debounceMs =
      options?.debounceMs ??
      (Number.isFinite(envDebounce) && envDebounce >= 0 ? envDebounce : 220);

    const envTimeout =
      process.env.QWEN_PINYIN_TIMEOUT_MS !== undefined &&
      process.env.QWEN_PINYIN_TIMEOUT_MS.trim() !== ""
        ? Number(process.env.QWEN_PINYIN_TIMEOUT_MS)
        : NaN;
    this.timeoutMs =
      options?.timeoutMs ??
      (Number.isFinite(envTimeout) && envTimeout > 0 ? envTimeout : 1200);
  }

  getSocketPath(): string {
    return this.socketPath;
  }

  isSocketPresent(): boolean {
    return existsSync(this.socketPath);
  }

  getLatencyForContext(ctx: TranslationContext): number | undefined {
    return this.latencyByCtx.get(ctx);
  }

  close(): void {
    for (const cleanup of Array.from(this.activeCleanups)) {
      try {
        cleanup();
      } catch {
        // ignore
      }
    }
    this.activeCleanups.clear();
  }

  async translate(
    ctx: TranslationContext,
    options?: { hintCandidates?: string[]; device?: QwenDevice }
  ): Promise<RichCandidate[]> {
    const seg = ctx.segments[0];
    if (
      !seg ||
      (seg.tag !== "pinyin" && seg.tag !== "shuangpin" && seg.tag !== "chiboard")
    ) {
      return [];
    }
    const isChiboard = ctx.schemaId === "chiboard" || seg.tag === "chiboard";
    if (!isChiboard && (seg.auxFilter || seg.raw.includes("[") || seg.raw.includes("`"))) {
      return [];
    }
    if (!isChiboard && seg.raw.replace(/'/g, "").length < 2) {
      return [];
    }
    if (!isChiboard && !seg.expandedPinyin) {
      return [];
    }
    if (!existsSync(this.socketPath)) {
      return [];
    }

    const isShuangpin = seg.tag === "shuangpin";
    const syls = isChiboard
      ? []
      : seg.syllables && seg.syllables.length > 0
        ? seg.syllables
        : (seg.expandedPinyin || "").split("'").filter(Boolean);
    const rawSpanCount = isChiboard ? Math.max(1, seg.raw.length) : (seg.spans?.length ?? syls.length);
    const rawCompact = seg.raw.replace(/'/g, "").toLowerCase();
    const allInitials = /^[bpmfdtnlgkhjqxrzcsyw]+$/.test(rawCompact);

    let queryPy = isChiboard ? seg.raw : syls.join("'");
    let expectedChars = isChiboard ? Math.max(2, Math.ceil(rawCompact.length / 3)) : syls.length;
    let jianpinFallbackMode = false;

    if (!isChiboard && isShuangpin && syls.length <= 1) {
      if (rawCompact.length === 2 && allInitials) {
        queryPy = `${rawCompact[0]}'${rawCompact[1]}`;
        expectedChars = 2;
        jianpinFallbackMode = true;
      } else {
        return [];
      }
    } else if (
      !isChiboard &&
      isShuangpin &&
      allInitials &&
      syls.slice(0, -1).some((s) => !VALID_SYLLABLES.has(s))
    ) {
      queryPy = Array.from(rawCompact).join("'");
      expectedChars = rawCompact.length;
      jianpinFallbackMode = true;
    }

    const scheme = isChiboard ? "chiboard" : ctx.schemaId || "quanpin";
    if (expectedChars >= 2 || isChiboard) {
      this.triggerWarmupIfNeeded(scheme, options?.device);
    }

    // Pause-debounce (140ms snappy streaming in Chiboard mode, 220ms in standard 4-scheme mode)
    const effDebounceMs = isChiboard ? Math.min(this.debounceMs, 140) : this.debounceMs;
    if (effDebounceMs > 0) {
      const ok = await sleepWithAbort(effDebounceMs, ctx.signal);
      if (!ok) return [];
    }
    if (ctx.signal.aborted) return [];

    const hintCandidates =
      !isChiboard && Array.isArray(options?.hintCandidates)
        ? options.hintCandidates
            .filter((h): h is string => typeof h === "string" && h.trim().length > 0)
            .slice(0, 4)
        : [];

    const payload: Record<string, unknown> = {
      op: "predict",
      ctx: ctx.surroundingCtx || "",
      py: queryPy,
      scheme,
      device: options?.device,
      top_k: isChiboard ? 4 : 5,
      hybrid: !isChiboard,
      typo_tolerant: ctx.typoTolerant,
    };
    if (hintCandidates.length > 0) {
      payload.hint_candidates = hintCandidates;
    }

    const resp = await this.queryDaemon(payload, ctx.signal);

    if (!resp || !resp.ok || !Array.isArray(resp.candidates) || ctx.signal.aborted) {
      return [];
    }

    const ms =
      typeof resp.ms === "number" && Number.isFinite(resp.ms) ? Math.round(resp.ms) : undefined;
    this.lastLatencyMs = ms;
    if (ms !== undefined) {
      this.latencyByCtx.set(ctx, ms);
    }
    this.lastSegments = Array.isArray(resp.segments) ? resp.segments : undefined;

    const out: RichCandidate[] = [];
    for (let i = 0; i < resp.candidates.length; i++) {
      const word = resp.candidates[i];
      if (!word || typeof word !== "string") continue;
      // In standard 4-scheme mode reject Latin hallucinations; in Chiboard mode allow mixed ZH-EN sentences!
      if (!isChiboard && /[A-Za-z]/.test(word)) continue;

      const charLen = Array.from(word).length;
      if (charLen === 0) continue;

      if (isChiboard) {
        out.push({
          id: `chiboard_${i}_${word}`,
          text: word,
          comment: i === 0 ? "整句" : "",
          badges: i === 0 ? [{ text: "AI整句", tone: "ai" }] : undefined,
          score: 265 - i * 8,
          source: "qwen_daemon",
          consumedSyllables: rawSpanCount,
        });
        continue;
      }

      let score: number;
      let consumedSyllables: number | undefined;

      if (expectedChars === 1) {
        if (charLen === 1) {
          score = i === 0 ? 196 : 184 - i * 4;
          consumedSyllables = rawSpanCount;
        } else if (!isShuangpin && charLen <= 3) {
          const base = i === 0 ? 196 : 184 - i * 4;
          score = base - 20;
          consumedSyllables = rawSpanCount;
        } else {
          continue;
        }
      } else if (expectedChars >= 2) {
        const baseScore =
          jianpinFallbackMode && rawSpanCount === 1
            ? i === 0
              ? 186
              : 176 - i * 4
            : i === 0
              ? 205
              : i === 1
                ? 194
                : 175 - i * 4;
        if (charLen === expectedChars) {
          score = baseScore;
          consumedSyllables = rawSpanCount;
        } else if (charLen < expectedChars) {
          if (isShuangpin && jianpinFallbackMode) {
            if (rawSpanCount <= 1 || charLen % 2 !== 0) {
              continue;
            }
            score = baseScore - 55;
            consumedSyllables = Math.max(1, Math.min(Math.floor(charLen / 2), rawSpanCount - 1));
          } else {
            if (rawSpanCount <= 1) continue;
            score = baseScore - 55;
            consumedSyllables = Math.max(1, Math.min(charLen, rawSpanCount - 1));
          }
        } else if (charLen <= expectedChars + 3) {
          score = baseScore - 18;
          consumedSyllables = rawSpanCount;
        } else {
          continue;
        }
      } else {
        score = i === 0 ? 205 : i === 1 ? 194 : 175 - i * 4;
      }

      out.push({
        id: `qwen_${i}_${word}`,
        text: word,
        comment: "",
        badges: undefined,
        score,
        source: "qwen_daemon",
        consumedSyllables,
      });
    }

    return out;
  }

  private triggerWarmupIfNeeded(scheme: string, device?: QwenDevice): void {
    if (!existsSync(this.socketPath)) return;
    const key = `${scheme === "chiboard" ? "chiboard" : "pinyin"}:${device ?? "default"}`;
    const now = Date.now();
    if (now - (this.lastWarmupAt.get(key) ?? 0) < 25_000) return;
    this.lastWarmupAt.set(key, now);

    let cleaned = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let sock: net.Socket | null = null;

    const cleanup = () => {
      if (cleaned) return;
      cleaned = true;
      if (timer !== undefined) {
        clearTimeout(timer);
        timer = undefined;
      }
      this.activeCleanups.delete(cleanup);
      if (sock) {
        const s = sock;
        sock = null;
        s.removeAllListeners("connect");
        s.removeAllListeners("data");
        s.removeAllListeners("close");
        try {
          s.destroy();
        } catch {
          // ignore
        }
      }
    };

    try {
      sock = net.createConnection(this.socketPath);
      this.activeCleanups.add(cleanup);
      // Permanent error listener prevents uncaught Socket error events on write/destroy races
      sock.on("error", () => {
        this.lastWarmupAt.delete(key);
        cleanup();
      });
      timer = setTimeout(cleanup, 3000);
      timer.unref?.();
      sock.unref?.();
      sock.once("connect", () => {
        if (cleaned || !sock || sock.destroyed || !sock.writable) {
          cleanup();
          return;
        }
        try {
          sock.write(JSON.stringify({ op: "warmup", scheme, device }) + "\n");
        } catch {
          this.lastWarmupAt.delete(key);
          cleanup();
        }
      });
      sock.once("data", cleanup);
      sock.once("close", cleanup);
    } catch {
      this.lastWarmupAt.delete(key);
      cleanup();
    }
  }

  private queryDaemon(
    payload: Record<string, unknown>,
    signal: AbortSignal
  ): Promise<QwenDaemonResponse | null> {
    return new Promise((resolve) => {
      if (signal.aborted || !existsSync(this.socketPath)) {
        resolve(null);
        return;
      }

      let settled = false;
      let buf = "";
      let timer: ReturnType<typeof setTimeout> | undefined;
      let sock: net.Socket | null = null;

      const finish = (val: QwenDaemonResponse | null) => {
        if (settled) return;
        settled = true;
        if (timer !== undefined) {
          clearTimeout(timer);
          timer = undefined;
        }
        signal.removeEventListener("abort", onAbort);
        this.activeCleanups.delete(abortCleanup);
        if (sock) {
          const s = sock;
          sock = null;
          s.removeAllListeners("connect");
          s.removeAllListeners("data");
          s.removeAllListeners("close");
          try {
            s.destroy();
          } catch {
            // ignore
          }
        }
        resolve(val);
      };

      const onAbort = () => finish(null);
      const abortCleanup = () => finish(null);

      try {
        sock = net.createConnection(this.socketPath);
      } catch {
        resolve(null);
        return;
      }

      this.activeCleanups.add(abortCleanup);
      // Keep error handler attached across the entire socket lifetime
      sock.on("error", () => finish(null));
      sock.setEncoding("utf8");

      signal.addEventListener("abort", onAbort, { once: true });
      if (signal.aborted) {
        finish(null);
        return;
      }

      timer = setTimeout(() => {
        finish(null);
      }, this.timeoutMs);

      sock.once("connect", () => {
        if (settled || signal.aborted || !sock || sock.destroyed || !sock.writable) {
          finish(null);
          return;
        }
        try {
          sock.write(JSON.stringify(payload) + "\n");
        } catch {
          finish(null);
        }
      });

      sock.on("data", (chunk: string | Buffer) => {
        if (settled) return;
        buf += typeof chunk === "string" ? chunk : chunk.toString("utf8");
        if (buf.length > MAX_DAEMON_RESPONSE_CHARS) {
          finish(null);
          return;
        }
        const nl = buf.indexOf("\n");
        if (nl !== -1) {
          const line = buf.slice(0, nl).trim();
          try {
            const parsed = JSON.parse(line);
            if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
              finish(parsed as QwenDaemonResponse);
            } else {
              finish(null);
            }
          } catch {
            finish(null);
          }
        }
      });

      sock.once("close", () => finish(null));
    });
  }
}
