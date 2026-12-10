import { useIsolatedEnvironment } from "./isolated_environment";
import { describe, expect, test } from "bun:test";
import { convertRomajiToKana, hiraganaToKatakana, translateJapaneseRomaji } from "../src/japanese_romaji";
import { expandInputBySchema, getSchema } from "../src/schemas";

useIsolatedEnvironment();

describe("Japanese Romaji core engine", () => {
  test("converts standard romaji, sokuon, moraic n, digraphs and choonpu", () => {
    expect(convertRomajiToKana("konnnichiha").finalizedHiragana).toBe("こんにちは");
    expect(translateJapaneseRomaji("konnichiwa")[0]?.text).toBe("こんにちは");
    expect(convertRomajiToKana("nihongo").finalizedHiragana).toBe("にほんご");
    expect(convertRomajiToKana("toukyou").finalizedHiragana).toBe("とうきょう");
    expect(convertRomajiToKana("chotto").finalizedHiragana).toBe("ちょっと");
    expect(convertRomajiToKana("ko-hi-").finalizedHiragana).toBe("こーひー");
    expect(convertRomajiToKana("hokkaidou").finalizedHiragana).toBe("ほっかいどう");
    expect(hiraganaToKatakana("こーひー")).toBe("コーヒー");
  });

  test("returns Kanji, Hiragana, Katakana, and Romaji candidates", () => {
    const cands = translateJapaneseRomaji("nihongo");
    const texts = cands.map((c) => c.text);
    expect(texts[0]).toBe("日本語");
    expect(texts).toContain("にほんご");
    expect(texts).toContain("ニホンゴ");
    expect(texts).toContain("nihongo");
  });

  test("supports multi-word clause conversion and prefix completion", () => {
    const clause = translateJapaneseRomaji("kyouhanihongowobenkyousuru");
    expect(clause[0]?.text).toBe("今日は日本語を勉強する");

    const prefix = translateJapaneseRomaji("ariga");
    expect(prefix.map((c) => c.text)).toContain("ありがとう");
  });

  test("converts wide Kanji vocabulary from bundled Mozc dictionary", () => {
    expect(translateJapaneseRomaji("sakura").map((c) => c.text)).toContain("桜");
    expect(translateJapaneseRomaji("keizai").map((c) => c.text)).toContain("経済");
    expect(translateJapaneseRomaji("shinjuku").map((c) => c.text)).toContain("新宿");
    expect(translateJapaneseRomaji("shakai").map((c) => c.text)).toContain("社会");
  });

  test("registers japanese schema and expands preedit to kana", () => {
    const schema = getSchema("japanese");
    expect(schema.id).toBe("japanese");
    expect(schema.type).toBe("japanese");
    const expanded = expandInputBySchema("nihongo", "japanese");
    expect(expanded.displayPreedit).toBe("にほんご");
    expect(expanded.inlinePreedit).toBe("にほんご");
  });
});
