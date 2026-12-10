import { useIsolatedEnvironment } from "./isolated_environment";
import { describe, expect, test } from "bun:test";
import { expandInputBySchema, getSchema, hasSchema, SCHEMAS } from "../src/schemas";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fixtureLexicon } from "./lexicon_fixture";

useIsolatedEnvironment();

describe("Core kernel default Wubi 86 & Wubi-Pinyin support", () => {
  test("wubi86 and wubi_pinyin are registered by default in core SCHEMAS", () => {
    expect(hasSchema("wubi86")).toBe(true);
    expect(hasSchema("wubi_pinyin")).toBe(true);
    expect(getSchema("wubi86").type).toBe("wubi");
    expect(getSchema("wubi_pinyin").type).toBe("wubi");
    expect(SCHEMAS.wubi86.shortName).toBe("五笔");
    expect(SCHEMAS.wubi_pinyin.shortName).toBe("五拼");

    const expanded = expandInputBySchema("ggtt", "wubi86");
    expect(expanded.cleanPinyin).toBe("ggtt");
    expect(expanded.syllables).toEqual(["ggtt"]);
  });

  test("SqliteLexiconTranslator translates Wubi 86 codes, z-reverse lookup, and wubi_pinyin mix", () => {
    const dir = mkdtempSync(join(tmpdir(), "nexime-wubi-"));
    const lexicon = fixtureLexicon(dir);
    try {
      const wubiCands = lexicon.translate({
        ic: "test-wubi",
        program: "test",
        surroundingCtx: "",
        rawInput: "ggtt",
        schemaId: "wubi86",
        typoTolerant: false,
        signal: new AbortController().signal,
        segments: [
          {
            tag: "wubi",
            raw: "ggtt",
            expandedPinyin: "ggtt",
            displayPreedit: "ggtt",
            syllables: ["ggtt"],
          },
        ],
      });
      expect(wubiCands.length).toBeGreaterThan(0);
      expect(wubiCands[0]?.text).toBe("五笔");

      const revCands = lexicon.translate({
        ic: "test-wubi-rev",
        program: "test",
        surroundingCtx: "",
        rawInput: "znihao",
        schemaId: "wubi86",
        typoTolerant: false,
        signal: new AbortController().signal,
        segments: [
          {
            tag: "wubi",
            raw: "znihao",
            expandedPinyin: "znihao",
            displayPreedit: "znihao",
            syllables: ["znihao"],
          },
        ],
      });
      expect(revCands.some((c) => c.text === "你好")).toBe(true);

      const mixCands = lexicon.translate({
        ic: "test-wubi-mix",
        program: "test",
        surroundingCtx: "",
        rawInput: "nihao",
        schemaId: "wubi_pinyin",
        typoTolerant: false,
        signal: new AbortController().signal,
        segments: [
          {
            tag: "wubi",
            raw: "nihao",
            expandedPinyin: "nihao",
            displayPreedit: "nihao",
            syllables: ["nihao"],
          },
        ],
      });
      expect(mixCands.some((c) => c.text === "你好")).toBe(true);
    } finally {
      lexicon.close();
      rmSync(dir, { recursive: true, force: true });
    }
  });
});
