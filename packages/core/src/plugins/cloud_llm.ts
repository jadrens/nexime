import { existsSync, readFileSync } from "node:fs";
import os from "node:os";
import path from "node:path";
import {
  definePlugin,
  type KeyInputEvent,
  type PluginSettingValue,
  type ProcessResult,
  type RichCandidate,
  type SessionView,
  type TranslationContext,
} from "@nexime/sdk";

const MOD_SHIFT = 1 << 0; // 1
const MOD_CTRL = 1 << 2; // 4
const MOD_ALT = 1 << 3; // 8
const MOD_SUPER = 1 << 6; // 64

const SYM_RETURN = 65293;
const SYM_KP_ENTER = 65421;
const DEFAULT_TIMEOUT_MS = 5000;
const MIN_TIMEOUT_MS = 500;
const MAX_CANDIDATES = 3;
const MAX_PENDING_TRIGGERS = 64;
const MAX_RESPONSE_BODY_CHARS = 262_144;

export interface CloudLlmConfig {
  endpoint: string;
  apiKey: string;
  model: string;
  timeoutMs: number;
  maxTokens: number;
  hint?: string;
  extraBody?: Record<string, unknown>;
}

interface PendingCloudTrigger {
  topCandidates: string[];
  requestedAt: number;
}

const pendingCloudTriggers = new Map<string, PendingCloudTrigger>();

const SYSTEM_PROMPT_BASE =
  "你是中文拼音输入法的候选词引擎。根据上文和用户正在输入的拼音，推测用户最想输入的中文。" +
  "「输入法候选」是词频结果，可以直接选用并按上文重排，都不合适时再自己写。" +
  "要求：候选开头的汉字与拼音音节一一对应，末尾音节可能只输入了声母；结合上文语义挑选最合适的同音词；" +
  "如果拼音明显是成语、俗语、固定搭配或专有名词的开头，可以补全最多两个字，否则字数等于音节数；" +
  `每行一个候选，不要编号、解释、拼音或标点；最多${MAX_CANDIDATES}个，按可能性从高到低排列。`;

function unquoteValue(raw: string): string {
  const s = raw.trim();
  if (
    s.length >= 2 &&
    ((s.startsWith('"') && s.endsWith('"')) || (s.startsWith("'") && s.endsWith("'")))
  ) {
    return s.slice(1, -1);
  }
  return s;
}

function isValidCloudEndpointAndKey(endpoint: string, apiKey: string, model: string): boolean {
  if (!endpoint || !apiKey || !model) return false;
  if (/[\r\n\0]/.test(endpoint) || /[\r\n\0]/.test(apiKey) || /[\r\n\0]/.test(model)) {
    return false;
  }
  try {
    const parsedUrl = new URL(endpoint);
    return parsedUrl.protocol === "http:" || parsedUrl.protocol === "https:";
  } catch {
    return false;
  }
}

function normalizeTimeoutMs(rawTimeout: number): number {
  if (!Number.isFinite(rawTimeout) || rawTimeout <= 0) {
    return DEFAULT_TIMEOUT_MS;
  }
  const ms = rawTimeout < 100 ? Math.round(rawTimeout * 1000) : Math.round(rawTimeout);
  return Math.min(DEFAULT_TIMEOUT_MS, Math.max(MIN_TIMEOUT_MS, ms));
}

function normalizeMaxTokens(rawMaxTokens: number): number {
  if (!Number.isFinite(rawMaxTokens) || rawMaxTokens <= 0) {
    return 64;
  }
  return Math.min(512, Math.max(1, Math.round(rawMaxTokens)));
}

function parseJsonConfigFile(filePath: string): CloudLlmConfig | null {
  try {
    const raw = readFileSync(filePath, "utf8");
    const parsed = JSON.parse(raw) as Record<string, unknown>;
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      return null;
    }
    const endpoint = typeof parsed.endpoint === "string" ? parsed.endpoint.trim() : "";
    const apiKey =
      typeof parsed.apiKey === "string"
        ? parsed.apiKey.trim()
        : typeof parsed.api_key === "string"
          ? parsed.api_key.trim()
          : "";
    const model = typeof parsed.model === "string" ? parsed.model.trim() : "";
    if (!isValidCloudEndpointAndKey(endpoint, apiKey, model)) {
      return null;
    }

    const timeoutMs = normalizeTimeoutMs(Number(parsed.timeoutMs ?? parsed.timeout));
    const maxTokens = normalizeMaxTokens(Number(parsed.maxTokens ?? parsed.max_tokens));
    const hint =
      typeof parsed.hint === "string" && parsed.hint.trim().length > 0
        ? parsed.hint.trim()
        : undefined;
    const extraBody =
      parsed.extraBody && typeof parsed.extraBody === "object" && !Array.isArray(parsed.extraBody)
        ? (parsed.extraBody as Record<string, unknown>)
        : undefined;

    return { endpoint, apiKey, model, timeoutMs, maxTokens, hint, extraBody };
  } catch {
    return null;
  }
}

