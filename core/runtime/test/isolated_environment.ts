import { afterAll, beforeAll } from "bun:test";
import { mkdirSync, mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

const root = mkdtempSync(join(tmpdir(), "nexime-test-"));

const directories = Object.entries({
  HOME: "home",
  XDG_CONFIG_HOME: "config",
  XDG_DATA_HOME: "data",
  XDG_RUNTIME_DIR: "runtime",
}).map(([key, name]) => [key, join(root, name)] as const);

for (const [key, dir] of directories) {
  process.env[key] = dir;
}

for (const key of [
  "NEXIME_CONFIG_DIR",
  "NEXIME_CONFIG_PATH",
  "NEXIME_DATA_DIR",
  "NEXIME_USER_DICT_PATH",
  "NEXIME_STICKERS_DIR",
  "NEXIME_USER_PLUGINS_DIR",
  "NEXIME_PLUGIN_SETTINGS_PATH",
  "NEXIME_CLOUD_LLM_CONFIG",
  "NEXIME_LLM_API_KEY",
  "NEXIME_SOCK",
  "NEXIME_PUBLIC_ORIGIN",
  "QWEN_PINYIN_SOCK",
]) {
  delete process.env[key];
}

export function useIsolatedEnvironment(): void {
  beforeAll(() => {
    mkdirSync(root, { recursive: true, mode: 0o700 });
    for (const [, dir] of directories) mkdirSync(dir, { mode: 0o700 });
  });
  afterAll(() => rmSync(root, { recursive: true, force: true }));
}
