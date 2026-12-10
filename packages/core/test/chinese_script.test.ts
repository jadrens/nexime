import { useIsolatedEnvironment } from "./isolated_environment";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { describe, expect, test } from "bun:test";
import type { RichCandidate, TranslationContext } from "@nexime/sdk";
import {
  convertChineseScript,
  normalizeCandidateScript,
  toSimplifiedChinese,
  toTraditionalChinese,
} from "../src/chinese_script";
import { deduplicateAndRankCandidates } from "../src/pipeline/candidate_ranking";
import { Session } from "../src/session";
import { SqliteLexiconTranslator } from "../src/translators/sqlite_lexicon";
import { UserDictTranslator } from "../src/translators/user_dict";

useIsolatedEnvironment();

describe("Centralized Output-Stage Chinese Script Normalization", () => {
  test("OpenCC-exact T2S and S2T phrase disambiguation", () => {
    expect(
      toSimplifiedChinese("我們先把API的並發問題修復一下，然後部署到docker。")
    ).toBe("我们先把API的并发问题修复一下，然后部署到docker。");

    // `乾隆` preserved while `乾燥` -> `干燥`
    expect(toSimplifiedChinese("乾隆皇帝覺得天氣很乾燥，頭髮很長")).toBe(
      "乾隆皇帝觉得天气很干燥，头发很长"
    );

    // 1-to-many S2T phrase disambiguation (`头发`->`頭髮`, `理发`->`理髮`, `发展`->`發展`, `皇后`->`皇后`, `后面`->`後面`, `干杯`->`乾杯`)
    expect(
      toTraditionalChinese("头发很长，理发店促进经济发展，皇后站在后面喝干杯")
    ).toBe("頭髮很長，理髮店促進經濟發展，皇后站在後面喝乾杯");
  });

  test("preserves single-glyph rare lookup in simplified mode while converting AI candidates", () => {
    const rareSingle: RichCandidate = {
      id: "sc_1",
      text: "鬱",
      comment: "",
      score: 40,
      source: "single_chars",
    };
    const aiMixed: RichCandidate = {
      id: "ai_1",
      text: "開發環境",
      comment: "",
      score: 210,
      source: "qwen_daemon",
    };

    expect(normalizeCandidateScript(rareSingle, "simplified").text).toBe("鬱");
    expect(normalizeCandidateScript(aiMixed, "simplified").text).toBe("开发环境");
    expect(normalizeCandidateScript(aiMixed, "traditional").text).toBe("開發環境");
  });

  test("deduplicateAndRankCandidates unifies Traditional AI output with Simplified lexicon for consensus boost", () => {
    const tmpDir = mkdtempSync(join(tmpdir(), "nexime-script-test-"));
    const lexicon = new SqliteLexiconTranslator(join(tmpDir, "test.sqlite"));
    const userDict = new UserDictTranslator(join(tmpDir, "user.sqlite"));
    try {
      const ctx: TranslationContext = {
        ic: "test",
        rawInput: "kaifa",
        schemaId: "quanpin",
        surroundingText: "",
        privateMode: true,
        typoTolerant: true,
        signal: new AbortController().signal,
        segments: [
          {
            tag: "pinyin",
            raw: "kaifa",
            expandedPinyin: "kaifa",
            displayPreedit: "kai fa",
            inlinePreedit: "kai fa",
            syllables: ["kai", "fa"],
          },
        ],
      };

      const raw: RichCandidate[] = [
        { id: "lex_0", text: "开发", comment: "", score: 180, source: "sqlite_lexicon", consumedSyllables: 2 },
        { id: "ai_0", text: "開發", comment: "", score: 200, source: "qwen_daemon", consumedSyllables: 2 },
      ];

      const simpRanked = deduplicateAndRankCandidates(raw, ctx, lexicon, userDict, "simplified");
      expect(simpRanked.length).toBe(1);
      expect(simpRanked[0].text).toBe("开发");
      // 200 + 12 consensus boost because AI `開發` normalized to `开发` and matched lexicon `开发`!
      expect(simpRanked[0].score).toBe(212);

      const tradRanked = deduplicateAndRankCandidates(raw, ctx, lexicon, userDict, "traditional");
      expect(tradRanked.length).toBe(1);
      expect(tradRanked[0].text).toBe("開發");
      expect(tradRanked[0].score).toBe(212);
    } finally {
      userDict.close();
      lexicon.close();
      rmSync(tmpDir, { recursive: true, force: true });
    }
  });

  test("Session post-commit LLM suggestions normalize and deduplicate by outputScript", () => {
    const s = new Session("test_ic");
    s.setPostCommitSuggestions(["測試一下", "测试一下", "沒問題"]);
    expect(s.asyncCandidates.map((c) => c.text)).toEqual(["测试一下", "没问题"]);

    s.clearCompose();
    s.setOutputScript("traditional");
    s.setPostCommitSuggestions(["头发", "后面", "皇后"]);
    expect(s.asyncCandidates.map((c) => c.text)).toEqual(["頭髮", "後面", "皇后"]);
    expect(convertChineseScript("干净", "traditional")).toBe("乾淨");
  });
});
