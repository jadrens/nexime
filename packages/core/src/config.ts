import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import path from "node:path";
import { getNeximeConfigDir } from "./paths";
import { SCHEMAS } from "./schemas";

export interface NeximeUserConfig {
  schemaId: string;
  typoTolerant: boolean;
  uiScale: number;
}

const DEFAULT_CONFIG: NeximeUserConfig = {
  schemaId: "microsoft",
  typoTolerant: true,
  uiScale: 1.0,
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
      const parsed = JSON.parse(readFileSync(cfgPath, "utf8")) as Partial<NeximeUserConfig>;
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
      return { schemaId, typoTolerant, uiScale };
    }
  } catch {
    // Fallback to defaults
  }
  const initial = { ...DEFAULT_CONFIG };
  saveUserConfig(initial);
  return initial;
}

export function saveUserConfig(cfg: NeximeUserConfig): void {
  const cfgPath = getConfigPath();
  try {
    mkdirSync(path.dirname(cfgPath), { recursive: true });
    writeFileSync(cfgPath, JSON.stringify(cfg, null, 2) + "\n", "utf8");
  } catch (err) {
    console.error("[NeximeConfig] Failed to save config:", err);
  }
}
