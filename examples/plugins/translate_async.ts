/**
 * Async Bilingual Translator Plugin for Nexime (`千韵`)
 *
 * Demonstrates Phase 1 asynchronous `@nexime/sdk` capabilities:
 *  1. `NeximeTranslator` (`mode: "async"`, `timeoutMs: 1200`) — Triggered via `/tr <text>`
 *     (or `/tr` alone to translate the recent `ctx.surroundingCtx` sentence!).
 *  2. Cancellation & Debounce Discipline — Uses an `AbortSignal`-aware 180ms pause timer
 *     and passes `ctx.signal` directly into `fetch()` so fast typing cancels cleanly with
 *     zero wasted network calls or stale UI updates.
 *  3. Offline Fallback + Optional HTTP API — Ships with an instant offline bilingual developer
 *     glossary out of the box, and seamlessly queries any LibreTranslate or OpenAI-compatible
 *     endpoint when `NEXIME_TRANSLATE_API_URL` is set.
 *  4. Rich Preview Card & Actions — Renders side-by-side source/target preview cards with
 *     one-click Markdown / quoted commit buttons.
 *
 * Install for instant hot-reload:
 *   cp examples/plugins/translate_async.ts ~/.config/nexime/plugins/
 */

import {
  definePlugin,
  type PluginActionContext,
  type RichCandidate,
  type TranslationContext,
} from "@nexime/sdk";

interface TranslationResult {
  sourceText: string;
  translatedText: string;
  sourceLang: "zh" | "en";
  targetLang: "en" | "zh";
  provider: "cache" | "offline_dict" | "remote_api";
  alternatives?: string[];
}

const OFFLINE_PHRASEBOOK: Record<string, { out: string; alts?: string[] }> = {
  你好: { out: "Hello", alts: ["Hi there", "Greetings"] },
  你好世界: { out: "Hello, world!", alts: ["Hello World"] },
  谢谢: { out: "Thank you", alts: ["Thanks a lot", "Much appreciated"] },
  不客气: { out: "You're welcome", alts: ["My pleasure"] },
  早上好: { out: "Good morning" },
  晚安: { out: "Good night" },
  没问题: { out: "Sounds good", alts: ["No problem", "LGTM"] },
  稍等一下: { out: "One moment please", alts: ["Hold on a second"] },
  输入法: { out: "input method engine (IME)", alts: ["input method"] },
  低延迟: { out: "low latency", alts: ["sub-millisecond latency"] },
  热重载: { out: "hot reload", alts: ["live reload"] },
  异步流水线: { out: "asynchronous pipeline", alts: ["async pipeline"] },
  上下文感知: { out: "context-aware", alts: ["contextual"] },
  内存占用: { out: "memory footprint", alts: ["RAM usage"] },
  "hello": { out: "你好", alts: ["您好"] },
  "hello world": { out: "你好，世界！" },
  "thank you": { out: "谢谢", alts: ["非常感谢"] },
  "looks good to me": { out: "我觉得没问题（LGTM）", alts: ["代码看起来不错"] },
  "lgtm": { out: "审阅通过，没问题", alts: ["看起来不错"] },
  "input method": { out: "输入法", alts: ["输入法引擎"] },
  "latency": { out: "延迟", alts: ["响应耗时"] },
  "hot reload": { out: "热重载", alts: ["实时热更新"] },
  "open source": { out: "开源", alts: ["开放源代码"] },
};

const CACHE_MAX_ENTRIES = 128;
const translationCache = new Map<string, TranslationResult>();

const TR_CSS = `
.nx-tr-card {
  font-family: system-ui, -apple-system, sans-serif;
  background: linear-gradient(150deg, rgba(17, 24, 39, 0.96), rgba(15, 23, 42, 0.98));
  border: 1px solid rgba(56, 189, 248, 0.32);
  border-radius: 10px;
  padding: 10px 12px;
  color: #f8fafc;
  min-width: 240px;
}
.nx-tr-meta {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: 10.5px;
  color: #38bdf8;
  text-transform: uppercase;
  letter-spacing: 0.04em;
  margin-bottom: 6px;
}
.nx-tr-src {
  font-size: 11.5px;
  color: #94a3b8;
  margin-bottom: 4px;
  word-break: break-word;
}
.nx-tr-dst {
  font-size: 14px;
  font-weight: 600;
  color: #f1f5f9;
  margin-bottom: 8px;
  word-break: break-word;
}
.nx-tr-btns {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.nx-tr-btn {
  appearance: none;
  border: 1px solid rgba(148, 163, 184, 0.26);
  background: rgba(30, 41, 59, 0.75);
  color: #e2e8f0;
  border-radius: 6px;
  padding: 3px 8px;
  font-size: 11px;
  cursor: pointer;
}
.nx-tr-btn:hover {
  border-color: rgba(56, 189, 248, 0.75);
  background: rgba(14, 116, 144, 0.35);
}
`;

