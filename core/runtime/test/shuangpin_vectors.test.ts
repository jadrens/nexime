import { useIsolatedEnvironment } from "./isolated_environment";
import { describe, expect, test } from "bun:test";
import path from "node:path";
import {
  SCHEMAS,
  expandInputBySchema,
  shouldConsumeSemicolonAsShuangpin,
} from "../src/schemas";

useIsolatedEnvironment();

interface GoldenSuite {
  version: number;
  schemas: Array<{
    id: string;
    name: string;
    shortName: string;
    type: "shuangpin" | "quanpin";
    usesSemicolon: boolean;
  }>;
  vectors: Array<{
    id: string;
    schemaId: string;
    rawInput: string;
    note: string;
    expected: {
      syllables: string[];
      spans: Array<{ syllable: string; rawStart: number; rawEnd: number }>;
      expandedPinyin: string;
      cleanPinyin: string;
      displayPreedit: string;
      inlinePreedit: string;
      auxFilter: string | null;
    };
  }>;
  semicolonVectors: Array<{
    id: string;
    schemaId: string;
    rawInput: string;
    note: string;
    expectedConsume: boolean;
  }>;
}

describe("Cross-platform Shuangpin golden test vectors", async () => {
  const vectorsPath = path.resolve(
    import.meta.dir,
    "../../../package/sdk/test-vectors/shuangpin_vectors.json"
  );
  const suite = (await Bun.file(vectorsPath).json()) as GoldenSuite;

  test("schema metadata parity", () => {
    expect(suite.schemas.length).toBeGreaterThanOrEqual(6);
    for (const s of suite.schemas) {
      const local = SCHEMAS[s.id];
      expect(local).toBeDefined();
      expect(local.type).toBe(s.type);
      expect(Boolean(local.usesSemicolon)).toBe(s.usesSemicolon);
    }
  });

  test("all 44+ decode vectors match expandInputBySchema", () => {
    for (const vec of suite.vectors) {
      const actual = expandInputBySchema(vec.rawInput, vec.schemaId);
      expect(actual.syllables).toEqual(vec.expected.syllables);
      expect(actual.spans).toEqual(vec.expected.spans);
      expect(actual.expandedPinyin).toBe(vec.expected.expandedPinyin);
      expect(actual.cleanPinyin).toBe(vec.expected.cleanPinyin);
      expect(actual.displayPreedit).toBe(vec.expected.displayPreedit);
      expect(actual.inlinePreedit).toBe(vec.expected.inlinePreedit);
      expect(actual.auxFilter ?? null).toBe(vec.expected.auxFilter);
    }
  });

  test("all semicolon disambiguation vectors match shouldConsumeSemicolonAsShuangpin", () => {
    for (const sv of suite.semicolonVectors) {
      expect(shouldConsumeSemicolonAsShuangpin(sv.rawInput, sv.schemaId)).toBe(
        sv.expectedConsume
      );
    }
  });
});