function parseRimeKeyValueConfigFile(filePath: string): CloudLlmConfig | null {
  try {
    const raw = readFileSync(filePath, "utf8");
    const kv: Record<string, string> = {};
    for (const line of raw.split(/\r?\n/)) {
      const trimmed = line.trim();
      if (!trimmed || trimmed.startsWith("#")) continue;
      const eqIdx = trimmed.indexOf("=");
      if (eqIdx <= 0) continue;
      const key = trimmed.slice(0, eqIdx).trim();
      const val = unquoteValue(trimmed.slice(eqIdx + 1));
      if (/^[a-zA-Z0-9_]+$/.test(key)) {
        kv[key] = val;
      }
    }

    const endpoint = (kv.endpoint || "").trim();
    const apiKey = (kv.api_key || kv.apiKey || "").trim();
    const model = (kv.model || "").trim();
    if (!isValidCloudEndpointAndKey(endpoint, apiKey, model)) {
      return null;
    }

    const timeoutMs = normalizeTimeoutMs(Number(kv.timeoutMs ?? kv.timeout));
    const maxTokens = normalizeMaxTokens(Number(kv.max_tokens ?? kv.maxTokens));
    const hint = kv.hint && kv.hint.trim().length > 0 ? kv.hint.trim() : undefined;

    let extraBody: Record<string, unknown> | undefined = {
      thinking: { type: "disabled" },
    };
    if (kv.extra_body !== undefined) {
      const trimmedExtra = kv.extra_body.trim();
      if (!trimmedExtra) {
        extraBody = undefined;
      } else {
        try {
          const parsedExtra = JSON.parse(trimmedExtra);
          if (parsedExtra && typeof parsedExtra === "object" && !Array.isArray(parsedExtra)) {
            extraBody = parsedExtra as Record<string, unknown>;
          }
        } catch {
          // keep default
        }
      }
    }

    return { endpoint, apiKey, model, timeoutMs, maxTokens, hint, extraBody };
  } catch {
    return null;
  }
}

export function resolveCloudLlmConfig(
  pluginSettings?: Record<string, PluginSettingValue>
): CloudLlmConfig | null {
  const overridePath = process.env.NEXIME_CLOUD_LLM_CONFIG?.trim();
  if (overridePath && existsSync(overridePath)) {
    return overridePath.endsWith(".json")
      ? parseJsonConfigFile(overridePath)
      : parseRimeKeyValueConfigFile(overridePath) ?? parseJsonConfigFile(overridePath);
  }

  if (pluginSettings) {
    const psEndpoint =
      typeof pluginSettings.endpoint === "string" ? pluginSettings.endpoint.trim() : "";
    const psApiKey = typeof pluginSettings.apiKey === "string" ? pluginSettings.apiKey.trim() : "";
    const psModel = typeof pluginSettings.model === "string" ? pluginSettings.model.trim() : "";
    if (isValidCloudEndpointAndKey(psEndpoint, psApiKey, psModel)) {
      const timeoutMs = normalizeTimeoutMs(Number(pluginSettings.timeoutMs));
      const hint =
        typeof pluginSettings.hint === "string" && pluginSettings.hint.trim().length > 0
          ? pluginSettings.hint.trim()
          : undefined;
      return {
        endpoint: psEndpoint,
        apiKey: psApiKey,
        model: psModel,
        timeoutMs,
        maxTokens: 64,
        hint,
        extraBody: { thinking: { type: "disabled" } },
      };
    }
  }

  const home = os.homedir();
  const xdgConfigHome = process.env.XDG_CONFIG_HOME || path.join(home, ".config");

  const neximeJsonPath = path.join(xdgConfigHome, "nexime", "cloud_llm.json");
  if (existsSync(neximeJsonPath)) {
    const cfg = parseJsonConfigFile(neximeJsonPath);
    if (cfg) return cfg;
  }

  const rimeConfigPaths = [
    path.join(xdgConfigHome, "rime-llm", "config"),
    path.join(home, ".config", "rime-llm", "config"),
  ];
  for (const p of rimeConfigPaths) {
    if (existsSync(p)) {
      const cfg = parseRimeKeyValueConfigFile(p);
      if (cfg) return cfg;
    }
  }

  return null;
}

function isAltReturnChord(event: KeyInputEvent): boolean {
  const states = event.states || 0;
  if ((states & MOD_ALT) === 0) return false;
  if ((states & (MOD_SHIFT | MOD_CTRL | MOD_SUPER)) !== 0) return false;
  const key = event.key || "";
  return (
    event.sym === SYM_RETURN ||
    event.sym === SYM_KP_ENTER ||
    key === "Return" ||
    key === "KP_Enter" ||
    key.endsWith("+Return") ||
    key.endsWith("+KP_Enter")
  );
}

