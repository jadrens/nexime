import { useIsolatedEnvironment } from "./isolated_environment";
import { afterEach, describe, expect, test } from "bun:test";
import { mkdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import path from "node:path";
import { loadUserConfig } from "../src/config";
import {
  LlmNextWordSuggester,
  normalizeChatCompletionsUrl,
  parseLlmNextSuggestions,
} from "../src/llm_next_suggest";
import { NeximePipeline, type StateUpdatePayload } from "../src/pipeline";
import { PluginHost } from "../src/plugin_host";
import { fixtureLexicon } from "./lexicon_fixture";
import { UserDictTranslator } from "../src/translators/user_dict";

useIsolatedEnvironment();

function makeOpenAiCompletion(content: string): string {
  return JSON.stringify({
    id: "chatcmpl-test",
    object: "chat.completion",
    choices: [
      {
        index: 0,
        message: {
          role: "assistant",
          content,
        },
        finish_reason: "stop",
      },
    ],
  });
}

describe("normalizeChatCompletionsUrl", () => {
  test("accepts https URLs and normalizes chat/completions path", () => {
    expect(normalizeChatCompletionsUrl("https://api.openai.com/v1")).toBe(
      "https://api.openai.com/v1/chat/completions"
    );
    expect(normalizeChatCompletionsUrl("https://api.openai.com/v1/")).toBe(
      "https://api.openai.com/v1/chat/completions"
    );
    expect(normalizeChatCompletionsUrl("https://api.openai.com/v1/chat/completions")).toBe(
      "https://api.openai.com/v1/chat/completions"
    );
    expect(normalizeChatCompletionsUrl("https://api.deepseek.com")).toBe(
      "https://api.deepseek.com/v1/chat/completions"
    );
    expect(normalizeChatCompletionsUrl("https://openrouter.ai/api/v1")).toBe(
      "https://openrouter.ai/api/v1/chat/completions"
    );
  });

  test("allows http ONLY for loopback and private LAN addresses", () => {
    expect(normalizeChatCompletionsUrl("http://127.0.0.1:11434")).toBe(
      "http://127.0.0.1:11434/v1/chat/completions"
    );
    expect(normalizeChatCompletionsUrl("http://localhost:8080/v1")).toBe(
      "http://localhost:8080/v1/chat/completions"
    );
    expect(normalizeChatCompletionsUrl("http://[::1]:11434/v1")).toBe(
      "http://[::1]:11434/v1/chat/completions"
    );
    expect(normalizeChatCompletionsUrl("http://192.168.1.50:8000/v1")).toBe(
      "http://192.168.1.50:8000/v1/chat/completions"
    );
    expect(normalizeChatCompletionsUrl("http://10.0.0.8:11434")).toBe(
      "http://10.0.0.8:11434/v1/chat/completions"
    );
    expect(normalizeChatCompletionsUrl("http://172.16.4.2:8080/v1")).toBe(
      "http://172.16.4.2:8080/v1/chat/completions"
    );
  });

  test("rejects public http, invalid schemes, credentials, and control chars", () => {
    expect(normalizeChatCompletionsUrl("http://api.openai.com/v1")).toBeNull();
    expect(normalizeChatCompletionsUrl("http://8.8.8.8:8080/v1")).toBeNull();
    expect(normalizeChatCompletionsUrl("http://172.32.0.1/v1")).toBeNull();
    expect(normalizeChatCompletionsUrl("http://0.0.0.0:8080/v1")).toBeNull();
    expect(normalizeChatCompletionsUrl("ftp://api.openai.com/v1")).toBeNull();
    expect(normalizeChatCompletionsUrl("file:///etc/passwd")).toBeNull();
    expect(normalizeChatCompletionsUrl("https://user:pass@api.openai.com/v1")).toBeNull();
    expect(normalizeChatCompletionsUrl("https://api.openai.com/v1\r\nEvil: 1")).toBeNull();
    expect(normalizeChatCompletionsUrl("")).toBeNull();
  });
});

describe("parseLlmNextSuggestions", () => {
  test("strips <think> blocks and markdown fences before parsing JSON array", () => {
    const content =
      "<think>\n用户在谈论天气，下一句大概率是真不错或怎么样。\n</think>\n" +
      "```json\n" +
      '["真不错", "怎么样", "很凉快", "适合出门"]\n' +
      "```";
    const parsed = parseLlmNextSuggestions(makeOpenAiCompletion(content), "今天天气", 6);
    expect(parsed).toEqual(["真不错", "怎么样", "很凉快", "适合出门"]);
  });

  test("falls back cleanly to numbered / bulleted / newline lists", () => {
    const content =
      "<think>思考中...</think>\n" +
      "1. 真不错\n" +
      "2. 怎么样\n" +
      "- 很舒服\n" +
      "• 去公园";
    const parsed = parseLlmNextSuggestions(makeOpenAiCompletion(content), "今天天气", 6);
    expect(parsed).toEqual(["真不错", "怎么样", "很舒服", "去公园"]);
  });

  test("filters duplicates, noise, refusal chatter, and trailing context echoes", () => {
    const content = JSON.stringify([
      "今天天气", // exact echo
      "天气", // suffix echo
      "今天天气真不错", // prefix echo -> strips to "真不错"
      "真不错", // duplicate after strip
      "null",
      "...",
      "作为AI我无法预测",
      "这是一个超过二十四个字符的特别特别长而且完全不适合当输入法联想词的句子",
      "挺好的",
      "适合散步",
    ]);
    const parsed = parseLlmNextSuggestions(makeOpenAiCompletion(content), "今天天气", 6);
    expect(parsed).toEqual(["真不错", "挺好的", "适合散步"]);
  });

  test("preserves contextual punctuation suggestions like ？, ！, ，, 。, ～, ……", () => {
    const content = JSON.stringify(["？", "呢？", "！", "～", "……", "，", "。"]);
    expect(parseLlmNextSuggestions(makeOpenAiCompletion(content), "你在干嘛", 7)).toEqual([
      "？",
      "呢？",
      "！",
      "～",
      "……",
      "，",
      "。",
    ]);
    // Echo guard: if context already ends with ？, do not suggest standalone ？ again
    expect(parseLlmNextSuggestions(makeOpenAiCompletion(JSON.stringify(["？", "怎么了"])), "你在干嘛？", 6)).toEqual([
      "怎么了",
    ]);
  });

  test("respects limit parameter", () => {
    const content = JSON.stringify(["一", "二", "三", "四", "五", "六", "七"]);
    expect(parseLlmNextSuggestions(makeOpenAiCompletion(content), "测试", 3)).toEqual([
      "一",
      "二",
      "三",
    ]);
  });
});

describe("LlmNextWordSuggester cache, circuit breaker, timeout, and abort", () => {
  test("fetches suggestions, sends auth header, and serves LRU cache hits within TTL", async () => {
    let nowMs = 1_000_000;
    let fetchCount = 0;
    let lastUrl = "";
    let lastAuth = "";

    const suggester = new LlmNextWordSuggester({
      config: {
        enabled: true,
        baseUrl: "https://api.openai.com/v1",
        apiKey: "sk-test-key",
        model: "gpt-4o-mini",
        timeoutMs: 2200,
      },
      now: () => nowMs,
      maxCacheEntries: 2,
      cacheTtlMs: 10 * 60 * 1000,
      fetchImpl: (async (input: RequestInfo | URL, init?: RequestInit) => {
        fetchCount += 1;
        lastUrl = String(input);
        const headers = init?.headers as Record<string, string>;
        lastAuth = headers?.Authorization ?? "";
        return new Response(makeOpenAiCompletion('["真不错","怎么样"]'), { status: 200 });
      }) as typeof fetch,
    });

    const r1 = await suggester.fetchSuggestions("今天天气");
    expect(r1).toEqual(["真不错", "怎么样"]);
    expect(fetchCount).toBe(1);
    expect(lastUrl).toBe("https://api.openai.com/v1/chat/completions");
    expect(lastAuth).toBe("Bearer sk-test-key");

    // Second call hits LRU cache
    const r2 = await suggester.fetchSuggestions("今天天气");
    expect(r2).toEqual(["真不错", "怎么样"]);
    expect(fetchCount).toBe(1);

    // Fill cache beyond capacity=2 to test LRU eviction
    await suggester.fetchSuggestions("明天会议");
    expect(fetchCount).toBe(2);
    // Touch "今天天气" so "明天会议" becomes LRU
    await suggester.fetchSuggestions("今天天气");
    expect(fetchCount).toBe(2);
    await suggester.fetchSuggestions("后天放假");
    expect(fetchCount).toBe(3);
    // "明天会议" was evicted
    await suggester.fetchSuggestions("明天会议");
    expect(fetchCount).toBe(4);

    // Advance past 10-minute TTL
    nowMs += 10 * 60 * 1000 + 1;
    await suggester.fetchSuggestions("明天会议");
    expect(fetchCount).toBe(5);
  });

  test("opens 2-strike circuit breaker for 2 minutes and recovers after cooldown", async () => {
    let nowMs = 5_000_000;
    let fetchCount = 0;
    let shouldFail = true;

    const suggester = new LlmNextWordSuggester({
      config: {
        enabled: true,
        baseUrl: "http://127.0.0.1:11434",
        apiKey: "",
        model: "qwen2.5:3b",
        timeoutMs: 2200,
      },
      now: () => nowMs,
      fetchImpl: (async () => {
        fetchCount += 1;
        if (shouldFail) {
          return new Response("internal error", { status: 500 });
        }
        return new Response(makeOpenAiCompletion('["继续","完成"]'), { status: 200 });
      }) as typeof fetch,
    });

    // Strike 1
    expect(await suggester.fetchSuggestions("上文一")).toEqual([]);
    expect(fetchCount).toBe(1);
    expect(suggester.isCircuitOpen()).toBe(false);

    // Strike 2 -> opens breaker for 2 minutes
    expect(await suggester.fetchSuggestions("上文二")).toEqual([]);
    expect(fetchCount).toBe(2);
    expect(suggester.isCircuitOpen()).toBe(true);

    // While open, no network call happens
    expect(await suggester.fetchSuggestions("上文三")).toEqual([]);
    expect(fetchCount).toBe(2);

    // Advance 1 minute -> still open
    nowMs += 60_000;
    expect(await suggester.fetchSuggestions("上文四")).toEqual([]);
    expect(fetchCount).toBe(2);

    // Advance past 2 minutes -> probe succeeds and closes circuit
    nowMs += 60_001;
    shouldFail = false;
    expect(await suggester.fetchSuggestions("上文五")).toEqual(["继续", "完成"]);
    expect(fetchCount).toBe(3);
    expect(suggester.isCircuitOpen()).toBe(false);
  });

  test("caller AbortSignal aborts in-flight fetch without tripping circuit breaker", async () => {
    let abortObserved = false;
    const suggester = new LlmNextWordSuggester({
      config: {
        enabled: true,
        baseUrl: "http://127.0.0.1:11434/v1",
        model: "qwen",
        timeoutMs: 2200,
      },
      fetchImpl: ((_input: RequestInfo | URL, init?: RequestInit) => {
        return new Promise<Response>((_resolve, reject) => {
          init?.signal?.addEventListener("abort", () => {
            abortObserved = true;
            reject(new DOMException("Aborted", "AbortError"));
          });
        });
      }) as typeof fetch,
    });

    for (let i = 0; i < 3; i++) {
      const ac = new AbortController();
      const promise = suggester.fetchSuggestions(`测试${i}`, ac.signal);
      ac.abort();
      const res = await promise;
      expect(res).toEqual([]);
    }
    expect(abortObserved).toBe(true);
    expect(suggester.isCircuitOpen()).toBe(false);
  });
});

describe("config.ts llmSuggest defaults and NEXIME_LLM_API_KEY env override", () => {
  const prevCfgPath = process.env.NEXIME_CONFIG_PATH;
  const prevApiKey = process.env.NEXIME_LLM_API_KEY;
  const tmpDir = `/tmp/nexime-llm-cfg-test-${process.pid}`;

  afterEach(() => {
    if (prevCfgPath === undefined) delete process.env.NEXIME_CONFIG_PATH;
    else process.env.NEXIME_CONFIG_PATH = prevCfgPath;
    if (prevApiKey === undefined) delete process.env.NEXIME_LLM_API_KEY;
    else process.env.NEXIME_LLM_API_KEY = prevApiKey;
    rmSync(tmpDir, { recursive: true, force: true });
  });

  test("loads default llmSuggest and applies NEXIME_LLM_API_KEY when config apiKey is empty", () => {
    mkdirSync(tmpDir, { recursive: true });
    const cfgPath = path.join(tmpDir, "config.json");
    process.env.NEXIME_CONFIG_PATH = cfgPath;
    process.env.NEXIME_LLM_API_KEY = "sk-env-secret";

    const cfg = loadUserConfig();
    expect(cfg.llmSuggest.enabled).toBe(false);
    expect(cfg.llmSuggest.baseUrl).toBe("https://api.openai.com/v1");
    expect(cfg.llmSuggest.model).toBe("gpt-4o-mini");
    expect(cfg.llmSuggest.timeoutMs).toBe(2200);
    expect(cfg.llmSuggest.apiKey).toBe("sk-env-secret");

    // Env secret must NOT be persisted into config.json on disk
    const rawOnDisk = JSON.parse(readFileSync(cfgPath, "utf8")) as {
      llmSuggest: { apiKey: string };
    };
    expect(rawOnDisk.llmSuggest.apiKey).toBe("");

    // Explicit file apiKey takes precedence over env var
    writeFileSync(
      cfgPath,
      JSON.stringify({
        schemaId: "quanpin",
        typoTolerant: true,
        uiScale: 1.0,
        llmSuggest: {
          enabled: true,
          baseUrl: "http://127.0.0.1:11434",
          apiKey: "sk-file-key",
          model: "qwen2.5",
          timeoutMs: 1800,
        },
      })
    );
    const loaded = loadUserConfig();
    expect(loaded.llmSuggest.enabled).toBe(true);
    expect(loaded.llmSuggest.apiKey).toBe("sk-file-key");
    expect(loaded.llmSuggest.timeoutMs).toBe(1800);
  });
});

describe("NeximePipeline post-commit LLM auto-suggestions UX & cancellation", () => {
  const tmpDir = `/tmp/nexime-llm-pipeline-test-${process.pid}`;

  afterEach(() => {
    rmSync(tmpDir, { recursive: true, force: true });
  });

  function createTestPipeline(fetchImpl: typeof fetch, debounceMs = 20) {
    mkdirSync(tmpDir, { recursive: true });
    const userDict = new UserDictTranslator(path.join(tmpDir, `ud_${Date.now()}_${Math.random()}.sqlite`));
    const lexicon = fixtureLexicon(tmpDir);
    const pluginHost = new PluginHost({ userDir: path.join(tmpDir, "no-plugins") });
    const suggester = new LlmNextWordSuggester({
      config: {
        enabled: true,
        baseUrl: "http://127.0.0.1:11434/v1",
        apiKey: "",
        model: "test-model",
        timeoutMs: 2200,
      },
      fetchImpl,
    });
    const pipeline = new NeximePipeline({
      pluginHost,
      userDict,
      lexicon,
      llmNextSuggester: suggester,
      postCommitDebounceMs: debounceMs,
      defaultSchemaId: "quanpin",
      persistConfig: false,
    });
    return { pipeline, userDict, lexicon, suggester };
  }

  function typeText(pipeline: NeximePipeline, ic: string, text: string) {
    let last;
    for (const ch of text) {
      last = pipeline.handleKeyEvent({
        ic,
        program: "editor",
        seq: 0,
        sym: ch.charCodeAt(0),
        key: ch,
        states: 0,
        isRelease: false,
        ctx: "",
        cursor: { x: 100, y: 100, w: 2, h: 24, scale: 1, display: "wayland:" },
      });
    }
    return last!;
  }

  test("publishes AI 续写 suggestions after commit, allows 1-6 selection, and never blocks normal letter typing", async () => {
    let calls = 0;
    const { pipeline, userDict, lexicon } = createTestPipeline(
      (async (_url, init) => {
        calls += 1;
        const body = JSON.parse(String(init?.body ?? "{}")) as {
          messages: Array<{ content: string }>;
        };
        const userMsg = body.messages[1]?.content ?? "";
        if (userMsg.includes("北京欢迎你")) {
          return new Response(makeOpenAiCompletion('["朋友","来到"]'), { status: 200 });
        }
        return new Response(makeOpenAiCompletion('["欢迎你","天气","大学"]'), { status: 200 });
      }) as typeof fetch,
      15
    );

    const updates: StateUpdatePayload[] = [];
    let resolveFirst!: () => void;
    const firstUpdate = new Promise<void>((r) => {
      resolveFirst = r;
    });
    pipeline.onAsyncStateUpdate = (su) => {
      updates.push(su);
      if (su.asyncCandidates.some((c) => c.comment === "AI 续写")) {
        resolveFirst();
      }
    };

    try {
      // 1. Type "beijing" and commit with Space -> commits "北京"
      typeText(pipeline, "ic1", "beijing");
      const committed = pipeline.handleKeyEvent({
        ic: "ic1",
        program: "editor",
        seq: 10,
        sym: 32,
        key: "space",
        states: 0,
        isRelease: false,
        ctx: "",
        cursor: { x: 100, y: 100, w: 2, h: 24, scale: 1, display: "wayland:" },
      });
      expect(committed.handled).toBe(true);
      expect(committed.commit).toBe("北京");

      // 2. Wait for debounced post-commit suggestions
      await firstUpdate;
      const session = pipeline.sessions.getOrCreate("ic1");
      expect(session.rawInput).toBe("");
      expect(session.isShowingPostCommit()).toBe(true);
      expect(session.allCandidates).toEqual([]);
      expect(session.asyncCandidates.map((c) => c.text)).toEqual(["欢迎你", "天气", "大学"]);
      expect(session.asyncCandidates[0].source).toBe("llm_next");
      expect(session.asyncCandidates[0].comment).toBe("AI 续写");

      // 3. Press '1' to commit "欢迎你"
      const pick1 = pipeline.handleKeyEvent({
        ic: "ic1",
        program: "editor",
        seq: 11,
        sym: "1".charCodeAt(0),
        key: "1",
        states: 0,
        isRelease: false,
        ctx: "",
        cursor: { x: 100, y: 100, w: 2, h: 24, scale: 1, display: "wayland:" },
      });
      expect(pick1.handled).toBe(true);
      expect(pick1.commit).toBe("欢迎你");
      expect(session.rawInput).toBe("");

      // Wait for chained post-commit suggestions to appear
      await new Promise((r) => setTimeout(r, 45));
      expect(session.isShowingPostCommit()).toBe(true);
      expect(session.asyncCandidates[0].text).toBe("朋友");

      // 4. Typing a normal letter 'n' while post-commit suggestions are displayed MUST NOT be blocked
      //    or confused with composing — it dismisses post-commit and starts composing 'n' immediately!
      const letterReply = pipeline.handleKeyEvent({
        ic: "ic1",
        program: "editor",
        seq: 12,
        sym: "n".charCodeAt(0),
        key: "n",
        states: 0,
        isRelease: false,
        ctx: "",
        cursor: { x: 100, y: 100, w: 2, h: 24, scale: 1, display: "wayland:" },
      });
      expect(letterReply.handled).toBe(true);
      expect(letterReply.commit).toBe("");
      expect(session.postCommitMode).toBe(false);
      expect(session.rawInput).toBe("n");
      expect(session.allCandidates.every((c) => c.source !== "llm_next")).toBe(true);
      expect(session.asyncCandidates).toEqual([]);
      expect(calls).toBe(2);
    } finally {
      pipeline.handleReset("ic1", "cleanup");
      userDict.close();
      lexicon.close();
    }
  });

  test("aborts immediately on new keystroke, reset, or private mode", async () => {
    let fetchAborted = false;
    let fetchCount = 0;

    const { pipeline, userDict, lexicon } = createTestPipeline(
      ((_url, init) => {
        fetchCount += 1;
        return new Promise<Response>((_resolve, reject) => {
          init?.signal?.addEventListener("abort", () => {
            fetchAborted = true;
            reject(new DOMException("Aborted", "AbortError"));
          });
        });
      }) as typeof fetch,
      10
    );

    try {
      // Commit "北京" -> triggers debounced fetch after 10ms
      typeText(pipeline, "ic_abort", "beijing");
      pipeline.handleKeyEvent({
        ic: "ic_abort",
        program: "editor",
        seq: 1,
        sym: 32,
        key: "space",
        states: 0,
        isRelease: false,
        ctx: "",
        cursor: { x: 100, y: 100, w: 2, h: 24, scale: 1, display: "wayland:" },
      });

      // Wait for fetch to start in-flight
      await new Promise((r) => setTimeout(r, 25));
      expect(fetchCount).toBe(1);

      // Reset immediately aborts in-flight fetch
      pipeline.handleReset("ic_abort", "focus_out");
      expect(fetchAborted).toBe(true);
      expect(pipeline.sessions.getOrCreate("ic_abort").isShowingPostCommit()).toBe(false);

      // Private / password mode must never trigger fetch
      const privSession = pipeline.sessions.getOrCreate("ic_priv");
      privSession.privateMode = true;
      typeText(pipeline, "ic_priv", "beijing");
      pipeline.handleKeyEvent({
        ic: "ic_priv",
        program: "editor",
        seq: 2,
        sym: 32,
        key: "space",
        states: 0,
        isRelease: false,
        ctx: "",
        cursor: { x: 100, y: 100, w: 2, h: 24, scale: 1, display: "wayland:" },
      });
      await new Promise((r) => setTimeout(r, 30));
      expect(fetchCount).toBe(1);
    } finally {
      pipeline.handleReset("ic_abort", "cleanup");
      pipeline.handleReset("ic_priv", "cleanup");
      userDict.close();
      lexicon.close();
    }
  });
});
