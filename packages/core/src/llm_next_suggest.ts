export interface LlmSuggestConfig {
  enabled: boolean;
  baseUrl: string;
  apiKey: string;
  model: string;
  timeoutMs: number;
}

export const DEFAULT_LLM_SUGGEST_CONFIG: LlmSuggestConfig = {
  enabled: false,
  baseUrl: "https://api.openai.com/v1",
  apiKey: "",
  model: "gpt-4o-mini",
  timeoutMs: 2200,
};

const MIN_TIMEOUT_MS = 300;
const MAX_TIMEOUT_MS = 15_000;
const MAX_CTX_CODEPOINTS = 80;
const MAX_CANDIDATE_CODEPOINTS = 24;
const MAX_RESPONSE_CHARS = 262_144;
const DEFAULT_MAX_CACHE_ENTRIES = 128;
const DEFAULT_CACHE_TTL_MS = 10 * 60 * 1000; // 10 minutes
const DEFAULT_CIRCUIT_STRIKES = 2;
const DEFAULT_CIRCUIT_COOLDOWN_MS = 2 * 60 * 1000; // 2 minutes

const SYSTEM_PROMPT =
  "你是输入法联想预测引擎。根据用户输入的上文，预测紧接着最可能输入的最多6个简短词、短语或标点符号" +
  '（中文优先1-6字或全角标点如"？""！""，""。""～""……"，英文1-3词或标点如"?""!"）。' +
  '若上文已是疑问句、感叹句或完整分句且末尾未加标点，请优先在候选中包含最匹配的标点符号（如"？""！"）或语气词加标点（如"吗？""呢？""呀！"）。' +
  '只返回JSON字符串数组，例如["？","呢？","词1"]，不要任何解释、编号或重复上文末尾。';

const ALLOWED_STANDALONE_PUNCT = new Set([
  "？",
  "?",
  "？？",
  "？！",
  "?!",
  "！",
  "!",
  "！！",
  "，",
  ",",
  "。",
  ".",
  "～",
  "~",
  "……",
  "…",
  "：",
  ":",
  "；",
  ";",
  "、",
  "——",
]);

const NOISE_EXACT_LOWER = new Set([
  "null",
  "undefined",
  "none",
  "n/a",
  "na",
  "nil",
  "empty",
  "无",
  "暂无",
  "略",
]);

const NOISE_PREFIXES = [
  "作为ai",
  "作为一个ai",
  "抱歉",
  "很抱歉",
  "无法预测",
  "以下是",
  "好的，",
  "好的,",
  "当然，",
  "当然,",
  "根据上文",
];

function clampTimeoutMs(raw: unknown): number {
  const n = Number(raw);
  if (!Number.isFinite(n) || n <= 0) return DEFAULT_LLM_SUGGEST_CONFIG.timeoutMs;
  return Math.max(MIN_TIMEOUT_MS, Math.min(MAX_TIMEOUT_MS, Math.round(n)));
}

export function normalizeLlmSuggestConfig(
  raw?: Partial<LlmSuggestConfig> & Record<string, unknown>,
  options?: { applyEnvApiKey?: boolean }
): LlmSuggestConfig {
  const src = (raw && typeof raw === "object" ? raw : {}) as Record<string, unknown>;
  const enabled = typeof src.enabled === "boolean" ? src.enabled : DEFAULT_LLM_SUGGEST_CONFIG.enabled;
  const rawBaseUrl =
    typeof src.baseUrl === "string"
      ? src.baseUrl
      : typeof src.base_url === "string"
        ? src.base_url
        : DEFAULT_LLM_SUGGEST_CONFIG.baseUrl;
  const baseUrl = rawBaseUrl.trim() || DEFAULT_LLM_SUGGEST_CONFIG.baseUrl;

  const rawApiKey =
    typeof src.apiKey === "string"
      ? src.apiKey
      : typeof src.api_key === "string"
        ? src.api_key
        : "";
  let apiKey = rawApiKey.trim();
  if (!apiKey && options?.applyEnvApiKey) {
    const envKey = process.env.NEXIME_LLM_API_KEY?.trim();
    if (envKey) {
      apiKey = envKey;
    }
  }

  const rawModel = typeof src.model === "string" ? src.model.trim() : "";
  const model = rawModel || DEFAULT_LLM_SUGGEST_CONFIG.model;

  const rawTimeout = src.timeoutMs ?? src.timeout_ms;
  const timeoutMs = clampTimeoutMs(rawTimeout);

  return {
    enabled,
    baseUrl,
    apiKey,
    model,
    timeoutMs,
  };
}