function escapeHtml(s: string): string {
  return s
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

function containsCjk(text: string): boolean {
  return /[\u4e00-\u9fff]/.test(text);
}

function abortableDelay(ms: number, signal: AbortSignal): Promise<boolean> {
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

function putCache(key: string, value: TranslationResult): void {
  if (translationCache.has(key)) {
    translationCache.delete(key);
  }
  translationCache.set(key, value);
  if (translationCache.size > CACHE_MAX_ENTRIES) {
    const oldest = translationCache.keys().next().value;
    if (oldest !== undefined) {
      translationCache.delete(oldest);
    }
  }
}

function lookupOffline(query: string): TranslationResult | null {
  const isZh = containsCjk(query);
  const norm = query.trim().toLowerCase().replace(/[.!?。！？]+$/, "");
  const exact = OFFLINE_PHRASEBOOK[query.trim()] ?? OFFLINE_PHRASEBOOK[norm];
  if (!exact) return null;
  return {
    sourceText: query,
    translatedText: exact.out,
    sourceLang: isZh ? "zh" : "en",
    targetLang: isZh ? "en" : "zh",
    provider: "offline_dict",
    alternatives: exact.alts,
  };
}

function getEnv(name: string): string | undefined {
  const proc = (globalThis as { process?: { env?: Record<string, string | undefined> } }).process;
  return proc?.env?.[name];
}

async function fetchRemoteTranslation(
  query: string,
  signal: AbortSignal
): Promise<TranslationResult | null> {
  const apiUrl = getEnv("NEXIME_TRANSLATE_API_URL");
  if (!apiUrl) return null;

  const isZh = containsCjk(query);
  const sourceLang = isZh ? "zh" : "en";
  const targetLang = isZh ? "en" : "zh";
  const apiKey = getEnv("NEXIME_TRANSLATE_API_KEY");

  const headers: Record<string, string> = {
    "Content-Type": "application/json",
  };
  if (apiKey) {
    headers.Authorization = `Bearer ${apiKey}`;
  }

  // Supports OpenAI-compatible `/v1/chat/completions` OR LibreTranslate `/translate`
  const isChatCompletions = apiUrl.includes("/chat/completions");
  const body = isChatCompletions
    ? {
        model: getEnv("NEXIME_TRANSLATE_MODEL") || "qwen2.5-7b-instruct",
        temperature: 0.1,
        max_tokens: 128,
        messages: [
          {
            role: "system",
            content:
              targetLang === "en"
                ? "Translate the user's Chinese text into natural, concise English. Output only the translation."
                : "将用户的英文翻译成自然、简洁的简体中文，只输出译文。",
          },
          { role: "user", content: query },
        ],
      }
    : {
        q: query,
        source: sourceLang,
        target: targetLang,
        format: "text",
        api_key: apiKey,
      };

  const resp = await fetch(apiUrl, {
    method: "POST",
    headers,
    body: JSON.stringify(body),
    signal,
  });

  if (!resp.ok) return null;
  const data = (await resp.json()) as Record<string, unknown>;

  let translated = "";
  if (typeof data.translatedText === "string") {
    translated = data.translatedText.trim();
  } else if (Array.isArray(data.choices) && data.choices.length > 0) {
    const first = data.choices[0] as { message?: { content?: string } };
    translated = (first.message?.content ?? "").trim();
  }

  if (!translated) return null;
  return {
    sourceText: query,
    translatedText: translated,
    sourceLang,
    targetLang,
    provider: "remote_api",
  };
}

function buildPreviewHtml(res: TranslationResult): string {
  const dirLabel = res.sourceLang === "zh" ? "ZH → EN" : "EN → ZH";
  const providerLabel =
    res.provider === "remote_api"
      ? "Remote API"
      : res.provider === "cache"
        ? "LRU Cache"
        : "Offline Dict";
  const bilingual = `${res.sourceText} (${res.translatedText})`;

  return `<div class="nx-tr-card">
    <div class="nx-tr-meta">
      <span>${escapeHtml(dirLabel)}</span>
      <span>${escapeHtml(providerLabel)}</span>
    </div>
    <div class="nx-tr-src">${escapeHtml(res.sourceText)}</div>
    <div class="nx-tr-dst">${escapeHtml(res.translatedText)}</div>
    <div class="nx-tr-btns">
      <button class="nx-tr-btn" data-nexime-commit="${escapeHtml(res.translatedText)}">Commit</button>
      <button class="nx-tr-btn" data-nexime-commit="${escapeHtml(bilingual)}">Bilingual</button>
      <button class="nx-tr-btn" data-nexime-plugin="translate_async" data-nexime-action="commit_markdown" data-src="${escapeHtml(res.sourceText)}" data-dst="${escapeHtml(res.translatedText)}">Markdown</button>
    </div>
  </div>`;
}

export default definePlugin({
  id: "translate_async",
  name: "Async Bilingual Translator",
  version: "1.0.0",
  description: "Type /tr <text> (or /tr alone for surrounding context) for non-blocking ZH <-> EN translation",

  // Instant Phase 0 placeholder hint when user types `/tr`
  translators: [
    {
      name: "translate_prompt_sync",
      mode: "sync",
      priority: 80,
      translate(ctx: TranslationContext): RichCandidate[] {
        const seg = ctx.segments[0];
        if (!seg || seg.tag !== "command") return [];
        const cmdName = seg.commandName ?? "";

        if (cmdName === "" || "tr".startsWith(cmdName)) {
          if (cmdName !== "tr") {
            return [
              {
                id: "tr_palette_entry",
                text: "/tr ",
                displayText: "/tr 双语异步翻译",
                comment: "输入 /tr <文本> 或直接翻译上文",
                score: 42,
                source: "translate_async",
                action: { type: "replace_input", newInput: "/tr " },
              },
            ];
          }
        }

        if (cmdName !== "tr") return [];

        const arg = (seg.commandArgs ?? "").trim();
        const effectiveQuery = arg || ctx.surroundingCtx.trim().slice(-32);
        if (!effectiveQuery) {
          return [
            {
              id: "tr_empty_hint",
              text: "",
              displayText: "输入待译文本，例如 /tr 你好世界 或 /tr low latency",
              comment: "ZH ↔ EN",
              badges: [{ text: "TR", tone: "muted" }],
              score: 120,
              source: "translate_async",
              action: { type: "noop" },
            },
          ];
        }

        // Serve cached hit immediately in Phase 0 (< 0.1ms) if available!
        const cached = translationCache.get(effectiveQuery);
        if (cached) {
          const hit: TranslationResult = { ...cached, provider: "cache" };
          return [
            {
              id: `tr_cached_${effectiveQuery}`,
              text: hit.translatedText,
              comment: hit.sourceLang === "zh" ? "EN" : "ZH",
              badges: [{ text: "Cache", tone: "success" }],
              score: 230,
              source: "translate_async",
              rich: {
                kind: "card",
                placement: "preview",
                html: buildPreviewHtml(hit),
                css: TR_CSS,
              },
            },
          ];
        }

        return [
          {
            id: "tr_pending_hint",
            text: effectiveQuery,
            displayText: `Translating "${effectiveQuery}"…`,
            comment: "Async",
            badges: [{ text: "…", tone: "muted" }],
            score: 90,
            source: "translate_async",
          },
        ];
      },
    },

    // Phase 1 non-blocking translator with AbortSignal pause-debounce
    {
      name: "translate_worker_async",
      mode: "async",
      priority: 92,
      timeoutMs: 1200,
      async translate(ctx: TranslationContext): Promise<RichCandidate[]> {
        const seg = ctx.segments[0];
        if (!seg || seg.tag !== "command" || seg.commandName !== "tr") {
          return [];
        }

        const arg = (seg.commandArgs ?? "").trim();
        const query = arg || ctx.surroundingCtx.trim().slice(-32);
        if (!query || translationCache.has(query)) {
          return [];
        }

        // Wait for a 180ms typing pause; cancels immediately if another key arrives
        const ready = await abortableDelay(180, ctx.signal);
        if (!ready || ctx.signal.aborted) {
          return [];
        }

        let result: TranslationResult | null = null;
        try {
          result = await fetchRemoteTranslation(query, ctx.signal);
        } catch {
          if (ctx.signal.aborted) return [];
        }

        if (!result) {
          result = lookupOffline(query);
        }
        if (!result || ctx.signal.aborted) {
          return [];
        }

        putCache(query, result);

        const out: RichCandidate[] = [
          {
            id: `tr_primary_${query}`,
            text: result.translatedText,
            comment: result.sourceLang === "zh" ? "EN" : "ZH",
            badges: [
              {
                text: result.provider === "remote_api" ? "AI" : "Dict",
                tone: result.provider === "remote_api" ? "ai" : "accent",
              },
            ],
            score: 245,
            source: "translate_async",
            rich: {
              kind: "card",
              placement: "preview",
              html: buildPreviewHtml(result),
              css: TR_CSS,
            },
          },
        ];

        for (let i = 0; i < (result.alternatives ?? []).length; i++) {
          const alt = result.alternatives![i];
          out.push({
            id: `tr_alt_${i}_${alt}`,
            text: alt,
            comment: "Alt",
            score: 225 - i * 5,
            source: "translate_async",
          });
        }

        return out;
      },
    },
  ],

  onAction(ctx: PluginActionContext): void {
    if (ctx.actionId === "commit_markdown") {
      const src = String(ctx.payload?.src ?? "").trim();
      const dst = String(ctx.payload?.dst ?? "").trim();
      if (dst) {
        ctx.commit(src ? `> ${src}\n\n${dst}` : dst);
      }
    }
  },

  onUnload(): void {
    translationCache.clear();
  },
});
