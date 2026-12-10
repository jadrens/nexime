import { existsSync } from "node:fs";
import os from "node:os";
import path from "node:path";

const ASSET_ENV_VARS: Record<string, string[]> = {
  "pinyin_lexicon.sqlite": ["NEXIME_LEXICON_PATH"],
  "typo_graph.json": ["NEXIME_TYPO_GRAPH_PATH"],
  "single_chars.json": ["NEXIME_SINGLE_CHARS_PATH"],
  "custom_phrases.json": ["NEXIME_CUSTOM_PHRASES_PATH"],
  "rime_base_words.sqlite": ["NEXIME_BASE_WORDS_PATH"],
  "user_dict.sqlite": ["NEXIME_USER_DICT_PATH"],
};

export function getXdgConfigHome(): string {
  return process.env.XDG_CONFIG_HOME || path.join(os.homedir(), ".config");
}

export function getXdgDataHome(): string {
  return process.env.XDG_DATA_HOME || path.join(os.homedir(), ".local", "share");
}

export function getXdgRuntimeDir(): string {
  if (process.env.XDG_RUNTIME_DIR) {
    return process.env.XDG_RUNTIME_DIR;
  }
  const uid = process.getuid?.() ?? 1000;
  return `/run/user/${uid}`;
}

export function getNeximeConfigDir(): string {
  return process.env.NEXIME_CONFIG_DIR || path.join(getXdgConfigHome(), "nexime");
}

export function getUserPluginsDir(): string {
  return process.env.NEXIME_USER_PLUGINS_DIR || path.join(getNeximeConfigDir(), "plugins");
}

export function getPluginSettingsPath(): string {
  return (
    process.env.NEXIME_PLUGIN_SETTINGS_PATH ||
    path.join(getNeximeConfigDir(), "plugin_settings.json")
  );
}

export function getNeximeDataDir(): string {
  return process.env.NEXIME_DATA_DIR || path.join(getXdgDataHome(), "nexime");
}

export function resolveDataAsset(filename: string, envVarName?: string): string {
  const candidatesEnv = [
    ...(envVarName ? [envVarName] : []),
    ...(ASSET_ENV_VARS[filename] ?? []),
  ];
  for (const key of candidatesEnv) {
    const val = process.env[key];
    if (val && val.trim().length > 0) {
      return val;
    }
  }

  const primaryPath = path.join(getNeximeDataDir(), filename);
  if (existsSync(primaryPath)) {
    return primaryPath;
  }

  const legacyPath = path.join(getXdgDataHome(), "qwen-pinyin", filename);
  if (existsSync(legacyPath)) {
    return legacyPath;
  }

  return primaryPath;
}

export function getDefaultLexiconPath(): string {
  return resolveDataAsset("pinyin_lexicon.sqlite", "NEXIME_LEXICON_PATH");
}

export function getDefaultTypoGraphPath(): string {
  return resolveDataAsset("typo_graph.json", "NEXIME_TYPO_GRAPH_PATH");
}

export function getDefaultModelPath(): string {
  const defaultModel = "qwen3-0.6b-pinyin-v2-q4_k_m.gguf";
  const override = [process.env.NEXIME_MODEL_PATH, process.env.QWEN_PINYIN_MODEL_PATH]
    .find((value) => value?.trim());
  if (override) return override;
  for (const cand of [
    defaultModel,
    "qwen3-0.6b-pinyin-v2-q5_k_m.gguf",
    "qwen3-0.6b-pinyin-v2-q8_0.gguf",
    "qwen3-0.6b-v3-4scheme-5pct-q8_0.gguf",
    "qwen3-0.6b-v3-4scheme-5pct-q4_k_m.gguf",
    "qwen3-0.6b-pinyin-v3-q4_k_m.gguf",
  ]) {
    const resolved = resolveDataAsset(cand);
    if (existsSync(resolved)) {
      return resolved;
    }
  }
  return resolveDataAsset(defaultModel);
}

export function getDefaultSingleCharsPath(): string {
  return resolveDataAsset("single_chars.json", "NEXIME_SINGLE_CHARS_PATH");
}

export function getDefaultCustomPhrasesPath(): string {
  return resolveDataAsset("custom_phrases.json", "NEXIME_CUSTOM_PHRASES_PATH");
}

export function getDefaultBaseWordsPath(): string {
  return resolveDataAsset("rime_base_words.sqlite", "NEXIME_BASE_WORDS_PATH");
}

export function getDefaultUserDictPath(): string {
  return process.env.NEXIME_USER_DICT_PATH || path.join(getNeximeDataDir(), "user_dict.sqlite");
}

export function getDefaultStickersDir(): string {
  return process.env.NEXIME_STICKERS_DIR || path.join(getNeximeDataDir(), "stickers");
}
