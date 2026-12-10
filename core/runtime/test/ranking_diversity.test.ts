import { useIsolatedEnvironment } from "./isolated_environment";
import { afterAll, beforeAll, describe, expect, test } from "bun:test";
import { mkdirSync, rmSync } from "node:fs";
import net from "node:net";
import path from "node:path";
import { NeximePipeline } from "../src/pipeline";
import { PluginHost } from "../src/plugin_host";
import { expandInputBySchema } from "../src/schemas";
import { QwenDaemonTranslator } from "../src/translators/qwen_daemon";
import { SqliteLexiconTranslator } from "../src/translators/sqlite_lexicon";
import { UserDictTranslator } from "../src/translators/user_dict";
import { fixtureLexicon } from "./lexicon_fixture";

useIsolatedEnvironment();

interface MockDaemonRequest {
  op?: string;
  py?: string;
  ctx?: string;
  top_k?: number;
  typo_tolerant?: boolean;
  hint_candidates?: string[];
  device?: string;
}

function startMockDaemonServer(
  sockPath: string,
  handler: (req: MockDaemonRequest) => string[]
): Promise<{ server: net.Server; requests: MockDaemonRequest[]; close: () => Promise<void> }> {
  return new Promise((resolve, reject) => {
    const requests: MockDaemonRequest[] = [];
    rmSync(sockPath, { force: true });
    const server = net.createServer((sock) => {
      let buf = "";
      sock.on("data", (chunk) => {
        buf += chunk.toString("utf8");
        let nl = buf.indexOf("\n");
        while (nl !== -1) {
          const line = buf.slice(0, nl).trim();
          buf = buf.slice(nl + 1);
          if (line) {
            try {
              const req = JSON.parse(line) as MockDaemonRequest;
              if (req.op === "warmup" || req.op === "ping") {
                if (req.op === "warmup") requests.push(req);
                sock.write(JSON.stringify({ ok: true }) + "\n");
              } else {
                requests.push(req);
                const cands = handler(req);
                sock.write(
                  JSON.stringify({
                    ok: true,
                    candidates: cands,
                    segments: [],
                    ms: 12,
                  }) + "\n"
                );
              }
            } catch {
              sock.write(JSON.stringify({ ok: false, error: "bad json" }) + "\n");
            }
          }
          nl = buf.indexOf("\n");
        }
      });
    });
    server.once("error", reject);
    server.listen(sockPath, () => {
      resolve({
        server,
        requests,
        close: () =>
          new Promise<void>((res) => {
            server.close(() => {
              rmSync(sockPath, { force: true });
              res();
            });
          }),
      });
    });
  });
}

