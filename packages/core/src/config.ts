import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import path from "node:path";
import type { LayoutMode } from "@nexime/sdk";
import { normalizeOutputScript, type OutputScript } from "./chinese_script";
import { normalizeCloudPinyin, type CloudPinyinConfig } from "./cloud_pinyin";
import {
  DEFAULT_LLM_SUGGEST_CONFIG,
  normalizeLlmSuggestConfig,
  type LlmSuggestConfig,
} from "./llm_next_suggest";
import { getNeximeConfigDir } from "./paths";
import { SCHEMAS } from "./schemas";

export type { OutputScript } from "./chinese_script";
export { normalizeOutputScript } from "./chinese_script";
export type { LlmSuggestConfig } from "./llm_next_suggest";
export type QwenDevice = "cpu" | "gpu";

export interface NeximeUserConfig {
  schemaId: string;
  typoTolerant: boolean;
  outputScript?: OutputScript;
  uiScale: number;
  pageSize?: number;
  layout?: LayoutMode;
  llmSuggest: LlmSuggestConfig;
  cloudPinyin?: CloudPinyinConfig;
  qwenDevice?: QwenDevice;
}

const VALID_LAYOUTS = new Set<LayoutMode>(["horizontal", "vertical", "grid"]);

export function normalizePageSize(raw: unknown, fallback = 6): number {
  const n = Number(raw);
  if (Number.isFinite(n) && n >= 3 && n <= 10) {
    return Math.round(n);
  }
  return fallback;
}

export function normalizeLayoutMode(raw: unknown, fallback: LayoutMode = "horizontal"): LayoutMode {
  if (typeof raw === "string" && VALID_LAYOUTS.has(raw as LayoutMode)) {
    return raw as LayoutMode;
  }
  return fallback;
}

const DEFAULT_CONFIG: NeximeUserConfig = {
  schemaId: "microsoft",
  typoTolerant: true,
  outputScript: "simplified",
  uiScale: 1.0,
  pageSize: 6,
  layout: "horizontal",
  llmSuggest: { ...DEFAULT_LLM_SUGGEST_CONFIG },
  qwenDevice: "cpu",
};

export function getConfigPath(): string {
  if (process.env.NEXIME_CONFIG_PATH) {
    return process.env.NEXIME_CONFIG_PATH;
  }
  return path.join(getNeximeConfigDir(), "config.json");
}

export function loadUserConfig(): NeximeUserConfig {
  const cfgPath = getConfigPath();
  try {
    if (existsSync(cfgPath)) {
      const parsed = JSON.parse(readFileSync(cfgPath, "utf8")) as Partial<NeximeUserConfig> & {
        llm_suggest?: Record<string, unknown>;
      };
      const schemaId =
        typeof parsed.schemaId === "string" && SCHEMAS[parsed.schemaId]
          ? parsed.schemaId
          : DEFAULT_CONFIG.schemaId;
      const typoTolerant =
        typeof parsed.typoTolerant === "boolean"
          ? parsed.typoTolerant
          : DEFAULT_CONFIG.typoTolerant;
      const rawScale = Number(parsed.uiScale);
      const uiScale =
        Number.isFinite(rawScale) && rawScale >= 0.75 && rawScale <= 1.5
          ? rawScale
          : DEFAULT_CONFIG.uiScale;
      const pageSize = normalizePageSize(parsed.pageSize, DEFAULT_CONFIG.pageSize ?? 6);
      const layout = normalizeLayoutMode(parsed.layout, DEFAULT_CONFIG.layout ?? "horizontal");
      const outputScript = normalizeOutputScript(parsed.outputScript, "simplified");
      const rawLlm = (parsed.llmSuggest ?? parsed.llm_suggest) as
        | (Partial<LlmSuggestConfig> & Record<string, unknown>)
        | undefined;
      const llmSuggest = normalizeLlmSuggestConfig(rawLlm, { applyEnvApiKey: true });
      return {
        schemaId, typoTolerant, outputScript, uiScale, pageSize, layout, llmSuggest,
        cloudPinyin: normalizeCloudPinyin(parsed.cloudPinyin),
        qwenDevice: parsed.qwenDevice === "gpu" ? "gpu" : "cpu",
      };
    }
  } catch {
    // Fallback to defaults
  }
  const persistedInitial: NeximeUserConfig = {
    ...DEFAULT_CONFIG,
    llmSuggest: { ...DEFAULT_LLM_SUGGEST_CONFIG },
  };
  saveUserConfig(persistedInitial);
  return {
    ...persistedInitial,
    llmSuggest: normalizeLlmSuggestConfig(persistedInitial.llmSuggest, { applyEnvApiKey: true }),
  };
}

export function saveUserConfig(cfg: NeximeUserConfig): void {
  const cfgPath = getConfigPath();
  try {
    mkdirSync(path.dirname(cfgPath), { recursive: true });
    const sanitized: NeximeUserConfig = {
      schemaId: cfg.schemaId,
      typoTolerant: cfg.typoTolerant,
      outputScript: normalizeOutputScript(cfg.outputScript, "simplified"),
      uiScale: cfg.uiScale,
      pageSize: normalizePageSize(cfg.pageSize, 6),
      layout: normalizeLayoutMode(cfg.layout, "horizontal"),
      llmSuggest: normalizeLlmSuggestConfig(cfg.llmSuggest, { applyEnvApiKey: false }),
      cloudPinyin: normalizeCloudPinyin(cfg.cloudPinyin),
      qwenDevice: cfg.qwenDevice === "gpu" ? "gpu" : "cpu",
    };
    writeFileSync(cfgPath, JSON.stringify(sanitized, null, 2) + "\n", "utf8");
  } catch (err) {
    console.error("[NeximeConfig] Failed to save config:", err);
  }
}
