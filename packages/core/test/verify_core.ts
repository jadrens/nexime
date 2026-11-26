import { existsSync, mkdirSync, rmSync, writeFileSync } from "node:fs";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import type { RenderState } from "@nexime/sdk";
import { NeximePipeline } from "../src/pipeline";
import { BUILTIN_PLUGINS, PluginHost } from "../src/plugin_host";
import correctorPlugin from "../src/plugins/corrector";
import { expandInputBySchema } from "../src/schemas";
import { NeximeServer } from "../src/server";
import { QwenDaemonTranslator } from "../src/translators/qwen_daemon";
import { SqliteLexiconTranslator } from "../src/translators/sqlite_lexicon";
import { UserDictTranslator } from "../src/translators/user_dict";

function assert(cond: unknown, msg: string): asserts cond {
  if (!cond) {
    throw new Error(`ASSERTION FAILED: ${msg}`);
  }
}

class JsonLineSocketClient {
  private sock: net.Socket;
  private queue: Array<Record<string, unknown>> = [];
  private waiters: Array<(msg: Record<string, unknown>) => void> = [];
  private buf = "";

  private constructor(sock: net.Socket) {
    this.sock = sock;
    sock.on("data", (chunk) => {
      this.buf += chunk.toString("utf8");
      let nl = this.buf.indexOf("\n");
      while (nl !== -1) {
        const line = this.buf.slice(0, nl).trim();
        this.buf = this.buf.slice(nl + 1);
        if (line) {
          const parsed = JSON.parse(line) as Record<string, unknown>;
          const waiter = this.waiters.shift();
          if (waiter) {
            waiter(parsed);
          } else {
            this.queue.push(parsed);
          }
        }
        nl = this.buf.indexOf("\n");
      }
    });
  }

  static connect(socketPath: string): Promise<JsonLineSocketClient> {
    return new Promise((resolve, reject) => {
      const sock = net.createConnection(socketPath);
      sock.once("connect", () => resolve(new JsonLineSocketClient(sock)));
      sock.once("error", reject);
    });
  }

  send(payload: Record<string, unknown>): void {
    this.sock.write(JSON.stringify(payload) + "\n");
  }

  nextMessage(timeoutMs = 3000): Promise<Record<string, unknown>> {
    if (this.queue.length > 0) {
      return Promise.resolve(this.queue.shift()!);
    }
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        const idx = this.waiters.indexOf(onMsg);
        if (idx !== -1) this.waiters.splice(idx, 1);
        reject(new Error(`Timed out waiting for socket message (${timeoutMs}ms)`));
      }, timeoutMs);
      const onMsg = (msg: Record<string, unknown>) => {
        clearTimeout(timer);
        resolve(msg);
      };
      this.waiters.push(onMsg);
    });
  }

  async request(
    payload: Record<string, unknown>,
    timeoutMs = 3000
  ): Promise<Record<string, unknown>> {
    this.send(payload);
    return this.nextMessage(timeoutMs);
  }

  close(): void {
    this.sock.destroy();
  }
}

async function probeQwenSocket(socketPath: string, timeoutMs = 250): Promise<boolean> {
  if (!existsSync(socketPath)) return false;
  return new Promise((resolve) => {
    let done = false;
    let buf = "";
    const sock = net.createConnection(socketPath);
    const finish = (ok: boolean) => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      sock.destroy();
      resolve(ok);
    };
    const timer = setTimeout(() => finish(false), timeoutMs);
    sock.on("connect", () => {
      sock.write(JSON.stringify({ op: "ping" }) + "\n");
    });
    sock.on("data", (d) => {
      buf += d.toString("utf8");
      if (buf.includes("\n")) {
        finish(buf.includes('"ok":true'));
      }
    });
    sock.on("error", () => finish(false));
  });
}

async function spawnTempQwenWorkerIfNeeded(liveSock: string): Promise<{
  socketPath: string;
  cleanup: () => Promise<void>;
  usedTempWorker: boolean;
}> {
  const liveReachable = await probeQwenSocket(liveSock, 250);
  if (liveReachable) {
    return {
      socketPath: liveSock,
      usedTempWorker: false,
      cleanup: async () => {},
    };
  }

  const repoDaemonBin = path.resolve(
    import.meta.dir,
    "../../../daemon/build/qwen-pinyin-daemon"
  );
  const siblingDaemonBin = path.resolve(
    import.meta.dir,
    "../../../../qwen-pinyin-fcitx5/daemon/build/qwen-pinyin-daemon"
  );
  const bin =
    process.env.QWEN_PINYIN_DAEMON_BIN ||
    (existsSync(repoDaemonBin) ? repoDaemonBin : siblingDaemonBin);
  const xdgDataHome =
    process.env.XDG_DATA_HOME || path.join(os.homedir(), ".local", "share");
  const dataDir =
    process.env.QWEN_PINYIN_DATA_DIR || path.join(xdgDataHome, "qwen-pinyin");
  const tempSock = `/tmp/nexime-qwen-verify-${process.pid}.sock`;
  console.log(
    `[verify] Note: ${liveSock} accept queue is currently occupied by legacy fcitx5 addon; spawning isolated Qwen3-0.6B worker on ${tempSock} for verification...`
  );

  const proc = Bun.spawn(
    [
      bin,
      "--socket",
      tempSock,
      "--model",
      `${dataDir}/qwen3-0.6b-pinyin-v3-q4_k_m.gguf`,
      "--lexicon",
      `${dataDir}/pinyin_lexicon.sqlite`,
      "--typo-graph",
      `${dataDir}/typo_graph.json`,
      "--threads",
      "4",
      "--ngl",
      "99",
      "--beams",
      "4",
    ],
    { stdout: "ignore", stderr: "ignore" }
  );

  const deadline = Date.now() + 8000;
  while (Date.now() < deadline) {
    if (await probeQwenSocket(tempSock, 200)) {
      break;
    }
    await Bun.sleep(100);
  }

  return {
    socketPath: tempSock,
    usedTempWorker: true,
    cleanup: async () => {
      try {
        proc.kill();
        await proc.exited;
      } catch {
        // ignore
      }
      rmSync(tempSock, { force: true });
    },
  };
}