function pruneStaleTriggers(now: number): void {
  for (const [k, v] of pendingCloudTriggers) {
    if (now - v.requestedAt > 15000) {
      pendingCloudTriggers.delete(k);
    }
  }
  while (pendingCloudTriggers.size >= MAX_PENDING_TRIGGERS) {
    const oldestKey = pendingCloudTriggers.keys().next().value;
    if (oldestKey === undefined) break;
    pendingCloudTriggers.delete(oldestKey);
  }
}

function extractMessageContentText(rawContent: unknown): string {
  if (typeof rawContent === "string") {
    return rawContent;
  }
  if (Array.isArray(rawContent)) {
    const parts: string[] = [];
    for (const part of rawContent) {
      if (part && typeof part === "object" && typeof (part as { text?: unknown }).text === "string") {
        parts.push((part as { text: string }).text);
      }
    }
    return parts.join("\n");
  }
  return "";
}

function cleanLlmCandidateLines(content: string, syllableCount: number): string[] {
  const words: string[] = [];
  const seen = new Set<string>();
  const maxCharLen = syllableCount > 0 ? syllableCount + 4 : 32;

  // Strip `<think>...</think>` reasoning blocks and markdown code fences
  const strippedThinking = content
    .replace(/<think>[\s\S]*?<\/think>/gi, "")
    .replace(/<think>[\s\S]*$/i, "")
    .replace(/```[a-zA-Z0-9_-]*\r?\n?/g, "")
    .replace(/```/g, "");

  for (const rawLine of strippedThinking.split(/\r?\n/)) {
    const cleaned = rawLine
      .replace(/[\x00-\x1f\x7f]/g, "")
      .replace(/^\s*(?:\(\d+\)|\d+[.、)\]]|[-*•])\s*/, "")
      .trim();
    if (!cleaned || seen.has(cleaned)) continue;
    const charLen = Array.from(cleaned).length;
    if (charLen === 0 || charLen > maxCharLen) continue;
    seen.add(cleaned);
    words.push(cleaned);
    if (words.length >= MAX_CANDIDATES) break;
  }
  return words;
}

function handleAltReturnProcessor(
  event: KeyInputEvent,
  session: SessionView
): ProcessResult {
  if (event.isRelease || event.privateMode || session.englishMode) {
    return { status: "rejected" };
  }
  if (
    session.rawInput.length === 0 ||
    session.rawInput.startsWith("/") ||
    session.rawInput.startsWith("=") ||
    /^(?:R[0-9.]*|U[0-9a-fA-F]*)$/.test(session.rawInput)
  ) {
    return { status: "rejected" };
  }
  if (!isAltReturnChord(event)) {
    return { status: "rejected" };
  }

  const now = Date.now();
  pruneStaleTriggers(now);

  const topCandidates = session.candidates
    .filter((c) => c.source !== "raw_fallback" && c.text.length > 0)
    .slice(0, 5)
    .map((c) => c.text);

  pendingCloudTriggers.set(`${session.ic}:${session.rawInput}`, {
    topCandidates,
    requestedAt: now,
  });

  return { status: "accepted" };
}