function parseIpv4(host: string): [number, number, number, number] | null {
  const parts = host.split(".");
  if (parts.length !== 4) return null;
  const nums: number[] = [];
  for (const part of parts) {
    if (!/^\d{1,3}$/.test(part)) return null;
    if (part.length > 1 && part.startsWith("0")) return null;
    const val = Number(part);
    if (!Number.isInteger(val) || val < 0 || val > 255) return null;
    nums.push(val);
  }
  return [nums[0], nums[1], nums[2], nums[3]];
}

function isPrivateOrLoopbackIpv4(octets: [number, number, number, number]): boolean {
  const [a, b] = octets;
  if (a === 127) return true; // 127.0.0.0/8 loopback
  if (a === 10) return true; // 10.0.0.0/8 private
  if (a === 172 && b >= 16 && b <= 31) return true; // 172.16.0.0/12 private
  if (a === 192 && b === 168) return true; // 192.168.0.0/16 private
  if (a === 169 && b === 254) return true; // 169.254.0.0/16 link-local
  if (a === 100 && b >= 64 && b <= 127) return true; // 100.64.0.0/10 CGNAT / Tailscale
  return false;
}

function isLoopbackOrPrivateLanHost(rawHostname: string): boolean {
  let host = rawHostname.trim().toLowerCase();
  if (!host) return false;
  if (host.startsWith("[") && host.endsWith("]")) {
    host = host.slice(1, -1);
  }
  if (host.endsWith(".")) {
    host = host.slice(0, -1);
  }
  if (
    host === "localhost" ||
    host.endsWith(".localhost") ||
    host.endsWith(".local") ||
    host.endsWith(".lan") ||
    host.endsWith(".internal") ||
    host.endsWith(".home")
  ) {
    return true;
  }

  // IPv4 literal
  const ipv4 = parseIpv4(host);
  if (ipv4) {
    return isPrivateOrLoopbackIpv4(ipv4);
  }

  // IPv6 literal
  if (host.includes(":")) {
    if (host === "::1" || host === "0:0:0:0:0:0:0:1") return true;
    // IPv4-mapped IPv6 in dotted form: ::ffff:127.0.0.1
    if (host.startsWith("::ffff:")) {
      const mapped = host.slice(7);
      const mappedV4 = parseIpv4(mapped);
      if (mappedV4) return isPrivateOrLoopbackIpv4(mappedV4);
      // Hex form from URL parser: ::ffff:7f00:1 or ::ffff:c0a8:101
      const hexParts = mapped.split(":");
      if (hexParts.length === 2 && /^[0-9a-f]{1,4}$/.test(hexParts[0]) && /^[0-9a-f]{1,4}$/.test(hexParts[1])) {
        const hi = Number.parseInt(hexParts[0], 16);
        const lo = Number.parseInt(hexParts[1], 16);
        return isPrivateOrLoopbackIpv4([(hi >> 8) & 0xff, hi & 0xff, (lo >> 8) & 0xff, lo & 0xff]);
      }
    }
    const firstHextet = host.split(":")[0];
    if (/^[0-9a-f]{1,4}$/.test(firstHextet)) {
      const val = Number.parseInt(firstHextet, 16);
      // ULA fc00::/7
      if ((val & 0xfe00) === 0xfc00) return true;
      // Link-local fe80::/10
      if ((val & 0xffc0) === 0xfe80) return true;
    }
  }

  return false;
}

/**
 * Validates and normalizes an OpenAI-compatible base URL into a `/chat/completions` URL.
 * Allows `https://` for any host, and `http://` ONLY for loopback or private LAN hosts.
 */