export async function runCoreVerification(): Promise<void> {
  console.log("=== Nexime Core & Plugin Engine E2E Verification ===");

  // -------------------------------------------------------------------------
  // 0. Unit verify Rime Spelling Algebra (Microsoft / Quanpin / Xiaohe / Moqi / Ziranma)
  // -------------------------------------------------------------------------
  const msJu = expandInputBySchema("jy", "microsoft");
  assert(
    msJu.displayPreedit === "ju",
    `Microsoft jy expected ju, got ${msJu.displayPreedit}`
  );
  const msJue = expandInputBySchema("jv", "microsoft");
  assert(
    msJue.displayPreedit === "jue",
    `Microsoft jv expected jue, got ${msJue.displayPreedit}`
  );
  const msZhiyu = expandInputBySchema("viyuruhe", "microsoft");
  assert(
    msZhiyu.displayPreedit === "zhi'yu'ru'he" && msZhiyu.spans.length === 4,
    `Microsoft viyuruhe expected zhi'yu'ru'he with 4 spans, got ${msZhiyu.displayPreedit}`
  );
  const xhReal = expandInputBySchema("xlfgvind", "xiaohe");
  assert(
    xhReal.displayPreedit === "xiang'feng'zhi'nai",
    `Xiaohe xlfgvind expected xiang'feng'zhi'nai, got ${xhReal.displayPreedit}`
  );
  const moqiReal = expandInputBySchema("xlfgvind", "moqi");
  assert(
    moqiReal.displayPreedit === "xiang'feng'zhi'nai",
    `Moqi xlfgvind expected xiang'feng'zhi'nai, got ${moqiReal.displayPreedit}`
  );
  const xhAlias = expandInputBySchema("xhfzvn", "xiaohe");
  assert(
    xhAlias.displayPreedit === "xiang'feng'zhi'nai",
    `Xiaohe xhfzvn expected xiang'feng'zhi'nai, got ${xhAlias.displayPreedit}`
  );
  const xhOdd = expandInputBySchema("xhf", "xiaohe");
  assert(
    xhOdd.displayPreedit === "xiang'f",
    `Xiaohe trailing odd initial xhf expected xiang'f, got ${xhOdd.displayPreedit}`
  );
  const xhZero = expandInputBySchema("aiahaoeerou".slice(0, 8), "xiaohe"); // ai'ang'ao'ee
  assert(
    xhZero.displayPreedit === "ai'ang'ao'e",
    `Xiaohe zero-initial aiahaoee expected ai'ang'ao'e, got ${xhZero.displayPreedit}`
  );
  const zrmReal = expandInputBySchema("xdfgvinl", "ziranma");
  assert(
    zrmReal.displayPreedit === "xiang'feng'zhi'nai",
    `Ziranma xdfgvinl expected xiang'feng'zhi'nai, got ${zrmReal.displayPreedit}`
  );
  console.log(
    "[PASS] Spelling Algebra (Microsoft jy->ju/jv->jue / Quanpin / Xiaohe / Moqi / Ziranma + spans)"
  );

  // -------------------------------------------------------------------------
  // Setup isolated test runtime paths + Qwen worker connection
  // -------------------------------------------------------------------------
  const tmpDir = `/tmp/nexime-core-test-${process.pid}`;
  mkdirSync(tmpDir, { recursive: true });
  const testSock = path.join(tmpDir, "nexime-test.sock");
  const testUserPluginsDir = path.join(tmpDir, "user-plugins");
  mkdirSync(testUserPluginsDir, { recursive: true });

  // Copy user sample plugin + create a hot-reloadable plugin
  const hotPluginPath = path.join(testUserPluginsDir, "hot_demo.ts");
  writeFileSync(
    hotPluginPath,
    `import { definePlugin } from "@nexime/sdk";
export default definePlugin({
  id: "hot_demo",
  name: "Hot Demo v1",
  version: "1.0.0",
  translators: [{
    name: "hot_demo_t",
    mode: "sync",
    priority: 99,
    translate(ctx) {
      if (ctx.rawInput !== "/hot") return [];
      return [{ id: "hot1", text: "HOT_V1_RESULT", score: 250, source: "hot_demo" }];
    }
  }]
});\n`,
    "utf8"
  );

  const liveQwenSock = `${process.env.XDG_RUNTIME_DIR || "/run/user/1000"}/qwen-pinyin.sock`;
  const qwenTarget = await spawnTempQwenWorkerIfNeeded(liveQwenSock);

  const userDict = new UserDictTranslator(path.join(tmpDir, "test_user_dict.sqlite"));
  // Ensure default runtime user_dict.sqlite also exists cleanly on disk
  new UserDictTranslator().close();
  const lexicon = new SqliteLexiconTranslator();
  const qwenDaemon = new QwenDaemonTranslator({
    socketPath: qwenTarget.socketPath,
    debounceMs: 10,
    timeoutMs: 2500,
  });
  const pluginHost = new PluginHost({
    userDir: testUserPluginsDir,
  });
  const pipeline = new NeximePipeline({
    pluginHost,
    userDict,
    lexicon,
    qwenDaemon,
    defaultSchemaId: "quanpin",
    persistConfig: false,
  });
  const server = new NeximeServer({
    unixSocketPath: testSock,
    host: "127.0.0.1",
    port: 0, // Ephemeral port
    pipeline,
  });

  await server.start();
  const baseUrl = `http://127.0.0.1:${server.port}`;

  const connA = await JsonLineSocketClient.connect(testSock);
  const connB = await JsonLineSocketClient.connect(testSock);
  const wsOverlay = new WebSocket(`ws://127.0.0.1:${server.port}/ws?role=overlay`);
  const overlayRenders: RenderState[] = [];

  try {
    wsOverlay.onmessage = (ev) => {
      try {
        const parsed = JSON.parse(String(ev.data)) as { type?: string; state?: RenderState };
        if (parsed.type === "render" && parsed.state) {
          overlayRenders.push(parsed.state);
        }
      } catch {
        // ignore
      }
    };

    // Wait for WS open & Connection B subscribe
    await new Promise<void>((resolve, reject) => {
      wsOverlay.onopen = () => {
        wsOverlay.send(JSON.stringify({ type: "hello", role: "overlay" }));
        resolve();
      };
      wsOverlay.onerror = (e) => reject(e);
    });
    await Bun.sleep(20);

    const subAck = await connB.request({ type: "subscribe_events" });
    assert(subAck.type === "subscribed", `Expected subscribed ack, got ${JSON.stringify(subAck)}`);

    // -----------------------------------------------------------------------
    // 1. Verify < 5ms Phase 0 sync key_reply from pinyin_lexicon.sqlite
    //    AND Phase 1 async state_update from Qwen3-0.6B (芳文社 + xiangfengzhinai -> 香风智乃)
    // -----------------------------------------------------------------------
    const pyStr = "xiangfengzhinai";
    let seq = 1;
    let lastPhase0Ms = 0;
    let lastReply: Record<string, unknown> = {};

    const keystrokeLatencies: number[] = [];
    for (const ch of pyStr) {
      const t0 = performance.now();
      lastReply = await connA.request({
        type: "key_event",
        ic: "ic_verify_1",
        program: "kitty",
        seq: seq++,
        sym: ch.charCodeAt(0),
        key: ch,
        states: 0,
        isRelease: false,
        ctx: "芳文社",
        forceClassicUI: false,
        cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1.0, display: "wayland:" },
      });
      const dt = performance.now() - t0;
      keystrokeLatencies.push(dt);
      lastPhase0Ms = dt;
    }

    const avgPhase0Ms =
      keystrokeLatencies.reduce((a, b) => a + b, 0) / keystrokeLatencies.length;
    console.log(
      `[PASS] Phase 0 sync key_reply: avg=${avgPhase0Ms.toFixed(2)}ms, final=${lastPhase0Ms.toFixed(2)}ms (< 5ms budget), useOverlay=${lastReply.useOverlay}`
    );
    assert(avgPhase0Ms < 5.0, `Expected avg Phase 0 < 5ms, got ${avgPhase0Ms.toFixed(2)}ms`);
    assert(lastReply.handled === true, "Expected handled=true");
    assert(lastReply.useOverlay === true, "Expected useOverlay=true with active overlay WS client");
    const phase0Cands = lastReply.candidates as Array<{ text: string }>;
    assert(
      phase0Cands.some((c) => c.text === "香风智乃"),
      `Phase 0 lexicon candidates should contain 香风智乃, got ${JSON.stringify(phase0Cands)}`
    );

    // Wait for Phase 1 async state_update corresponding to final seq (seq - 1)
    const targetSeq = seq - 1;
    let phase1Update: Record<string, unknown> | null = null;
    const deadline = Date.now() + 4000;
    while (Date.now() < deadline) {
      const ev = await connB.nextMessage(3000);
      if (ev.type === "state_update" && ev.seq === targetSeq) {
        phase1Update = ev;
        break;
      }
    }
    assert(phase1Update !== null, "Expected Phase 1 state_update from Qwen daemon");
    const phase1Cands = phase1Update.candidates as Array<{ text: string; comment: string }>;
    assert(
      phase1Cands[0]?.text === "香风智乃",
      `Expected Phase 1 top candidate 香风智乃, got ${JSON.stringify(phase1Cands)}`
    );
    assert(
      String(phase1Update.auxUp).includes("AI"),
      `Expected Phase 1 auxUp to include AI latency badge, got ${phase1Update.auxUp}`
    );

    // Normal typing stays minimalist (no intrusive rich preview card), while `/wiki 香风智乃` renders ACG card
    const statusRes = (await (await fetch(`${baseUrl}/api/status`)).json()) as {
      state: RenderState;
    };
    assert(
      statusRes.state.candidates[0]?.text === "香风智乃" &&
        statusRes.state.candidates[0]?.rich === undefined &&
        statusRes.state.candidates[0]?.comment === "",
      "Expected normal typing candidate 香风智乃 to have clean minimalist comment & no rich card"
    );

    // Commit via Space and verify user_dict.sqlite records personal frequency
    const commitReply = await connA.request({
      type: "key_event",
      ic: "ic_verify_1",
      program: "kitty",
      seq: seq++,
      sym: 32,
      key: "space",
      states: 0,
      isRelease: false,
      ctx: "芳文社",
      cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
    });
    assert(
      commitReply.commit === "香风智乃",
      `Expected space commit 香风智乃, got ${commitReply.commit}`
    );

    // Verify `/wiki 香风智乃` returns the rich ACG encyclopedia card
    const wikiRes = (await (
      await fetch(`${baseUrl}/api/simulate`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          ic: "ic_wiki",
          input: "/wiki 香风智乃",
          waitAsync: true,
        }),
      })
    ).json()) as { state: RenderState };
    assert(
      wikiRes.state.candidates[0]?.rich?.kind === "html" &&
        wikiRes.state.candidates[0]?.rich?.html?.includes("请问您今天要来点兔子吗"),
      "Expected ACG encyclopedia rich HTML preview card on /wiki 香风智乃"
    );
    console.log(
      `[PASS] Phase 1 async Qwen3-0.6B + /wiki ACG Card: auxUp="${phase1Update.auxUp}", #1="${phase1Cands[0].text}"`
    );

    // -----------------------------------------------------------------------
    // 2. Verify Xiaohe/Moqi Shuangpin end-to-end (`xhfzvn` & `xlfgvind` -> `香风智乃`)
    // -----------------------------------------------------------------------
    for (const [spInput, expectedInline] of [
      ["xhfzvn", "xh fz vn"],
      ["xlfgvind", "xl fg vi nd"],
    ] as const) {
      const simRes = (await (
        await fetch(`${baseUrl}/api/simulate`, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            ic: "ic_shuangpin",
            schemaId: "xiaohe",
            input: spInput,
            ctx: "芳文社",
            waitAsync: true,
          }),
        })
      ).json()) as { ok: boolean; state: RenderState };

      assert(simRes.ok, "Simulate shuangpin should succeed");
      assert(
        simRes.state.preedit === expectedInline &&
          simRes.state.auxUp.includes("xiangfengzhinai"),
        `Expected preedit "${expectedInline}" & auxUp containing xiangfengzhinai for ${spInput}, got preedit="${simRes.state.preedit}" auxUp="${simRes.state.auxUp}"`
      );
      assert(
        simRes.state.candidates[0]?.text === "香风智乃",
        `Expected top candidate 香风智乃 for ${spInput}, got ${JSON.stringify(simRes.state.candidates)}`
      );
      assert(
        simRes.state.candidates[0]?.source === "user_dict" &&
          userDict.getWordFreq("xiangfengzhinai", "香风智乃") >= 1,
        "Expected UserDict boost on learned word 香风智乃"
      );
    }
    console.log(
      "[PASS] Xiaohe/Moqi Shuangpin E2E (xhfzvn & xlfgvind -> xiangfengzhinai -> 香风智乃 + UserDict boost)"
    );

    // -----------------------------------------------------------------------
    // 2b. Verify Microsoft Shuangpin Rime Parity:
    //     - `jy -> ju` & `jv -> jue`
    //     - `viyuruhe` -> `至于如何`
    //     - Progressive Partial Selection (`至于` + `如何` -> learns `至于如何`)
    //     - `SurroundingText` `event.ctx` + idle `Space` / `BackSpace` + numeric `3.14` / `12:30`
    //     - `Shift+Tab`, `Ctrl+W`, `7` ExpressEditor, `[` / `` ` `` aux filter, `"playground"` isolation
    // -----------------------------------------------------------------------
    pipeline.sessions.getOrCreate("ic_ms").setSchema("microsoft");
    const msJuRes = (await (
      await fetch(`${baseUrl}/api/simulate`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ ic: "ic_ms", schemaId: "microsoft", input: "jy" }),
      })
    ).json()) as { state: RenderState };
    assert(
      msJuRes.state.auxUp.includes("jy → ju") &&
        msJuRes.state.candidates.some((c) => c.text === "就" || c.text === "局" || c.text === "居") &&
        Boolean(msJuRes.state.candidates[0]?.comment),
      `Expected Microsoft jy -> ju with 1-char aux hint, got auxUp="${msJuRes.state.auxUp}" cands=${JSON.stringify(msJuRes.state.candidates.slice(0, 3))}`
    );

    const msJueRes = (await (
      await fetch(`${baseUrl}/api/simulate`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ ic: "ic_ms", schemaId: "microsoft", input: "jv" }),
      })
    ).json()) as { state: RenderState };
    assert(
      msJueRes.state.auxUp.includes("jv → jue") &&
        msJueRes.state.candidates.some((c) => c.text === "觉" || c.text === "决" || c.text === "绝"),
      `Expected Microsoft jv -> jue, got auxUp="${msJueRes.state.auxUp}" cands=${JSON.stringify(msJueRes.state.candidates.slice(0, 3))}`
    );

    // Microsoft `viyuruhe` -> `至于如何` (both Phase 0 sync DAG and Phase 1 async Qwen)
    const msSentenceSyncRes = (await (
      await fetch(`${baseUrl}/api/simulate`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          ic: "ic_ms",
          schemaId: "microsoft",
          input: "viyuruhe",
          ctx: "这个问题",
          waitAsync: false,
        }),
      })
    ).json()) as { state: RenderState };
    assert(
      msSentenceSyncRes.state.preedit === "vi yu ru he" &&
        msSentenceSyncRes.state.candidates[0]?.text === "至于如何",
      `Expected Microsoft Phase 0 sync viyuruhe #1 至于如何, got preedit="${msSentenceSyncRes.state.preedit}" cands=${JSON.stringify(msSentenceSyncRes.state.candidates.slice(0, 4))}`
    );

    const msSentenceRes = (await (
      await fetch(`${baseUrl}/api/simulate`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          ic: "ic_ms",
          schemaId: "microsoft",
          input: "viyuruhe",
          ctx: "这个问题",
          waitAsync: true,
        }),
      })
    ).json()) as { state: RenderState };
    assert(
      msSentenceRes.state.preedit === "vi yu ru he" &&
        msSentenceRes.state.candidates[0]?.text === "至于如何",
      `Expected Microsoft Phase 1 async viyuruhe #1 至于如何, got preedit="${msSentenceRes.state.preedit}" cands=${JSON.stringify(msSentenceRes.state.candidates.slice(0, 4))}`
    );

    // Progressive Partial Selection: `viyuruhe` -> select partial `至于` (`consumedSyllables=2`), then `如何`
    for (const ch of "viyuruhe") {
      await connA.request({
        type: "key_event",
        ic: "ic_partial",
        program: "kitty",
        seq: seq++,
        sym: ch.charCodeAt(0),
        key: ch,
        states: 0,
        isRelease: false,
        ctx: "",
        cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
      });
    }
    const partialSession = pipeline.sessions.getOrCreate("ic_partial");
    const zhiyuIdx = partialSession.allCandidates.findIndex(
      (c) => c.text === "至于" && c.consumedSyllables === 2
    );
    assert(
      zhiyuIdx >= 0,
      `Expected partial candidate 至于 (consumedSyllables=2) in allCandidates, got ${JSON.stringify(
        partialSession.allCandidates.map((c) => ({ text: c.text, cs: c.consumedSyllables }))
      )}`
    );

    const step1Reply = await connA.request({
      type: "select_candidate",
      ic: "ic_partial",
      globalIndex: zhiyuIdx,
    });
    assert(
      step1Reply.commit === "至于" && step1Reply.preedit === "ru he",
      `Expected partial selection of 至于 to commit "至于" and keep preedit "ru he", got ${JSON.stringify(step1Reply)}`
    );
    assert(
      userDict.getWordFreq("zhiyuruhe", "至于") === 0,
      "Partial selection must NOT poison user_dict with (zhiyuruhe -> 至于)"
    );
    const step1Cands = step1Reply.candidates as Array<{ text: string }>;
    assert(
      step1Cands[0]?.text === "如何",
      `Expected remaining "ruhe" #1 candidate 如何, got ${JSON.stringify(step1Cands)}`
    );

    const step2Reply = await connA.request({
      type: "key_event",
      ic: "ic_partial",
      program: "kitty",
      seq: seq++,
      sym: 32,
      key: "space",
      states: 0,
      isRelease: false,
      ctx: "",
      cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
    });
    assert(
      step2Reply.commit === "如何" && step2Reply.preedit === "",
      `Expected final part selection to commit "如何" and clear preedit, got ${JSON.stringify(step2Reply)}`
    );
    assert(
      userDict.getWordFreq("zhiyuruhe", "至于如何") >= 1,
      "Expected assembled phrase 至于如何 to be learned into user_dict once final part commits"
    );

    // Composing chords & keys: Tab, Shift+Tab (ISO_Left_Tab), Ctrl+W, `7` ExpressEditor, Ctrl+K deleteWord
    for (const ch of "viyuruhe") {
      await connA.request({
        type: "key_event",
        ic: "ic_chords",
        program: "kitty",
        seq: seq++,
        sym: ch.charCodeAt(0),
        key: ch,
        states: 0,
        isRelease: false,
        ctx: "",
        cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
      });
    }
    const tabFwd = await connA.request({
      type: "key_event",
      ic: "ic_chords",
      program: "kitty",
      seq: seq++,
      sym: 65289,
      key: "Tab",
      states: 0,
      isRelease: false,
      ctx: "",
      cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
    });
    assert(tabFwd.cursorInPage === 1, `Expected Tab -> cursorInPage=1, got ${tabFwd.cursorInPage}`);

    const shiftTabBack = await connA.request({
      type: "key_event",
      ic: "ic_chords",
      program: "kitty",
      seq: seq++,
      sym: 65056,
      key: "ISO_Left_Tab",
      states: 1,
      isRelease: false,
      ctx: "",
      cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
    });
    assert(
      shiftTabBack.cursorInPage === 0,
      `Expected Shift+Tab -> cursorInPage=0, got ${shiftTabBack.cursorInPage}`
    );

    const ctrlWReply = await connA.request({
      type: "key_event",
      ic: "ic_chords",
      program: "kitty",
      seq: seq++,
      sym: 119,
      key: "Control+w",
      states: 4,
      isRelease: false,
      ctx: "",
      cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
    });
    assert(
      ctrlWReply.handled === true && ctrlWReply.preedit === "vi yu ru",
      `Expected Ctrl+W to delete 1 Shuangpin syllable ("vi yu ru") without leaking, got ${JSON.stringify(ctrlWReply)}`
    );

    // Type "he" back -> "viyuruhe", then press '7' (> pageSize=6) -> ExpressEditor commit of #1 + "7"
    for (const ch of "he") {
      await connA.request({
        type: "key_event",
        ic: "ic_chords",
        program: "kitty",
        seq: seq++,
        sym: ch.charCodeAt(0),
        key: ch,
        states: 0,
        isRelease: false,
        ctx: "",
        cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
      });
    }
    const express7 = await connA.request({
      type: "key_event",
      ic: "ic_chords",
      program: "kitty",
      seq: seq++,
      sym: "7".charCodeAt(0),
      key: "7",
      states: 0,
      isRelease: false,
      ctx: "",
      cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
    });
    assert(
      express7.handled === true &&
        express7.commit === "至于如何7" &&
        express7.preedit === "",
      `Expected '7' ExpressEditor commit "至于如何7", got ${JSON.stringify(express7)}`
    );

    // SurroundingText `event.ctx` + idle `Space`/`BackSpace` + numeric `.` and `:` protection
    const ctxSession = pipeline.sessions.getOrCreate("ic_ctx_num");
    const idleSpace = await connA.request({
      type: "key_event",
      ic: "ic_ctx_num",
      program: "kitty",
      seq: seq++,
      sym: 32,
      key: "space",
      states: 0,
      isRelease: false,
      ctx: "单价",
      cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
    });
    assert(
      idleSpace.handled === false && ctxSession.effectiveContext() === "单价 ",
      `Expected SurroundingText + idle Space -> "单价 ", got "${ctxSession.effectiveContext()}"`
    );

    const idleBs = await connA.request({
      type: "key_event",
      ic: "ic_ctx_num",
      program: "kitty",
      seq: seq++,
      sym: 65288,
      key: "BackSpace",
      states: 0,
      isRelease: false,
      ctx: undefined,
      cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
    });
    assert(
      idleBs.handled === false && ctxSession.effectiveContext() === "单价",
      `Expected idle BackSpace -> "单价", got "${ctxSession.effectiveContext()}"`
    );

    // Numeric `3.14` and `12:30` passthrough when context ends with `[0-9]`
    await connA.request({
      type: "key_event",
      ic: "ic_ctx_num",
      program: "kitty",
      seq: seq++,
      sym: "3".charCodeAt(0),
      key: "3",
      states: 0,
      isRelease: false,
      ctx: "",
      cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
    });
    const dotAfterDigit = await connA.request({
      type: "key_event",
      ic: "ic_ctx_num",
      program: "kitty",
      seq: seq++,
      sym: ".".charCodeAt(0),
      key: "period",
      states: 0,
      isRelease: false,
      ctx: "",
      cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
    });
    assert(
      dotAfterDigit.handled === false && dotAfterDigit.commit === "",
      `Expected '.' after '3' to pass through as ASCII '.' (not 。), got ${JSON.stringify(dotAfterDigit)}`
    );

    await connA.request({
      type: "key_event",
      ic: "ic_ctx_num",
      program: "kitty",
      seq: seq++,
      sym: "2".charCodeAt(0),
      key: "2",
      states: 0,
      isRelease: false,
      ctx: "12",
      cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
    });
    const colonAfterDigit = await connA.request({
      type: "key_event",
      ic: "ic_ctx_num",
      program: "kitty",
      seq: seq++,
      sym: ":".charCodeAt(0),
      key: "colon",
      states: 1,
      isRelease: false,
      ctx: "",
      cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
    });
    assert(
      colonAfterDigit.handled === false && colonAfterDigit.commit === "",
      `Expected ':' after '12' to pass through as ASCII ':' (not ：), got ${JSON.stringify(colonAfterDigit)}`
    );

    // Verify `[` and `` ` `` aux delimiter at >4 length + Ctrl+K deleteWord + Shift+Return + reset("switch_im") + Shift 300ms timeout
    for (const ch of "viyuruhe`k") {
      await connA.request({
        type: "key_event",
        ic: "ic_aux_long",
        program: "kitty",
        seq: seq++,
        sym: ch.charCodeAt(0),
        key: ch === "`" ? "grave" : ch,
        states: 0,
        isRelease: false,
        ctx: "",
        cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
      });
    }
    const auxLongSession = pipeline.sessions.getOrCreate("ic_aux_long");
    assert(
      auxLongSession.rawInput === "viyuruhe`k" &&
        auxLongSession.segments[0]?.auxFilter === "k",
      `Expected >4-char compose to accept grave aux delimiter, got rawInput="${auxLongSession.rawInput}"`
    );

    const shiftReturnReply = await connA.request({
      type: "key_event",
      ic: "ic_aux_long",
      program: "kitty",
      seq: seq++,
      sym: 65293,
      key: "Return",
      states: 1, // MOD_SHIFT
      isRelease: false,
      ctx: "",
      cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
    });
    assert(
      shiftReturnReply.handled === true && shiftReturnReply.commit === "vi yu ru he`k",
      `Expected Shift+Return to commit space-separated preedit, got ${JSON.stringify(shiftReturnReply)}`
    );

    // Ctrl+K deletes highlighted user_dict word ("至于如何" learned earlier)
    assert(userDict.getWordFreq("zhiyuruhe", "至于如何") >= 1, "Pre-check 至于如何 in user_dict");
    for (const ch of "viyuruhe") {
      await connA.request({
        type: "key_event",
        ic: "ic_del_ud",
        program: "kitty",
        seq: seq++,
        sym: ch.charCodeAt(0),
        key: ch,
        states: 0,
        isRelease: false,
        ctx: "",
        cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
      });
    }
    const ctrlKReply = await connA.request({
      type: "key_event",
      ic: "ic_del_ud",
      program: "kitty",
      seq: seq++,
      sym: "k".charCodeAt(0),
      key: "Control+k",
      states: 4, // MOD_CTRL
      isRelease: false,
      ctx: "",
      cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
    });
    assert(
      ctrlKReply.handled === true && userDict.getWordFreq("zhiyuruhe", "至于如何") === 0,
      "Expected Ctrl+K to purge highlighted word from user_dict and re-run pipeline"
    );

    // Reset with reason="switch_im" commits rawInput; other reasons clear silently
    const switchImAck = await connA.request({
      type: "reset",
      ic: "ic_del_ud",
      reason: "switch_im",
    });
    assert(
      switchImAck.commit === "viyuruhe",
      `Expected reset(switch_im) to commit rawInput "viyuruhe", got ${JSON.stringify(switchImAck)}`
    );

    // Bare Shift > 300ms hold does NOT toggle English mode; quick tap <= 300ms DOES toggle
    const shiftSess = pipeline.sessions.getOrCreate("ic_shift_timeout");
    await connA.request({
      type: "key_event",
      ic: "ic_shift_timeout",
      program: "kitty",
      seq: seq++,
      sym: 65505,
      key: "Shift_L",
      states: 0,
      isRelease: false,
      ctx: "",
      cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
    });
    shiftSess.shiftPressAt = Date.now() - 450; // Simulate > 300ms long hold
    await connA.request({
      type: "key_event",
      ic: "ic_shift_timeout",
      program: "kitty",
      seq: seq++,
      sym: 65505,
      key: "Shift_L",
      states: 1,
      isRelease: true,
      ctx: "",
      cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
    });
    assert(shiftSess.englishMode === false, "Expected Shift hold > 300ms NOT to toggle englishMode");
    console.log(
      "[PASS] Microsoft Shuangpin (jy->ju, jv->jue, viyuruhe->至于如何) + Progressive Partial Selection + Chords + SurroundingText/Numeric Guard"
    );

    // -----------------------------------------------------------------------
    // 3. Verify Rich Showcase Plugins: /calc 1024*768, /bqb, /color #4f46e5, /sys
    // -----------------------------------------------------------------------
    // 3a. /calc 1024*768
    const calcRes = (await (
      await fetch(`${baseUrl}/api/simulate`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ ic: "ic_cmd", input: "/calc 1024*768" }),
      })
    ).json()) as { state: RenderState };
    assert(calcRes.state.candidates[0]?.text === "786432", "Expected 1024*768 = 786432");
    assert(
      calcRes.state.candidates[0]?.rich?.kind === "html" &&
        calcRes.state.candidates[0]?.rich?.html?.includes("0xC0000") &&
        calcRes.state.candidates[0]?.rich?.html?.includes("data-nexime-commit"),
      "Expected interactive DEC/HEX/BIN HTML card on /calc 1024*768"
    );

    // 3b. /bqb + HTTP sticker serving
    const bqbRes = (await (
      await fetch(`${baseUrl}/api/simulate`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ ic: "ic_cmd", input: "/bqb" }),
      })
    ).json()) as { state: RenderState };
    assert(bqbRes.state.layout === "grid", `Expected grid layout for /bqb, got ${bqbRes.state.layout}`);
    assert(
      bqbRes.state.candidates.length >= 8,
      `Expected >= 8 stickers on /bqb, got ${bqbRes.state.candidates.length}`
    );
    const firstImgUrl = bqbRes.state.candidates[0]?.rich?.imageUrl || "";
    assert(firstImgUrl.includes("/stickers/"), `Expected /stickers/ imageUrl, got ${firstImgUrl}`);
    const stickerHttp = await fetch(firstImgUrl);
    assert(stickerHttp.status === 200, `Expected HTTP 200 for ${firstImgUrl}`);

    // Inline sticker preview on "666"
    const fireRes = (await (
      await fetch(`${baseUrl}/api/simulate`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ ic: "ic_cmd", schemaId: "quanpin", input: "666" }),
      })
    ).json()) as { state: RenderState };
    assert(
      fireRes.state.candidates[0]?.rich?.placement === "inline" &&
        fireRes.state.candidates[0]?.rich?.imageUrl?.includes("fire.svg"),
      "Expected inline fire.svg thumbnail on '666'"
    );

    // 3c. /color #4f46e5
    const colorRes = (await (
      await fetch(`${baseUrl}/api/simulate`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ ic: "ic_cmd", input: "/color #4f46e5" }),
      })
    ).json()) as { state: RenderState };
    assert(colorRes.state.candidates[0]?.text === "#4f46e5", "Expected #4f46e5");
    assert(colorRes.state.candidates[1]?.text === "rgb(79, 70, 229)", "Expected rgb(79, 70, 229)");
    assert(
      colorRes.state.candidates[0]?.rich?.kind === "html" &&
        colorRes.state.candidates[0]?.rich?.html?.includes("indigo-600"),
      "Expected color swatch HTML card with Tailwind match"
    );

    // 3d. /sys async Linux telemetry card
    const sysRes = (await (
      await fetch(`${baseUrl}/api/simulate`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ ic: "ic_cmd", input: "/sys", waitAsync: true }),
      })
    ).json()) as { state: RenderState };
    assert(
      sysRes.state.candidates[0]?.rich?.kind === "html" &&
        sysRes.state.candidates[0]?.rich?.html?.includes("内存占用 (RAM)"),
      "Expected async /sys CPU/RAM progress bar HTML card"
    );
    console.log("[PASS] Showcase Plugins (/calc 1024*768, /bqb + HTTP stickers + inline 666, /color #4f46e5, /sys)");

    // -----------------------------------------------------------------------
    // 4. Verify WebSocket direct_commit -> Unix Socket Connection B external commit
    //    AND `"playground"` IC isolation from `overlay` WS & Unix `commit`
    // -----------------------------------------------------------------------
    overlayRenders.length = 0;
    await fetch(`${baseUrl}/api/simulate`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ ic: "playground", input: "nihao" }),
    });
    wsOverlay.send(
      JSON.stringify({ type: "direct_commit", ic: "playground", text: "SHOULD_NOT_LEAK" })
    );
    await Bun.sleep(40);
    assert(
      !overlayRenders.some((st) => st.ic === "playground"),
      "Expected 'playground' IC renders to be isolated from role=overlay WS clients"
    );

    wsOverlay.send(
      JSON.stringify({ type: "direct_commit", ic: "ic_cmd", text: "786432" })
    );
    let sawExternalCommit = false;
    const commitDeadline = Date.now() + 2000;
    while (Date.now() < commitDeadline) {
      const ev = await connB.nextMessage(1500);
      assert(
        !(ev.type === "commit" && ev.ic === "playground"),
        "Expected 'playground' IC commit NOT to leak onto Unix event socket"
      );
      if (ev.type === "commit" && ev.text === "786432") {
        sawExternalCommit = true;
        break;
      }
    }
    assert(sawExternalCommit, "Expected external commit pushed on Connection B after WS direct_commit");
    console.log("[PASS] WebSocket direct_commit -> Unix Connection B external commit push + playground isolation");

    // -----------------------------------------------------------------------
    // 5. Verify fs.watch Live TypeScript Plugin Hot-Reload
    // -----------------------------------------------------------------------
    const beforeHot = (await (
      await fetch(`${baseUrl}/api/simulate`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ ic: "ic_hot", input: "/hot" }),
      })
    ).json()) as { state: RenderState };
    assert(
      beforeHot.state.candidates[0]?.text === "HOT_V1_RESULT",
      `Expected HOT_V1_RESULT before edit, got ${beforeHot.state.candidates[0]?.text}`
    );

    // Modify hot_demo.ts on disk and wait for 100ms debounced fs.watch reload
    await Bun.sleep(50);
    writeFileSync(
      hotPluginPath,
      `import { definePlugin } from "@nexime/sdk";
export default definePlugin({
  id: "hot_demo",
  name: "Hot Demo v2",
  version: "2.0.0",
  translators: [{
    name: "hot_demo_t",
    mode: "sync",
    priority: 99,
    translate(ctx) {
      if (ctx.rawInput !== "/hot") return [];
      return [{ id: "hot2", text: "HOT_V2_RELOADED_SUCCESS", score: 260, source: "hot_demo" }];
    }
  }]
});\n`,
      "utf8"
    );

    let reloadedOk = false;
    const reloadDeadline = Date.now() + 3000;
    while (Date.now() < reloadDeadline) {
      await Bun.sleep(120);
      const afterHot = (await (
        await fetch(`${baseUrl}/api/simulate`, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ ic: "ic_hot", input: "/hot" }),
        })
      ).json()) as { state: RenderState };
      if (afterHot.state.candidates[0]?.text === "HOT_V2_RELOADED_SUCCESS") {
        reloadedOk = true;
        break;
      }
    }
    assert(reloadedOk, "Expected fs.watch hot-reload to update /hot candidate to HOT_V2_RELOADED_SUCCESS");
    assert(
      pluginHost.totalHotReloads >= 1,
      `Expected totalHotReloads >= 1, got ${pluginHost.totalHotReloads}`
    );
    console.log(
      `[PASS] fs.watch Live Plugin Hot-Reload (HOT_V1_RESULT -> HOT_V2_RELOADED_SUCCESS, reloads=${pluginHost.totalHotReloads})`
    );

    // -----------------------------------------------------------------------
    // 6. Verify Rime-Parity Built-in Plugins:
    //    - BUILTIN_PLUGINS registry (`rime_tools`, `corrector`, `cloud_llm`)
    //    - `rime_tools`: `date`, `R1024` / `R1234.56` / `/rmb`, `U4e2d` / `/u`
    //    - `corrector`: typo & mispronunciation subtle comments (zero badges!)
    //    - `Alt+Return` modifier-chord processor + `cloud_llm` async escalation
    // -----------------------------------------------------------------------
    const builtinIds = new Set(BUILTIN_PLUGINS.map((p) => p.id));
    for (const expectedId of ["rime_tools", "corrector", "cloud_llm"]) {
      assert(
        builtinIds.has(expectedId) && Boolean(pluginHost.getPluginById(expectedId)),
        `Expected ${expectedId} in BUILTIN_PLUGINS and active PluginHost`
      );
    }

    // 6a. `rime_tools` -> `date`, `time`, `week`, `timestamp`
    const nowRef = new Date();
    const yyyy = String(nowRef.getFullYear());
    const mm = String(nowRef.getMonth() + 1).padStart(2, "0");
    const dd = String(nowRef.getDate()).padStart(2, "0");
    const expectedIsoDate = `${yyyy}-${mm}-${dd}`;
    const expectedZhDate = `${yyyy}年${nowRef.getMonth() + 1}月${nowRef.getDate()}日`;

    const dateRes = (await (
      await fetch(`${baseUrl}/api/simulate`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ ic: "ic_rime_tools", schemaId: "quanpin", input: "date" }),
      })
    ).json()) as { state: RenderState };
    assert(
      dateRes.state.candidates[0]?.text === expectedIsoDate &&
        dateRes.state.candidates.some((c) => c.text === expectedZhDate),
      `Expected 'date' #1="${expectedIsoDate}" and "${expectedZhDate}", got ${JSON.stringify(dateRes.state.candidates.slice(0, 4))}`
    );

    const tsRes = (await (
      await fetch(`${baseUrl}/api/simulate`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ ic: "ic_rime_tools", schemaId: "quanpin", input: "timestamp" }),
      })
    ).json()) as { state: RenderState };
    assert(
      /^\d{10}$/.test(tsRes.state.candidates[0]?.text || "") &&
        /^\d{13}$/.test(tsRes.state.candidates[1]?.text || ""),
      `Expected 'timestamp' Unix sec & ms candidates, got ${JSON.stringify(tsRes.state.candidates.slice(0, 2))}`
    );

    // 6b. `rime_tools` -> `R1024`, `R1234.56`, `/rmb 1234.56`, and interactive keystroke `R`+`1`+`0`+`2`+`4`+Space
    const r1024Res = (await (
      await fetch(`${baseUrl}/api/simulate`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ ic: "ic_rime_tools", input: "R1024" }),
      })
    ).json()) as { state: RenderState };
    assert(
      r1024Res.state.candidates[0]?.text === "壹仟零贰拾肆元整" &&
        r1024Res.state.candidates[1]?.text === "一千零二十四",
      `Expected R1024 -> 壹仟零贰拾肆元整 & 一千零二十四, got ${JSON.stringify(r1024Res.state.candidates)}`
    );

    const rmbDecRes = (await (
      await fetch(`${baseUrl}/api/simulate`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ ic: "ic_rime_tools", input: "R1234.56" }),
      })
    ).json()) as { state: RenderState };
    assert(
      rmbDecRes.state.candidates[0]?.text === "壹仟贰佰叁拾肆元伍角陆分" &&
        rmbDecRes.state.candidates[1]?.text === "一千二百三十四点五六",
      `Expected R1234.56 -> 壹仟贰佰叁拾肆元伍角陆分 & 一千二百三十四点五六, got ${JSON.stringify(rmbDecRes.state.candidates)}`
    );

    for (const ch of "R1024") {
      const isUpper = ch === "R";
      await connA.request({
        type: "key_event",
        ic: "ic_rmb_keys",
        program: "kitty",
        seq: seq++,
        sym: ch.charCodeAt(0),
        key: ch,
        states: isUpper ? 1 : 0,
        isRelease: false,
        ctx: "",
        cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
      });
    }
    const rmbCommitReply = await connA.request({
      type: "key_event",
      ic: "ic_rmb_keys",
      program: "kitty",
      seq: seq++,
      sym: 32,
      key: "space",
      states: 0,
      isRelease: false,
      ctx: "",
      cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
    });
    assert(
      rmbCommitReply.commit === "壹仟零贰拾肆元整",
      `Expected key-by-key R1024 + Space to commit 壹仟零贰拾肆元整, got ${JSON.stringify(rmbCommitReply)}`
    );

    // 6c. `rime_tools` -> `U4e2d` & `/u 4e2d` -> `中` (`comment: "U+4E2D"`)
    const uHexRes = (await (
      await fetch(`${baseUrl}/api/simulate`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ ic: "ic_rime_tools", input: "U4e2d" }),
      })
    ).json()) as { state: RenderState };
    assert(
      uHexRes.state.candidates[0]?.text === "中" &&
        uHexRes.state.candidates[0]?.comment === "U+4E2D",
      `Expected U4e2d -> 中 (U+4E2D), got ${JSON.stringify(uHexRes.state.candidates)}`
    );

    // 6d. `corrector` filter -> subtle normative `comment`, zero `.nx-badge` pills
    const corrFilter = correctorPlugin.filters?.[0];
    assert(Boolean(corrFilter), "Expected corrector filter");
    const dummyAbort = new AbortController();
    const filteredTypos = corrFilter!.filter(
      [
        { id: "t1", text: "曾今", comment: "", score: 180, source: "lexicon" },
        { id: "t2", text: "按步就班", comment: "", score: 175, source: "lexicon" },
        { id: "t3", text: "川流不息", comment: "", score: 170, source: "lexicon" },
        { id: "t4", text: "角色", comment: "", score: 165, source: "lexicon" },
      ],
      {
        ic: "ic_corr",
        program: "kitty",
        surroundingCtx: "",
        rawInput: "jiaose",
        segments: [
          {
            tag: "pinyin",
            raw: "jiaose",
            expandedPinyin: "jiao'se",
            displayPreedit: "jiao'se",
            syllables: ["jiao", "se"],
          },
        ],
        schemaId: "quanpin",
        typoTolerant: true,
        signal: dummyAbort.signal,
      }
    ) as RenderState["candidates"];
    assert(
      filteredTypos[0]?.comment === "→ 曾经" &&
        filteredTypos[0]?.badges === undefined &&
        filteredTypos[1]?.comment === "→ 按部就班" &&
        filteredTypos[2]?.comment === "" &&
        filteredTypos[3]?.comment === "jué sè",
      `Expected corrector subtle comments without badges, got ${JSON.stringify(filteredTypos)}`
    );

    // 6e. `Alt+Return` modifier-chord processor + `cloud_llm` non-blocking async fetch
    let mockLlmCalls = 0;
    let lastLlmPrompt = "";
    const mockLlmServer = Bun.serve({
      hostname: "127.0.0.1",
      port: 0,
      async fetch(req) {
        mockLlmCalls += 1;
        const body = (await req.json()) as {
          messages?: Array<{ role: string; content: string }>;
        };
        lastLlmPrompt = body.messages?.map((m) => m.content).join("\n") || "";
        return Response.json({
          choices: [
            {
              message: {
                content: "智乃特调咖啡\n香风智乃",
              },
            },
          ],
        });
      },
    });

    const prevCloudCfgEnv = process.env.NEXIME_CLOUD_LLM_CONFIG;
    const mockCfgPath = path.join(tmpDir, "rime_llm_mock_config");
    writeFileSync(
      mockCfgPath,
      [
        `endpoint = http://127.0.0.1:${mockLlmServer.port}/v1/chat/completions`,
        `api_key = test_ephemeral_local_token`,
        `model = mock-rime-llm`,
        `timeout = 3`,
        `hint = 点兔日常`,
      ].join("\n") + "\n",
      "utf8"
    );
    process.env.NEXIME_CLOUD_LLM_CONFIG = mockCfgPath;

    try {
      // Microsoft Shuangpin "vinl" -> expanded "zhi nai"
      for (const ch of "vinl") {
        await connA.request({
          type: "key_event",
          ic: "ic_cloud_llm",
          program: "kitty",
          seq: seq++,
          sym: ch.charCodeAt(0),
          key: ch,
          states: 0,
          isRelease: false,
          ctx: "在Rabbit House点一杯",
          cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
        });
      }
      await Bun.sleep(60);
      assert(
        mockLlmCalls === 0,
        `Expected 0 cloud_llm network calls during normal typing, got ${mockLlmCalls}`
      );

      // Now press Alt+Return (states = 8 = MOD_ALT, sym = 65293 = Return)
      const altRetSeq = seq++;
      const altRetT0 = performance.now();
      const altRetReply = await connA.request({
        type: "key_event",
        ic: "ic_cloud_llm",
        program: "kitty",
        seq: altRetSeq,
        sym: 65293,
        key: "Alt+Return",
        states: 8,
        isRelease: false,
        ctx: "在Rabbit House点一杯",
        cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
      });
      const altRetMs = performance.now() - altRetT0;
      assert(
        altRetReply.handled === true && altRetReply.commit === "" && altRetMs < 15,
        `Expected Alt+Return to be accepted non-blockingly (<15ms, commit=""), got ${altRetMs.toFixed(2)}ms ${JSON.stringify(altRetReply)}`
      );

      let cloudUpdate: Record<string, unknown> | null = null;
      const cloudDeadline = Date.now() + 3000;
      while (Date.now() < cloudDeadline) {
        const ev = await connB.nextMessage(2000);
        if (ev.type === "state_update" && ev.ic === "ic_cloud_llm" && ev.seq === altRetSeq) {
          cloudUpdate = ev;
          break;
        }
      }
      assert(cloudUpdate !== null, "Expected async state_update after Alt+Return cloud_llm escalation");
      const cloudCands = cloudUpdate.candidates as Array<{ text: string; comment: string }>;
      assert(
        mockLlmCalls === 1 &&
          cloudCands[0]?.text === "智乃特调咖啡" &&
          lastLlmPrompt.includes("Rabbit House") &&
          lastLlmPrompt.includes("zhi nai") &&
          lastLlmPrompt.includes("点兔日常"),
        `Expected Alt+Return cloud_llm #1 "智乃特调咖啡" with full context prompt, got calls=${mockLlmCalls} cands=${JSON.stringify(cloudCands)}`
      );
      const cloudSession = pipeline.sessions.getOrCreate("ic_cloud_llm");
      assert(
        cloudSession.allCandidates[0]?.source === "qwen_daemon" &&
          cloudSession.allCandidates[0]?.badges === undefined,
        "Expected cloud_llm candidate to use source='qwen_daemon' with zero badge clutter"
      );
      console.log(
        `[PASS] Rime-Parity Builtin Plugins (rime_tools date/R1024/U4e2d, corrector, Alt+Return non-blocking cloud_llm in ${altRetMs.toFixed(2)}ms)`
      );
    } finally {
      if (prevCloudCfgEnv === undefined) {
        delete process.env.NEXIME_CLOUD_LLM_CONFIG;
      } else {
        process.env.NEXIME_CLOUD_LLM_CONFIG = prevCloudCfgEnv;
      }
      mockLlmServer.stop(true);
    }
  } finally {
    wsOverlay.close();
    connA.close();
    connB.close();
    await server.stop();
    await qwenTarget.cleanup();
    rmSync(tmpDir, { recursive: true, force: true });
  }

  console.log("=== ALL NEXIME CORE VERIFICATION CHECKS PASSED ===");
}

if (import.meta.main) {
  runCoreVerification().catch((err) => {
    console.error("[FAIL] Core verification failed:", err);
    process.exit(1);
  });
}