async function translateCloudLlmOnDemand(
  ctx: TranslationContext
): Promise<RichCandidate[]> {
  const triggerKey = `${ctx.ic}:${ctx.rawInput}`;
  const trigger = pendingCloudTriggers.get(triggerKey);
  if (!trigger) {
    // 100% offline during normal typing — zero network traffic unless Alt+Return was pressed!
    return [];
  }
  pendingCloudTriggers.delete(triggerKey);

  if (ctx.signal.aborted) {
    return [];
  }

  const seg = ctx.segments[0];
  if (!seg || (seg.tag !== "pinyin" && seg.tag !== "shuangpin")) {
    return [];
  }

  const conf = resolveCloudLlmConfig(ctx.pluginSettings);
  if (!conf || ctx.signal.aborted) {
    return [];
  }

  const syllables =
    seg.syllables && seg.syllables.length > 0
      ? seg.syllables
      : seg.expandedPinyin.split("'").filter(Boolean);
  const spanCount =
    seg.spans && seg.spans.length > 0 ? seg.spans.length : syllables.length;
  const pinyinDisplay =
    syllables.length > 0 ? syllables.join(" ") : seg.expandedPinyin || seg.raw;

  const systemContent = conf.hint
    ? `${SYSTEM_PROMPT_BASE}\n用户背景：${conf.hint}`
    : SYSTEM_PROMPT_BASE;

  let userQuery = `上文：${ctx.surroundingCtx || ""}\n拼音：${pinyinDisplay}`;
  if (trigger.topCandidates.length > 0) {
    userQuery += `\n输入法候选：${trigger.topCandidates.join(" ")}`;
  }

  const requestBody: Record<string, unknown> = {
    ...(conf.extraBody ?? {}),
    model: conf.model,
    stream: false,
    temperature: 0.2,
    max_tokens: conf.maxTokens,
    messages: [
      { role: "system", content: systemContent },
      { role: "user", content: userQuery },
    ],
  };

  const timeoutMs = Math.min(DEFAULT_TIMEOUT_MS, Math.max(MIN_TIMEOUT_MS, conf.timeoutMs));
  const reqController = new AbortController();
  const onParentAbort = () => {
    reqController.abort();
  };
  if (ctx.signal.aborted) {
    return [];
  }
  ctx.signal.addEventListener("abort", onParentAbort, { once: true });
  const timer = setTimeout(() => {
    reqController.abort();
  }, timeoutMs);

  try {
    const resp = await fetch(conf.endpoint, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${conf.apiKey}`,
      },
      body: JSON.stringify(requestBody),
      signal: reqController.signal,
    });

    if (!resp.ok || ctx.signal.aborted || reqController.signal.aborted) {
      void resp.body?.cancel().catch(() => {});
      return [];
    }

    const rawText = await resp.text();
    if (
      ctx.signal.aborted ||
      reqController.signal.aborted ||
      !rawText ||
      rawText.length > MAX_RESPONSE_BODY_CHARS
    ) {
      return [];
    }

    const data = JSON.parse(rawText) as {
      choices?: Array<{ message?: { content?: unknown } }>;
    };
    const content = extractMessageContentText(data?.choices?.[0]?.message?.content);
    if (!content.trim() || ctx.signal.aborted) {
      return [];
    }

    const words = cleanLlmCandidateLines(content, syllables.length);
    return words.map((word, i) => ({
      id: `cloud_llm_${i}_${word}`,
      text: word,
      comment: "",
      badges: undefined,
      score: 240 - i * 3,
      source: "qwen_daemon",
      consumedSyllables: spanCount > 0 ? spanCount : undefined,
    }));
  } catch {
    // Aborted, timed out, malformed JSON, or network unreachable — fail silently without ever logging credentials
    return [];
  } finally {
    clearTimeout(timer);
    ctx.signal.removeEventListener("abort", onParentAbort);
  }
}

export default definePlugin({
  id: "cloud_llm",
  name: "Alt+Return 云端大模型按需重排",
  version: "1.1.0",
  author: "Nexime Team",
  platforms: ["linux", "windows", "android"],
  triggers: ["Alt+Return"],
  description:
    "对标 Rime lua/llm (Alt+Return)：日常打字 100% 离线零流量，按下 Alt+Return 时非阻塞异步请求云端 LLM 生成高阶候选",
  settings: [
    {
      key: "endpoint",
      label: "OpenAI 兼容接口地址 (Endpoint)",
      description: "留空时自动读取 ~/.config/nexime/cloud_llm.json 或 ~/.config/rime-llm/config",
      group: "云端模型配置",
      type: "string",
      default: "",
      placeholder: "https://api.deepseek.com/v1/chat/completions",
    },
    {
      key: "model",
      label: "模型名称 (Model)",
      group: "云端模型配置",
      type: "string",
      default: "deepseek-chat",
      placeholder: "deepseek-chat / gpt-4o-mini / qwen-plus",
    },
    {
      key: "apiKey",
      label: "API 密钥 (API Key)",
      description: "掩码存储，仅在手动按下 Alt+Return 时发送请求",
      group: "云端模型配置",
      type: "secret",
      default: "",
      placeholder: "sk-...",
    },
    {
      key: "timeoutMs",
      label: "请求超时 (ms)",
      group: "推理参数",
      type: "number",
      default: 3500,
      min: 500,
      max: 5000,
      step: 250,
    },
    {
      key: "hint",
      label: "领域背景提示词 (Domain Hint)",
      description: "帮助云端模型优先输出特定领域词汇（如代码开发、ACG、学术论文）",
      group: "推理参数",
      type: "textarea",
      default: "",
      placeholder: "例如：TypeScript 系统编程、轻小说与日常对话",
    },
  ],
  onUnload() {
    pendingCloudTriggers.clear();
  },
  processors: [
    {
      name: "cloud_llm_processor",
      priority: 95,
      process: handleAltReturnProcessor,
    },
  ],
  translators: [
    {
      name: "cloud_llm_translator",
      mode: "async",
      priority: 98,
      timeoutMs: 5500,
      translate: translateCloudLlmOnDemand,
    },
  ],
});
