import type { LayoutMode } from "@nexime/sdk";
import { CLOUD_PINYIN_PROVIDERS, type CloudPinyinProvider } from "./cloud_pinyin";
import { hasSchema } from "./schemas";

export function parseFcitxSettings(raw: unknown) {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) {
    throw new Error("invalid_fcitx_settings");
  }
  const {
    schemaId, typoTolerant, outputScript, layout, pageSize, uiScale,
    cloudPinyin, qwenEnabled, qwenDevice, asyncPlugins, llmSuggest,
  } = raw as Record<string, unknown>;
  const cloud = cloudPinyin as { enabled?: unknown; provider?: unknown } | null;
  if (typeof schemaId !== "string" || !hasSchema(schemaId) ||
      typeof typoTolerant !== "boolean" ||
      (outputScript !== "simplified" && outputScript !== "traditional") ||
      (layout !== "horizontal" && layout !== "vertical" && layout !== "grid") ||
      typeof pageSize !== "number" || !Number.isInteger(pageSize) || pageSize < 3 || pageSize > 10 ||
      typeof uiScale !== "number" || !(uiScale >= 0.75 && uiScale <= 1.5) ||
      typeof cloud?.enabled !== "boolean" || !CLOUD_PINYIN_PROVIDERS.includes(cloud.provider as CloudPinyinProvider) ||
      typeof qwenEnabled !== "boolean" || (qwenDevice !== "cpu" && qwenDevice !== "gpu") ||
      typeof asyncPlugins !== "boolean" || typeof llmSuggest !== "boolean") {
    throw new Error("invalid_fcitx_settings");
  }
  return {
    schemaId, typoTolerant, outputScript, layout: layout as LayoutMode, pageSize, uiScale,
    cloudPinyin: { enabled: cloud.enabled, provider: cloud.provider as CloudPinyinProvider },
    qwenEnabled, qwenDevice, asyncPlugins, llmSuggest,
  } as const;
}