export function normalizeChatCompletionsUrl(baseUrl: string): string | null {
  if (typeof baseUrl !== "string") return null;
  const trimmed = baseUrl.trim();
  if (!trimmed || /[\r\n\0\s]/.test(trimmed)) return null;

  let parsed: URL;
  try {
    parsed = new URL(trimmed);
  } catch {
    return null;
  }

  if (parsed.username || parsed.password) {
    return null;
  }

  const protocol = parsed.protocol.toLowerCase();
  if (!parsed.hostname) return null;

  if (protocol === "https:") {
    // Allowed
  } else if (protocol === "http:") {
    if (!isLoopbackOrPrivateLanHost(parsed.hostname)) {
      return null;
    }
  } else {
    return null;
  }

  let pathname = parsed.pathname.replace(/\/+$/, "");
  if (pathname === "") {
    pathname = "/v1/chat/completions";
  } else if (!pathname.endsWith("/chat/completions")) {
    pathname = `${pathname}/chat/completions`;
  }

  parsed.pathname = pathname;
  parsed.hash = "";
  return parsed.toString();
}

function tailCodePoints(text: string, maxCodePoints: number): string {
  const chars = Array.from(text);
  if (chars.length <= maxCodePoints) return text;
  return chars.slice(chars.length - maxCodePoints).join("");
}

function stripThinkBlocks(text: string): string {
  // Strip complete <think>...</think> blocks (case-insensitive)
  let out = text.replace(/<think\b[^>]*>[\s\S]*?<\/think>/gi, "");
  // Strip truncated/unclosed <think>... tail
  out = out.replace(/<think\b[^>]*>[\s\S]*$/gi, "");
  // Strip stray closing tags
  out = out.replace(/<\/think>/gi, "");
  return out.trim();
}

function stripMarkdownFences(text: string): string {
  const trimmed = text.trim();
  const fenced = trimmed.match(/^```(?:json|JSON|txt|text)?\s*\r?\n?([\s\S]*?)\r?\n?```$/);
  if (fenced) {
    return fenced[1].trim();
  }
  // Also handle prose + fenced block
  const inner = trimmed.match(/```(?:json|JSON|txt|text)?\s*\r?\n?([\s\S]*?)\r?\n?```/);
  if (inner) {
    return inner[1].trim();
  }
  return trimmed;
}

function stripWrappingQuotes(s: string): string {
  let out = s.trim();
  const pairs: Array<[string, string]> = [
    ['"', '"'],
    ["'", "'"],
    ["`", "`"],
    ["“", "”"],
    ["‘", "’"],
    ["「", "」"],
    ["『", "』"],
    ["《", "》"],
  ];
  let changed = true;
  while (changed && out.length >= 2) {
    changed = false;
    for (const [open, close] of pairs) {
      if (out.startsWith(open) && out.endsWith(close)) {
        out = out.slice(open.length, out.length - close.length).trim();
        changed = true;
      }
    }
  }
  return out;
}

function hasMeaningfulContent(s: string): boolean {
  // Must contain at least one letter, CJK/Kana/Hangul character, digit, or valid standalone punctuation
  return /[\p{L}\p{N}]/u.test(s) || ALLOWED_STANDALONE_PUNCT.has(s);
}

function extractRawItemsFromJsonValue(val: unknown): string[] | null {
  if (Array.isArray(val)) {
    const out: string[] = [];
    for (const item of val) {
      if (typeof item === "string") {
        out.push(item);
      } else if (item && typeof item === "object") {
        const obj = item as Record<string, unknown>;
        if (typeof obj.text === "string") out.push(obj.text);
        else if (typeof obj.word === "string") out.push(obj.word);
        else if (typeof obj.suggestion === "string") out.push(obj.suggestion);
      }
    }
    return out;
  }
  if (val && typeof val === "object") {
    const obj = val as Record<string, unknown>;
    for (const key of ["suggestions", "candidates", "items", "words", "next"]) {
      if (Array.isArray(obj[key])) {
        return extractRawItemsFromJsonValue(obj[key]);
      }
    }
  }
  return null;
}

