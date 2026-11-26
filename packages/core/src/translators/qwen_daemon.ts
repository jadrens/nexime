import { existsSync } from "node:fs";
import net from "node:net";
import type { NeximeTranslator, RichCandidate, TranslationContext } from "@nexime/sdk";

interface QwenDaemonResponse {
  ok: boolean;
  candidates?: string[];
  segments?: string[];
  ms?: number;
  error?: string;
}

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
  private lastWarmupAt = 0;
  public lastLatencyMs: number | undefined;
  public lastSegments: string[] | undefined;

  constructor(options?: { socketPath?: string; debounceMs?: number; timeoutMs?: number }) {
    const xdg = process.env.XDG_RUNTIME_DIR || `/run/user/${process.getuid?.() ?? 1000}`;
    this.socketPath =
      options?.socketPath || process.env.QWEN_PINYIN_SOCK || `${xdg}/qwen-pinyin.sock`;
    this.debounceMs =
      options?.debounceMs ?? (Number(process.env.QWEN_PINYIN_DEBOUNCE_MS) || 220);
    this.timeoutMs =
      options?.timeoutMs ?? (Number(process.env.QWEN_PINYIN_TIMEOUT_MS) || 1200);
  }

  getSocketPath(): string {
    return this.socketPath;
  }

  isSocketPresent(): boolean {
    return existsSync(this.socketPath);
  }

  async translate(ctx: TranslationContext): Promise<RichCandidate[]> {
    const seg = ctx.segments[0];
    if (!seg || (seg.tag !== "pinyin" && seg.tag !== "shuangpin")) {
      return [];
    }
    if (seg.auxFilter || seg.raw.includes("[") || seg.raw.includes("`")) {
      return [];
    }
    if (seg.raw.replace(/'/g, "").length < 2) {
      return [];
    }
    if (!seg.expandedPinyin || !existsSync(this.socketPath)) {
      return [];
    }

    const isShuangpin = seg.tag === "shuangpin";
    const expectedChars =
      seg.syllables?.length ?? seg.expandedPinyin.split("'").filter(Boolean).length;
    if (isShuangpin && expectedChars <= 1) {
      return [];
    }
    if (expectedChars >= 2) {
      this.triggerWarmupIfNeeded();
    }

    // 220ms pause-debounce + AbortSignal check so active fast keystrokes run in <1ms with zero GPU load
    if (this.debounceMs > 0) {
      const ok = await sleepWithAbort(this.debounceMs, ctx.signal);
      if (!ok) return [];
    }
    if (ctx.signal.aborted) return [];

    const resp = await this.queryDaemon(
      {
        op: "predict",
        ctx: ctx.surroundingCtx || "",
        py: seg.expandedPinyin,
        top_k: 5,
        hybrid: true,
        typo_tolerant: ctx.typoTolerant,
      },
      ctx.signal
    );

    if (!resp || !resp.ok || !Array.isArray(resp.candidates) || ctx.signal.aborted) {
      return [];
    }

    const ms = typeof resp.ms === "number" ? Math.round(resp.ms) : undefined;
    this.lastLatencyMs = ms;
    this.lastSegments = resp.segments;

    const out: RichCandidate[] = [];
    for (let i = 0; i < resp.candidates.length; i++) {
      const word = resp.candidates[i];
      if (!word || typeof word !== "string") continue;

      const charLen = Array.from(word).length;
      if (charLen === 0) continue;

      let score: number;
      let consumedSyllables: number | undefined;

      if (expectedChars === 1) {
        if (charLen === 1) {
          score = i === 0 ? 196 : 184 - i * 4;
          consumedSyllables = 1;
        } else if (!isShuangpin && charLen <= 3) {
          const base = i === 0 ? 196 : 184 - i * 4;
          score = base - 35;
          consumedSyllables = 1;
        } else {
          continue;
        }
      } else if (expectedChars >= 2) {
        const baseScore = i === 0 ? 205 : i === 1 ? 194 : 175 - i * 4;
        if (charLen === expectedChars) {
          score = baseScore;
          consumedSyllables = expectedChars;
        } else if (charLen < expectedChars) {
          score = baseScore - 55;
          consumedSyllables = charLen;
        } else if (charLen <= expectedChars + 2) {
          score = baseScore - 35;
          consumedSyllables = expectedChars;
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

  private triggerWarmupIfNeeded(): void {
    const now = Date.now();
    if (now - this.lastWarmupAt < 25_000) return;
    this.lastWarmupAt = now;
    try {
      const sock = net.createConnection(this.socketPath);
      const cleanup = () => {
        clearTimeout(timer);
        sock.destroy();
      };
      const timer = setTimeout(cleanup, 3000);
      timer.unref?.();
      sock.unref?.();
      sock.once("connect", () => {
        sock.write('{"op":"warmup"}\n');
      });
      sock.once("data", cleanup);
      sock.once("error", () => {
        this.lastWarmupAt = 0;
        cleanup();
      });
      sock.once("close", cleanup);
    } catch {
      this.lastWarmupAt = 0;
    }
  }

  private queryDaemon(
    payload: Record<string, unknown>,
    signal: AbortSignal
  ): Promise<QwenDaemonResponse | null> {
    return new Promise((resolve) => {
      if (signal.aborted) {
        resolve(null);
        return;
      }

      let settled = false;
      let buf = "";
      const sock = net.createConnection(this.socketPath);

      const finish = (val: QwenDaemonResponse | null) => {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        signal.removeEventListener("abort", onAbort);
        sock.destroy();
        resolve(val);
      };

      const onAbort = () => finish(null);
      signal.addEventListener("abort", onAbort, { once: true });

      const timer = setTimeout(() => {
        finish(null);
      }, this.timeoutMs);

      sock.on("connect", () => {
        if (signal.aborted) {
          finish(null);
          return;
        }
        sock.write(JSON.stringify(payload) + "\n");
      });

      sock.on("data", (chunk) => {
        buf += chunk.toString("utf8");
        const nl = buf.indexOf("\n");
        if (nl !== -1) {
          const line = buf.slice(0, nl).trim();
          try {
            finish(JSON.parse(line) as QwenDaemonResponse);
          } catch {
            finish(null);
          }
        }
      });

      sock.on("error", () => finish(null));
      sock.on("close", () => finish(null));
    });
  }
}
