import { useIsolatedEnvironment } from "./isolated_environment";
import { expect, test } from "bun:test";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import path from "node:path";
import { getDefaultModelPath } from "../src/paths";
import { runCoreVerification } from "./verify_core";

useIsolatedEnvironment();

test("Nexime Core E2E Verification", async () => {
  await runCoreVerification(true);
}, 25000);

test("desktop model discovery prefers v2 over installed v3 and preserves overrides", () => {
  const dataHome = mkdtempSync(path.join(process.env.XDG_DATA_HOME!, "model-order-"));
  const dir = path.join(dataHome, "nexime");
  const keys = ["XDG_DATA_HOME", "NEXIME_MODEL_PATH", "QWEN_PINYIN_MODEL_PATH"] as const;
  const saved = keys.map((key) => process.env[key]);
  try {
    process.env.XDG_DATA_HOME = dataHome;
    delete process.env.NEXIME_MODEL_PATH;
    delete process.env.QWEN_PINYIN_MODEL_PATH;
    mkdirSync(dir);
    const file = (name: string) => path.join(dir, `qwen3-0.6b-${name}.gguf`);
    const q4 = file("pinyin-v2-q4_k_m");
    const q5 = file("pinyin-v2-q5_k_m");
    const v3 = file("v3-4scheme-5pct-q4_k_m");
    expect(getDefaultModelPath()).toBe(q4);
    writeFileSync(v3, "");
    expect(getDefaultModelPath()).toBe(v3);
    writeFileSync(q5, "");
    expect(getDefaultModelPath()).toBe(q5);
    writeFileSync(q4, "");
    expect(getDefaultModelPath()).toBe(q4);
    process.env.QWEN_PINYIN_MODEL_PATH = v3;
    expect(getDefaultModelPath()).toBe(v3);
    process.env.NEXIME_MODEL_PATH = q5;
    expect(getDefaultModelPath()).toBe(q5);
  } finally {
    keys.forEach((key, i) => {
      const value = saved[i];
      if (value === undefined) delete process.env[key];
      else process.env[key] = value;
    });
    rmSync(dataHome, { recursive: true, force: true });
  }
});