describe("Long-text lexicon/fuzzy recall & Page-1 anti-AI-monopoly diversity", () => {
  const tmpDir = `/tmp/nexime-rank-div-test-${process.pid}`;
  let lexicon: SqliteLexiconTranslator;

  beforeAll(() => {
    mkdirSync(tmpDir, { recursive: true });
    lexicon = fixtureLexicon(tmpDir);
  });

  afterAll(() => {
    lexicon.close();
    rmSync(tmpDir, { recursive: true, force: true });
  });

  test("Microsoft Shuangpin limjclxduizvkextde expands cleanly and recalls 黎曼猜想是最科学的 + 4-char prefix 黎曼猜想", () => {
    const exp = expandInputBySchema("limjclxduizvkextde", "microsoft");
    expect(exp.syllables).toEqual([
      "li",
      "man",
      "cai",
      "xiang",
      "shi",
      "zui",
      "ke",
      "xue",
      "de",
    ]);

    const cands = lexicon.translate({
      ic: "test_ms",
      program: "test",
      surroundingCtx: "",
      rawInput: "limjclxduizvkextde",
      schemaId: "microsoft",
      typoTolerant: true,
      signal: new AbortController().signal,
      segments: [
        {
          tag: "shuangpin",
          raw: "limjclxduizvkextde",
          expandedPinyin: exp.expandedPinyin,
          displayPreedit: exp.displayPreedit,
          inlinePreedit: exp.inlinePreedit,
          syllables: exp.syllables,
          spans: exp.spans,
        },
      ],
    });

    expect(cands[0]?.text).toBe("黎曼猜想是最科学的");
    expect(cands[0]?.source).toBe("sentence_dag");
    expect(cands.some((c) => c.text === "黎曼猜想" && c.consumedSyllables === 4)).toBe(true);
    expect(cands.some((c) => c.text === "黎曼" && c.consumedSyllables === 2)).toBe(true);
  });

  test("sentence_dag supports long-text fuzzy recall (an/ang, sh/s, l/n) when typoTolerant=true", () => {
    // 1. an/ang (`xian` vs `xiang`) + sh/s (`si` vs `shi`)
    const fuzzySyls = ["li", "man", "cai", "xian", "si", "zui", "ke", "xue", "de"];
    const fuzzyCands = lexicon.translate({
      ic: "test_fuzzy_1",
      program: "test",
      surroundingCtx: "",
      rawInput: fuzzySyls.join(""),
      schemaId: "quanpin",
      typoTolerant: true,
      signal: new AbortController().signal,
      segments: [
        {
          tag: "pinyin",
          raw: fuzzySyls.join(""),
          expandedPinyin: fuzzySyls.join("'"),
          displayPreedit: fuzzySyls.join("'"),
          syllables: fuzzySyls,
        },
      ],
    });
    expect(fuzzyCands.some((c) => c.text.startsWith("黎曼猜想") && c.text.endsWith("科学的"))).toBe(
      true
    );

    // 2. l/n initial swap (`ni` vs `li`)
    const lnSyls = ["ni", "man", "cai", "xiang", "shi", "zui", "ke", "xue", "de"];
    const lnCands = lexicon.translate({
      ic: "test_fuzzy_ln",
      program: "test",
      surroundingCtx: "",
      rawInput: lnSyls.join(""),
      schemaId: "quanpin",
      typoTolerant: true,
      signal: new AbortController().signal,
      segments: [
        {
          tag: "pinyin",
          raw: lnSyls.join(""),
          expandedPinyin: lnSyls.join("'"),
          displayPreedit: lnSyls.join("'"),
          syllables: lnSyls,
        },
      ],
    });
    expect(lnCands.some((c) => c.text === "黎曼猜想是最科学的")).toBe(true);

    // 3. With typoTolerant=false, fuzzy l/n swap should NOT fabricate 黎曼猜想
    const strictCands = lexicon.translate({
      ic: "test_strict_ln",
      program: "test",
      surroundingCtx: "",
      rawInput: lnSyls.join(""),
      schemaId: "quanpin",
      typoTolerant: false,
      signal: new AbortController().signal,
      segments: [
        {
          tag: "pinyin",
          raw: lnSyls.join(""),
          expandedPinyin: lnSyls.join("'"),
          displayPreedit: lnSyls.join("'"),
          syllables: lnSyls,
        },
      ],
    });
    expect(strictCands.some((c) => c.text === "黎曼猜想是最科学的")).toBe(false);
  });

  test("pipeline sends hint_candidates to daemon and prevents AI/same-prefix monopoly on Page 1", async () => {
    const sockPath = path.join(tmpDir, "mock_qwen_worst.sock");
    const mock = await startMockDaemonServer(sockPath, () => [
      "粒慢猜想是最科学的",
      "粒棉猜想是最科学的",
      "粒棉才像是最科学的",
      "粒棉才像是最科学地",
      "粒棉猜想是最科学地",
    ]);

    const userDict = new UserDictTranslator(path.join(tmpDir, "ud_worst.sqlite"));
    const qwenDaemon = new QwenDaemonTranslator({
      socketPath: sockPath,
      debounceMs: 0,
      timeoutMs: 1500,
    });
    const pluginHost = new PluginHost({
      userDir: path.join(tmpDir, "empty-plugins-1"),
    });
    const pipeline = new NeximePipeline({
      pluginHost,
      userDict,
      lexicon,
      qwenDaemon,
      defaultSchemaId: "microsoft",
      persistConfig: false,
    });

    let asyncDoneResolve!: () => void;
    const asyncDone = new Promise<void>((res) => {
      asyncDoneResolve = res;
    });
    pipeline.onAsyncStateUpdate = () => {
      asyncDoneResolve();
    };

    try {
      pipeline.sessions.qwenDevice = "gpu";
      pipeline.simulateInput({
        ic: "ic_riemann_worst",
        schemaId: "microsoft",
        input: "limjclxduizvkextde",
      });
      await asyncDone;

      // 1. Daemon must have received hint_candidates containing 黎曼猜想是最科学的
      expect(mock.requests.length).toBeGreaterThanOrEqual(1);
      const predict = mock.requests.find((req) => req.op === "predict");
      expect(predict?.device).toBe("gpu");
      expect(mock.requests.find((req) => req.op === "warmup")?.device).toBe("gpu");
      expect(predict?.hint_candidates).toBeDefined();
      expect(predict?.hint_candidates).toContain("黎曼猜想是最科学的");

      // 2. Inspect Page 1 (first 6 candidates)
      const session = pipeline.sessions.getOrCreate("ic_riemann_worst");
      const page1 = session.pageCandidates;
      expect(page1.length).toBe(6);

      // Never all qwen_daemon on Page 1; at most 2 qwen_daemon-only slots on long sentences
      const aiOnPage1 = page1.filter((c) => c.source === "qwen_daemon");
      expect(aiOnPage1.length).toBe(0);
      expect(page1.every((c) => c.source === "qwen_daemon")).toBe(false);

      // At most 1 AI candidate sharing the `粒棉` 2-char prefix on Page 1
      const limianOnPage1 = page1.filter((c) => c.text.startsWith("粒棉"));
      expect(limianOnPage1.length).toBeLessThanOrEqual(1);

      // Guaranteed non-AI full-sentence DAG candidate on Page 1
      expect(page1.some((c) => c.text === "黎曼猜想是最科学的")).toBe(true);

      // Guaranteed multi-char prefix word(s) on Page 1 so user can pick 黎曼猜想 / 黎曼
      expect(page1.some((c) => c.text === "黎曼猜想" && c.consumedSyllables === 4)).toBe(true);
      expect(page1.some((c) => c.text === "黎曼" && c.consumedSyllables === 2)).toBe(true);

      // Extra `粒棉*` variants are still accessible in the async row.
      const allLimian = session.asyncCandidates.filter((c) => c.text.startsWith("粒棉"));
      expect(allLimian.length).toBe(4);
    } finally {
      qwenDaemon.close();
      userDict.close();
      await mock.close();
    }
  });

  test("AI + sentence_dag consensus promotes 黎曼猜想是最科学的 to #1 even if AI ranked it #2", async () => {
    const sockPath = path.join(tmpDir, "mock_qwen_consensus.sock");
    const mock = await startMockDaemonServer(sockPath, () => [
      "粒慢猜想是最科学的",
      "黎曼猜想是最科学的",
      "粒棉猜想是最科学的",
      "粒棉才像是最科学的",
    ]);

    const userDict = new UserDictTranslator(path.join(tmpDir, "ud_consensus.sqlite"));
    const qwenDaemon = new QwenDaemonTranslator({
      socketPath: sockPath,
      debounceMs: 0,
      timeoutMs: 1500,
    });
    const pluginHost = new PluginHost({
      userDir: path.join(tmpDir, "empty-plugins-2"),
    });
    const pipeline = new NeximePipeline({
      pluginHost,
      userDict,
      lexicon,
      qwenDaemon,
      defaultSchemaId: "microsoft",
      persistConfig: false,
    });

    let asyncDoneResolve!: () => void;
    const asyncDone = new Promise<void>((res) => {
      asyncDoneResolve = res;
    });
    pipeline.onAsyncStateUpdate = () => {
      asyncDoneResolve();
    };

    try {
      pipeline.simulateInput({
        ic: "ic_riemann_consensus",
        schemaId: "microsoft",
        input: "limjclxduizvkextde",
      });
      await asyncDone;

      const session = pipeline.sessions.getOrCreate("ic_riemann_consensus");
      const page1 = session.pageCandidates;
      expect(page1[0]?.text).toBe("黎曼猜想是最科学的");
      expect(page1.some((c) => c.text === "黎曼猜想" && c.consumedSyllables === 4)).toBe(true);
    } finally {
      qwenDaemon.close();
      userDict.close();
      await mock.close();
    }
  });
});
