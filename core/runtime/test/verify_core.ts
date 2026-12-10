import { mkdirSync, rmSync, writeFileSync } from "node:fs";
import path from "node:path";
import type { RenderState } from "@nexime/sdk";
import { NeximePipeline } from "../src/pipeline";
import { PluginHost } from "../src/plugin_host";
import { expandInputBySchema } from "../src/schemas";
import { NeximeServer } from "../src/server";
import { QwenDaemonTranslator } from "../src/translators/qwen_daemon";
import { SqliteLexiconTranslator } from "../src/translators/sqlite_lexicon";
import { UserDictTranslator } from "../src/translators/user_dict";
import { fixtureLexicon } from "./lexicon_fixture";
import {
  assert,
  JsonLineSocketClient,
  runPluginsHotReloadAndRimeParityChecks,
  startFixtureQwenWorker,
  spawnTempQwenWorkerIfNeeded,
} from "./verify_core_helpers";

export async function runCoreVerification(useFixtures = false): Promise<void> {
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
  const qwenTarget = useFixtures
    ? await startFixtureQwenWorker(path.join(tmpDir, "qwen.sock"))
    : await spawnTempQwenWorkerIfNeeded(liveQwenSock);

  const userDict = new UserDictTranslator(path.join(tmpDir, "test_user_dict.sqlite"));
  const lexicon = useFixtures ? fixtureLexicon(tmpDir) : new SqliteLexiconTranslator();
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
      JSON.stringify(phase1Cands) === JSON.stringify(phase0Cands),
      `Phase 1 reordered the primary candidates: ${JSON.stringify(phase1Cands)}`
    );
    if (useFixtures) {
      const asyncCands = phase1Update.asyncCandidates as Array<{ text: string; comment: string }>;
      assert(asyncCands.some((c) => c.text === "相逢之奈" && c.comment === "AI"),
        `Expected Qwen prediction in the async row, got ${JSON.stringify(asyncCands)}`);
      assert(!asyncCands.some((c) => c.text === "香风智乃"), "Qwen duplicated a local full-span candidate");
    }
    assert(
      String(phase1Update.auxUp).includes("AI"),
      `Expected Phase 1 auxUp to include AI latency badge, got ${phase1Update.auxUp}`
    );

    const statusRes = (await (await fetch(`${baseUrl}/api/status`)).json()) as {
      state: RenderState;
    };
    assert(
      statusRes.state.candidates[0]?.text === "香风智乃" &&
        statusRes.state.candidates[0]?.rich === undefined &&
        statusRes.state.candidates[0]?.comment === "",
      "Expected normal typing candidate 香风智乃 to have clean minimalist comment & no rich card"
    );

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
      wikiRes.state.asyncCandidates?.some((candidate) =>
        candidate.rich?.kind === "html" && candidate.rich.html?.includes("请问您今天要来点兔子吗")),
      "Expected ACG encyclopedia rich HTML preview card on /wiki 香风智乃"
    );
    const wikiEnter = await connA.request({
      type: "key_event", ic: "ic_wiki", seq: seq++,
      sym: 65293, key: "Return", states: 0, isRelease: false,
    });
    assert(wikiEnter.commit === "香风智乃", `Expected Enter to commit /wiki result, got ${wikiEnter.commit}`);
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
    // 2b. Verify Microsoft Shuangpin Rime Parity, Partial Selection, Chords & Numeric Guard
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
      states: 1,
      isRelease: false,
      ctx: "",
      cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
    });
    assert(
      shiftReturnReply.handled === true && shiftReturnReply.commit === "vi yu ru he`k",
      `Expected Shift+Return to commit space-separated preedit, got ${JSON.stringify(shiftReturnReply)}`
    );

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
      states: 4,
      isRelease: false,
      ctx: "",
      cursor: { x: 420, y: 360, w: 2, h: 24, scale: 1, display: "wayland:" },
    });
    assert(
      ctrlKReply.handled === true && userDict.getWordFreq("zhiyuruhe", "至于如何") === 0,
      "Expected Ctrl+K to purge highlighted word from user_dict and re-run pipeline"
    );

    const switchImAck = await connA.request({
      type: "reset",
      ic: "ic_del_ud",
      reason: "switch_im",
    });
    assert(
      switchImAck.commit === "viyuruhe",
      `Expected reset(switch_im) to commit rawInput "viyuruhe", got ${JSON.stringify(switchImAck)}`
    );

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
    shiftSess.shiftPressAt = Date.now() - 450;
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

    seq = await runPluginsHotReloadAndRimeParityChecks({
      baseUrl,
      tmpDir,
      hotPluginPath,
      pluginHost,
      pipeline,
      connA,
      connB,
      wsOverlay,
      overlayRenders,
      startSeq: seq,
    });
  } finally {
    wsOverlay.close();
    connA.close();
    connB.close();
    await server.stop();
    qwenDaemon.close();
    userDict.close();
    lexicon.close();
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