function extractAssistantText(rawJson: string): { contentText?: string; directItems?: string[] } {
  const trimmed = rawJson.trim();
  if (!trimmed) return {};

  try {
    const parsed = JSON.parse(trimmed) as unknown;
    if (Array.isArray(parsed)) {
      const items = extractRawItemsFromJsonValue(parsed);
      if (items) return { directItems: items };
    }
    if (parsed && typeof parsed === "object") {
      const obj = parsed as Record<string, unknown>;
      // OpenAI chat completions envelope
      if (Array.isArray(obj.choices) && obj.choices.length > 0) {
        const choice0 = obj.choices[0] as Record<string, unknown> | null;
        if (choice0 && typeof choice0 === "object") {
          const msg = choice0.message as Record<string, unknown> | undefined;
          if (msg && typeof msg === "object") {
            if (typeof msg.content === "string") {
              return { contentText: msg.content };
            }
            if (Array.isArray(msg.content)) {
              const joined = msg.content
                .map((part) => {
                  if (typeof part === "string") return part;
                  if (part && typeof part === "object" && typeof (part as Record<string, unknown>).text === "string") {
                    return (part as Record<string, unknown>).text as string;
                  }
                  return "";
                })
                .join("");
              return { contentText: joined };
            }
          }
          if (typeof choice0.text === "string") {
            return { contentText: choice0.text };
          }
        }
        return { contentText: "" };
      }

      const direct = extractRawItemsFromJsonValue(obj);
      if (direct) return { directItems: direct };
    }
  } catch {
    // Not valid top-level JSON; treat as raw assistant content
  }

  return { contentText: trimmed };
}

function parseItemsFromAssistantText(contentText: string): string[] {
  const withoutThink = stripThinkBlocks(contentText);
  if (!withoutThink) return [];

  const cleaned = stripMarkdownFences(withoutThink);
  if (!cleaned) return [];

  // 1. Direct JSON parse
  try {
    const parsed = JSON.parse(cleaned) as unknown;
    const items = extractRawItemsFromJsonValue(parsed);
    if (items) return items;
  } catch {
    // Continue to bracket slice
  }

  // 2. Locate JSON array `[...]` inside mixed prose
  const firstBracket = cleaned.indexOf("[");
  const lastBracket = cleaned.lastIndexOf("]");
  if (firstBracket !== -1 && lastBracket > firstBracket) {
    const slice = cleaned.slice(firstBracket, lastBracket + 1);
    try {
      const parsed = JSON.parse(slice) as unknown;
      const items = extractRawItemsFromJsonValue(parsed);
      if (items) return items;
    } catch {
      // Fall through to line-based parser
    }
  }

  // 3. Numbered / bulleted / newline fallback
  const lines = cleaned.split(/\r?\n/);
  const fallback: string[] = [];
  for (const rawLine of lines) {
    let stripped = rawLine
      .trim()
      .replace(/^(?:[-*•·—–]|\d+\s*[.)、:：]|[（(]\d+[)）]|[①②③④⑤⑥⑦⑧⑨⑩])\s*/, "")
      .trim();
    if (!ALLOWED_STANDALONE_PUNCT.has(stripped)) {
      stripped = stripped.replace(/[,，、;；]+$/, "").trim();
    }
    if (!stripped) continue;
    fallback.push(stripped);
  }
  return fallback;
}

/**
 * Parses post-commit next-word/next-phrase suggestions from either an OpenAI
 * `/v1/chat/completions` JSON response or raw assistant text.
 * Strips `<think>...</think>`, markdown fences, filters noise/duplicates/echoes.
 */
