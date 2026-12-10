import { existsSync, rmSync, writeFileSync } from "node:fs";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import { createInterface } from "node:readline";
import type { RenderState } from "@nexime/sdk";
import type { NeximePipeline } from "../src/pipeline";
import { getDefaultModelPath } from "../src/paths";
import { BUILTIN_PLUGINS, type PluginHost } from "../src/plugin_host";
import correctorPlugin from "../src/plugins/corrector";

export function assert(cond: unknown, msg: string): asserts cond {
  if (!cond) {
    throw new Error(`ASSERTION FAILED: ${msg}`);
  }
}

export class JsonLineSocketClient {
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

export async function probeQwenSocket(socketPath: string, timeoutMs = 250): Promise<boolean> {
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

export async function spawnTempQwenWorkerIfNeeded(liveSock: string): Promise<{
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
    "../../../desktop/linux/daemon/cpp/build/qwen-pinyin-daemon"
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
      process.env.QWEN_PINYIN_DATA_DIR
        ? path.join(dataDir, "qwen3-0.6b-pinyin-v2-q4_k_m.gguf")
        : getDefaultModelPath(),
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

export async function startFixtureQwenWorker(socketPath: string) {
  const phrases: Record<string, string[]> = {
    xiangfengzhinai: ["香风智乃", "相逢之奈"],
    zhiyuruhe: ["至于如何"],
  };
  rmSync(socketPath, { force: true });
  const server = net.createServer((socket) => {
    const lines = createInterface({ input: socket });
    lines.on("error", (err: NodeJS.ErrnoException) => {
      if (err.code !== "ECONNRESET") throw err;
      lines.close();
    });
    lines.on("line", (line) => {
      const { py = "" } = JSON.parse(line) as { py?: string };
      const candidates = phrases[py.replace(/['\s]/g, "")] ?? [];
      socket.write(JSON.stringify({ ok: true, candidates, segments: [], ms: 12 }) + "\n");
    });
  });
  await new Promise<void>((resolve, reject) => {
    server.once("error", reject);
    server.listen(socketPath, resolve);
  });
  return {
    socketPath,
    cleanup: () => new Promise<void>((resolve) => server.close(() => resolve())),
  };
}

export async function runPluginsHotReloadAndRimeParityChecks(params: {
  baseUrl: string;
  tmpDir: string;
  hotPluginPath: string;
  pluginHost: PluginHost;
  pipeline: NeximePipeline;
  connA: JsonLineSocketClient;
  connB: JsonLineSocketClient;
  wsOverlay: WebSocket;
  overlayRenders: RenderState[];
  startSeq: number;
}): Promise<number> {
  const {
    baseUrl,
    tmpDir,
    hotPluginPath,
    pluginHost,
    pipeline,
    connA,
    connB,
    wsOverlay,
    overlayRenders,
  } = params;
  let seq = params.startSeq;

  // -----------------------------------------------------------------------
  // 3. Verify Rich Showcase Plugins: /calc 1024*768, /bqb, /color #4f46e5, /sys
  // -----------------------------------------------------------------------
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
    sysRes.state.asyncCandidates?.some((candidate) =>
      candidate.rich?.kind === "html" && candidate.rich.html?.includes("内存占用 (RAM)")),
    "Expected async /sys CPU/RAM progress bar HTML card"
  );
  const sysEnter = await connA.request({
    type: "key_event", ic: "ic_cmd", seq: seq++,
    sym: 65293, key: "Return", states: 0, isRelease: false,
  });
  assert(sysEnter.commit === sysRes.state.asyncCandidates?.[0]?.text,
    `Expected Enter to commit /sys summary, got ${sysEnter.commit}`);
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
  // 6. Verify Rime-Parity Built-in Plugins (`rime_tools`, `corrector`, `cloud_llm`)
  // -----------------------------------------------------------------------
  const builtinIds = new Set(BUILTIN_PLUGINS.map((p) => p.id));
  for (const expectedId of ["rime_tools", "corrector", "cloud_llm"]) {
    assert(
      builtinIds.has(expectedId) && Boolean(pluginHost.getPluginById(expectedId)),
      `Expected ${expectedId} in BUILTIN_PLUGINS and active PluginHost`
    );
  }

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
    const cloudCands = cloudUpdate.asyncCandidates as Array<{ text: string; comment: string }>;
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
      cloudSession.asyncCandidates[0]?.source === "qwen_daemon" &&
        cloudSession.asyncCandidates[0]?.badges === undefined,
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

  return seq;
}