export function parseLlmNextSuggestions(
  rawJson: string,
  trailingCtx: string,
  limit = 6
): string[] {
  const maxItems = Math.max(0, Math.trunc(limit));
  if (maxItems === 0 || typeof rawJson !== "string" || !rawJson.trim()) {
    return [];
  }

  const extracted = extractAssistantText(rawJson);
  const rawItems = extracted.directItems
    ? extracted.directItems
    : extracted.contentText
      ? parseItemsFromAssistantText(extracted.contentText)
      : [];

  const ctxTrimmed = (trailingCtx || "").trim();
  const ctxLower = ctxTrimmed.toLowerCase();

  const result: string[] = [];
  const seen = new Set<string>();

  for (const raw of rawItems) {
    if (typeof raw !== "string") continue;
    let cand = stripThinkBlocks(raw).replace(/[\r\n\t]+/g, " ").trim();
    cand = stripWrappingQuotes(cand);
    if (!cand) continue;

    // Strip exact leading echo of trailingCtx (e.g. ctx="今天天气", llm="今天天气真不错" -> "真不错")
    if (ctxTrimmed.length >= 2 && cand.startsWith(ctxTrimmed) && cand.length > ctxTrimmed.length) {
      cand = cand.slice(ctxTrimmed.length).trim();
    }

    if (!cand) continue;
    if (/[\x00-\x1f\x7f]/.test(cand)) continue;
    if (/[{}[\]`<>]/.test(cand)) continue;

    const cpLen = Array.from(cand).length;
    if (cpLen < 1 || cpLen > MAX_CANDIDATE_CODEPOINTS) continue;
    if (!hasMeaningfulContent(cand)) continue;

    const lower = cand.toLowerCase();
    if (NOISE_EXACT_LOWER.has(lower)) continue;
    if (NOISE_PREFIXES.some((p) => lower.startsWith(p))) continue;

    // Filter echoes of the trailing context suffix (exact match or trailing phrase repeat)
    if (ctxTrimmed.length > 0) {
      if (cand === ctxTrimmed || lower === ctxLower) continue;
      if (ctxTrimmed.endsWith(cand) || (lower.length >= 2 && ctxLower.endsWith(lower))) {
        continue;
      }
    }

    if (seen.has(cand)) continue;
    seen.add(cand);
    result.push(cand);
    if (result.length >= maxItems) break;
  }

  return result;
}

interface CacheEntry {
  suggestions: string[];
  storedAt: number;
}

export interface LlmNextWordSuggesterOptions {
  config?: Partial<LlmSuggestConfig>;
  fetchImpl?: typeof fetch;
  now?: () => number;
  maxCacheEntries?: number;
  cacheTtlMs?: number;
  circuitBreakerThreshold?: number;
  circuitBreakerCooldownMs?: number;
}

export class LlmNextWordSuggester {
  private config: LlmSuggestConfig;
  private fetchImpl: typeof fetch;
  private now: () => number;
  private readonly maxCacheEntries: number;
  private readonly cacheTtlMs: number;
  private readonly circuitBreakerThreshold: number;
  private readonly circuitBreakerCooldownMs: number;

  private cache = new Map<string, CacheEntry>();
  private consecutiveFailures = 0;
  private circuitOpenUntil = 0;

  constructor(options?: LlmNextWordSuggesterOptions) {
    this.config = normalizeLlmSuggestConfig(options?.config, { applyEnvApiKey: true });
    this.fetchImpl = options?.fetchImpl ?? fetch;
    this.now = options?.now ?? (() => Date.now());
    this.maxCacheEntries = Math.max(1, options?.maxCacheEntries ?? DEFAULT_MAX_CACHE_ENTRIES);
    this.cacheTtlMs = Math.max(1, options?.cacheTtlMs ?? DEFAULT_CACHE_TTL_MS);
    this.circuitBreakerThreshold = Math.max(
      1,
      options?.circuitBreakerThreshold ?? DEFAULT_CIRCUIT_STRIKES
    );
    this.circuitBreakerCooldownMs = Math.max(
      1,
      options?.circuitBreakerCooldownMs ?? DEFAULT_CIRCUIT_COOLDOWN_MS
    );
  }

  getConfig(): LlmSuggestConfig {
    return { ...this.config };
  }

  updateConfig(cfg: Partial<LlmSuggestConfig>): void {
    this.config = normalizeLlmSuggestConfig(
      { ...this.config, ...cfg },
      { applyEnvApiKey: true }
    );
  }

  isCircuitOpen(): boolean {
    return this.circuitOpenUntil > this.now();
  }

  resetCircuitBreaker(): void {
    this.consecutiveFailures = 0;
    this.circuitOpenUntil = 0;
  }

  clearCache(): void {
    this.cache.clear();
  }

  private getCached(key: string): string[] | null {
    const entry = this.cache.get(key);
    if (!entry) return null;
    if (this.now() - entry.storedAt >= this.cacheTtlMs) {
      this.cache.delete(key);
      return null;
    }
    // Promote to most-recently-used
    this.cache.delete(key);
    this.cache.set(key, entry);
    return entry.suggestions;
  }

  private putCached(key: string, suggestions: string[]): void {
    if (this.cache.has(key)) {
      this.cache.delete(key);
    }
    this.cache.set(key, {
      suggestions: [...suggestions],
      storedAt: this.now(),
    });
    while (this.cache.size > this.maxCacheEntries) {
      const oldestKey = this.cache.keys().next().value;
      if (oldestKey === undefined) break;
      this.cache.delete(oldestKey);
    }
  }

  private recordFailure(): void {
    this.consecutiveFailures += 1;
    if (this.consecutiveFailures >= this.circuitBreakerThreshold) {
      this.circuitOpenUntil = this.now() + this.circuitBreakerCooldownMs;
      this.consecutiveFailures = 0;
    }
  }

  private recordSuccess(): void {
    this.consecutiveFailures = 0;
    this.circuitOpenUntil = 0;
  }

  async fetchSuggestions(
    rollingCtx: string,
    externalSignal?: AbortSignal,
    limit = 6,
    configOverride?: Partial<LlmSuggestConfig>
  ): Promise<string[]> {
    const cfg = configOverride
      ? normalizeLlmSuggestConfig({ ...this.config, ...configOverride }, { applyEnvApiKey: true })
      : this.config;

    if (!cfg.enabled) return [];
    if (externalSignal?.aborted) return [];

    const endpoint = normalizeChatCompletionsUrl(cfg.baseUrl);
    if (!endpoint) return [];

    const model = cfg.model.trim();
    if (!model) return [];

    const trailingCtx = tailCodePoints((rollingCtx || "").trim(), MAX_CTX_CODEPOINTS);
    if (!trailingCtx) return [];

    const maxItems = Math.max(1, Math.trunc(limit));
    const cacheKey = `${endpoint}|${model}|${trailingCtx}`;
    const cached = this.getCached(cacheKey);
    if (cached) {
      return cached.slice(0, maxItems);
    }

    const nowMs = this.now();
    if (this.circuitOpenUntil > nowMs) {
      return [];
    }
    if (this.circuitOpenUntil > 0 && nowMs >= this.circuitOpenUntil) {
      this.circuitOpenUntil = 0;
    }

    const controller = new AbortController();
    let abortedByCaller = false;
    let timedOut = false;

    const onExternalAbort = () => {
      abortedByCaller = true;
      controller.abort();
    };

    if (externalSignal) {
      if (externalSignal.aborted) return [];
      externalSignal.addEventListener("abort", onExternalAbort, { once: true });
    }

    const timeoutHandle = setTimeout(() => {
      timedOut = true;
      controller.abort();
    }, cfg.timeoutMs);

    try {
      const headers: Record<string, string> = {
        "Content-Type": "application/json",
      };
      const apiKey = cfg.apiKey.trim() || process.env.NEXIME_LLM_API_KEY?.trim() || "";
      if (apiKey) {
        headers.Authorization = `Bearer ${apiKey}`;
      }

      const lowerModel = model.toLowerCase();
      const isQwen3 = lowerModel.includes("qwen3");
      const isReasoning =
        lowerModel.includes("r1") ||
        lowerModel.includes("reasoner") ||
        lowerModel.includes("qwq") ||
        lowerModel.includes("think");
      const maxTokens = isReasoning ? 256 : 160;

      const buildPayload = (withEnableThinking: boolean, appendNoThink: boolean) =>
        JSON.stringify({
          model,
          temperature: 0.2,
          max_tokens: maxTokens,
          ...(withEnableThinking ? { enable_thinking: false } : {}),
          messages: [
            {
              role: "system",
              content: appendNoThink ? `${SYSTEM_PROMPT} /no_think` : SYSTEM_PROMPT,
            },
            { role: "user", content: `上文：${trailingCtx}` },
          ],
        });

      let resp = await this.fetchImpl(endpoint, {
        method: "POST",
        headers,
        body: buildPayload(isQwen3, false),
        signal: controller.signal,
      });

      if (isQwen3 && resp.status === 400 && !abortedByCaller && !externalSignal?.aborted) {
        resp = await this.fetchImpl(endpoint, {
          method: "POST",
          headers,
          body: buildPayload(false, true),
          signal: controller.signal,
        });
      }

      if (abortedByCaller || externalSignal?.aborted) {
        return [];
      }

      if (!resp.ok) {
        this.recordFailure();
        return [];
      }

      const rawText = (await resp.text()).slice(0, MAX_RESPONSE_CHARS);
      if (abortedByCaller || externalSignal?.aborted) {
        return [];
      }

      this.recordSuccess();
      const parsed = parseLlmNextSuggestions(rawText, trailingCtx, Math.max(maxItems, 6));
      this.putCached(cacheKey, parsed);
      return parsed.slice(0, maxItems);
    } catch {
      if (abortedByCaller || externalSignal?.aborted) {
        return [];
      }
      if (timedOut || !abortedByCaller) {
        this.recordFailure();
      }
      return [];
    } finally {
      clearTimeout(timeoutHandle);
      if (externalSignal) {
        externalSignal.removeEventListener("abort", onExternalAbort);
      }
    }
  }
}
