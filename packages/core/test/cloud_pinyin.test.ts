import { useIsolatedEnvironment } from "./isolated_environment";
import { expect, test } from "bun:test";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { CloudPinyin } from "../src/cloud_pinyin";
import { NeximePipeline, type StateUpdatePayload } from "../src/pipeline";
import { NeximeServer } from "../src/server";
import { QwenDaemonTranslator } from "../src/translators/qwen_daemon";
import { UserDictTranslator } from "../src/translators/user_dict";

useIsolatedEnvironment();

test("cloud pinyin tries Baidu, Bing, Google in order and keeps the Google syllable delimiter", async () => {
  const urls: URL[] = [];
  const client = new CloudPinyin(async (url) => {
    const parsed = new URL(url);
    urls.push(parsed);
    if (parsed.hostname === "www.baidu.com") return Response.json({ g: [{ q: "unrelated" }] });
    if (parsed.hostname === "api.bing.com") return new Response("callback({\"AS\":{\"Results\":[]}})");
    return Response.json(["SUCCESS", [["ni'hao", ["你好", "妮好", "倪好", "你号", "拟好", "你浩"]]]]);
  });
  const segment = { tag: "shuangpin" as const, raw: "nihk", expandedPinyin: "ni'hao",
    displayPreedit: "ni hao", syllables: ["ni", "hao"] };
  expect(await client.lookup(segment, "auto", new AbortController().signal)).toHaveLength(5);
  expect(urls.map((url) => url.hostname)).toEqual(["www.baidu.com", "api.bing.com", "inputtools.google.com"]);
  expect(urls[2].searchParams.get("text")).toBe("ni'hao");
  urls.length = 0;
  expect(await client.lookup(segment, "bing", new AbortController().signal)).toEqual([]);
  expect(urls.map((url) => url.hostname)).toEqual(["api.bing.com"]);
});

function pipelineWithCloud(client: CloudPinyin) {
  return new NeximePipeline({ cloudPinyinClient: client, cloudPinyin: { provider: "google" },
    persistConfig: false, defaultSchemaId: "quanpin" });
}

function send(pipeline: NeximePipeline, key: string, flags = {}, ic = "editor") {
  return pipeline.handleKeyEvent({ ic, program: "editor", seq: 0, key,
    sym: key.length === 1 ? key.charCodeAt(0) : 0, states: 0, isRelease: false, ctx: "",
    cursor: { x: 0, y: 0, w: 0, h: 0, scale: 1, display: "wayland:" }, ...flags });
}

function startCloud(pipeline: NeximePipeline, input = "nihao") {
  const published = Promise.withResolvers<StateUpdatePayload>();
  pipeline.onAsyncStateUpdate = (update) => {
    if (update.asyncCandidates.length) published.resolve(update);
  };
  pipeline.simulateInput({ ic: "editor", input });
  return published.promise;
}

test("overlay placement reverses async arrows for the matching input context only", async () => {
  const pipeline = pipelineWithCloud(new CloudPinyin(async () =>
    Response.json(["SUCCESS", [["nihao", ["拟蒿"]]]])));
  const dir = mkdtempSync(join(tmpdir(), "nexime-overlay-test-"));
  const server = new NeximeServer({ pipeline, port: 0, unixSocketPath: join(dir, "core.sock") });
  const key = (name: string, flags = {}) => send(pipeline, name, { source: "fcitx5", ...flags });
  const report = (ic: string, above: boolean) => JSON.stringify({ type: "overlay_placement", ic, above });
  const open = async (role: string) => {
    const ws = new WebSocket(`ws://127.0.0.1:${server.port}/ws?role=${role}`);
    await new Promise<void>((resolve, reject) => {
      ws.onopen = () => resolve();
      ws.onerror = reject;
    });
    return ws;
  };
  const sync = async (ws: WebSocket, message: string) => {
    const seq = ++pipeline.sessions.peek("editor")!.seq;
    const nextRender = new Promise<void>((resolve) => {
      const onMessage = (event: MessageEvent) => {
        const render = JSON.parse(String(event.data));
        if (render.type !== "render" || render.state.ic !== "editor" || render.state.seq !== seq) return;
        ws.removeEventListener("message", onMessage);
        resolve();
      };
      ws.addEventListener("message", onMessage);
    });
    ws.send(message);
    ws.send(JSON.stringify({ type: "page", ic: "editor", delta: 0 }));
    await nextRender;
  };
  try {
    await server.start();
    const row = await startCloud(pipeline);
    const overlay = await open("overlay");
    const playground = await open("playground");
    await sync(playground, report("editor", true));
    expect(key("Down").asyncCursor).toBe(0);
    expect(key("Up").asyncCursor).toBe(-1);

    await sync(overlay, report("other-editor", true));
    expect(key("Down").asyncCursor).toBe(0);
    expect(key("Up").asyncCursor).toBe(-1);
    await sync(overlay, report("editor", true));
    const focused = key("Up");
    expect(focused.asyncCursor).toBe(0);
    expect(focused.candidates).toEqual(row.candidates);
    expect(key("Down").asyncCursor).toBe(-1);

    expect(key("Tab").asyncCursor).toBe(0);
    expect(key("Tab").asyncCursor).toBe(-1);
    await sync(overlay, report("editor", false));
    expect(key("Down").asyncCursor).toBe(0);
    expect(key("Up").asyncCursor).toBe(-1);

    await sync(overlay, report("editor", true));
    expect(key("Down", { forceClassicUI: true }).asyncCursor).toBe(0);
    expect(key("Up", { forceClassicUI: true }).asyncCursor).toBe(-1);
  } finally {
    await server.stop();
    rmSync(dir, { recursive: true, force: true });
  }
});

test("auto cloud pinyin tries the next provider when results duplicate local candidates", async () => {
  const hosts: string[] = [];
  const userDict = new UserDictTranslator(":memory:");
  userDict.recordCommit(["chang", "ting", "song", "bie"], "changtingsongbie", "长亭送别");
  const pipeline = new NeximePipeline({
    userDict, cloudPinyin: { provider: "auto" }, persistConfig: false, defaultSchemaId: "quanpin",
    cloudPinyinClient: new CloudPinyin(async (url) => {
      const { hostname } = new URL(url);
      hosts.push(hostname);
      if (hostname === "www.baidu.com") return Response.json({ g: [{ q: "长亭送别" }] });
      if (hostname === "api.bing.com") {
        return Response.json({ AS: { Results: [{ Suggests: [{ Txt: "长亭送别" }] }] } });
      }
      return Response.json(["SUCCESS", [["changtingsongbie", ["畅听"], [], { matched_length: [9] }]]]);
    }),
  });
  const row = await startCloud(pipeline, "changtingsongbie");
  expect(row.candidates.some(({ text }) => text === "长亭送别")).toBe(true);
  expect(row.asyncCandidates.map(({ text }) => text)).toEqual(["畅听"]);
  expect(hosts).toEqual(["www.baidu.com", "api.bing.com", "inputtools.google.com"]);
  send(pipeline, "Escape");
  userDict.close();
});

test("Google trusts full-match metadata for a single Han character across a syllable delimiter", async () => {
  const client = new CloudPinyin(async (url) => {
    expect(new URL(url).searchParams.get("text")).toBe("xi'an");
    return Response.json(["SUCCESS", [["xi'an", ["先", "西", "希"], [], { matched_length: [5, 2] }]]]);
  });
  const segment = { tag: "pinyin" as const, raw: "xi'an", expandedPinyin: "xi'an",
    displayPreedit: "xi an", syllables: ["xi", "an"] };
  expect(await client.lookup(segment, "google", new AbortController().signal)).toEqual([
    { text: "先", consumedSyllables: 2 },
    { text: "西", consumedSyllables: 1 },
    { text: "希", consumedSyllables: 1 },
  ]);
});

test("Google partial-match metadata leaves unmatched pinyin in composition", async () => {
  const pipeline = pipelineWithCloud(new CloudPinyin(async () =>
    Response.json(["SUCCESS", [["nihao", ["乜", "倪"], [], { matched_length: [2, 2] }]]])));
  const row = await startCloud(pipeline);
  expect(row.asyncCandidates.map((candidate) => candidate.text)).toEqual(["乜", "倪"]);
  send(pipeline, "Down");
  expect(send(pipeline, "Return").commit).toBe("乜");
  expect(pipeline.sessions.getActive().rawInput).toBe("hao");
});

test("cloud row never renumbers main candidates and supports focused keyboard and mouse selection", async () => {
  const pipeline = pipelineWithCloud(new CloudPinyin(async () =>
    Response.json(["SUCCESS", [["nihao", ["拟蒿", "倪蒿", "霓皓"]]]])));
  async function start() {
    const published = Promise.withResolvers<StateUpdatePayload>();
    pipeline.onAsyncStateUpdate = (update) => {
      if (update.asyncCandidates.length) published.resolve(update);
    };
    pipeline.simulateInput({ ic: "editor", input: "nihao" });
    const original = pipeline.sessions.getActive().pageCandidates.map((candidate) => candidate.id);
    const update = await published.promise;
    expect(update.candidates.map((candidate) => candidate.id)).toEqual(original);
    return update;
  }
  const update = await start();
  expect(send(pipeline, "Down").asyncCursor).toBe(0);
  expect(send(pipeline, "Right").asyncCursor).toBe(1);
  expect(send(pipeline, "Up").cursorInPage).toBe(update.cursorInPage);
  expect(send(pipeline, "Down").asyncCursor).toBe(0);
  expect(send(pipeline, "Right").asyncCursor).toBe(1);
  expect(send(pipeline, "Return").commit).toBe("倪蒿");
  expect(send(pipeline, "Down").asyncCandidates).toEqual([]);
  await start();
  send(pipeline, "Down");
  expect(send(pipeline, "3").commit).toBe("霓皓");
  const next = await start();
  expect(pipeline.handleSelectCandidateClassic("editor", 0, update.asyncCandidates[0].id).handled).toBe(false);
  expect(pipeline.handleSelectCandidateClassic("editor", 0, next.asyncCandidates[0].id).commit).toBe("拟蒿");
});

test("late Qwen results append to the cloud row without moving its focus or the main row", async () => {
  const prediction = Promise.withResolvers<Awaited<ReturnType<QwenDaemonTranslator["translate"]>>>();
  const qwenDaemon = new QwenDaemonTranslator();
  qwenDaemon.isSocketPresent = () => true;
  qwenDaemon.translate = () => prediction.promise;
  const userDict = new UserDictTranslator(":memory:");
  userDict.recordCommit(["ni", "hao"], "nihao", "你好");
  const pipeline = new NeximePipeline({
    userDict, qwenDaemon, persistConfig: false, defaultSchemaId: "quanpin",
    cloudPinyin: { provider: "google" },
    cloudPinyinClient: new CloudPinyin(async () =>
      Response.json(["SUCCESS", [["nihao", ["拟蒿", "倪蒿"]]]])),
  });
  try {
    const cloud = await startCloud(pipeline);
    expect(send(pipeline, "Down").asyncCursor).toBe(0);
    expect(send(pipeline, "Right").asyncCursor).toBe(1);
    const mixed = Promise.withResolvers<StateUpdatePayload>();
    pipeline.onAsyncStateUpdate = mixed.resolve;
    prediction.resolve(["你好", "拟蒿", "霓皓"].map((word, index) => ({
      id: `qwen_${index}`, text: word, source: "qwen_daemon", score: 100 - index,
      consumedSyllables: 2,
    })));
    const update = await mixed.promise;
    expect(update.candidates).toEqual(cloud.candidates);
    expect(update.asyncCandidates.slice(0, 2)).toEqual(cloud.asyncCandidates);
    expect(update.asyncCandidates.map((candidate) => candidate.text)).toEqual(["拟蒿", "倪蒿", "霓皓"]);
    expect(update.asyncCursor).toBe(1);
    pipeline.updateCloudPinyinConfig({ enabled: false });
    expect(send(pipeline, "Down").asyncCandidates.map((candidate) => candidate.text)).toEqual(["霓皓"]);
    expect(send(pipeline, "Return").commit).toBe("霓皓");
  } finally {
    qwenDaemon.close();
    userDict.close();
  }
});

test("composing reserves an empty async row until real suggestions arrive", async () => {
  const pipeline = pipelineWithCloud(new CloudPinyin(async () =>
    Response.json(["SUCCESS", [["nihao", ["拟蒿"]]]])));
  const pending = startCloud(pipeline);
  const empty = send(pipeline, "Alt_L", { states: 8 });
  expect(empty.reserveAsyncRow).toBe(true);
  expect(empty.asyncCandidates).toEqual([]);
  expect(send(pipeline, "Alt_L", { isRelease: true }).handled).toBe(false);
  expect((await pending).reserveAsyncRow).toBe(true);
  expect(send(pipeline, "Alt_L", { states: 8 }).reserveAsyncRow).toBe(true);
  expect(send(pipeline, "Alt_L", { isRelease: true, password: true }).reserveAsyncRow).toBe(false);
  pipeline.updateCloudPinyinConfig({ enabled: false });
  expect(send(pipeline, "Alt_L", { isRelease: true, password: false }).reserveAsyncRow).toBe(false);
  expect(send(pipeline, "Escape").reserveAsyncRow).toBe(false);
});

test("short bare Shift taps keep the non-Fcitx language toggle", async () => {
  const pipeline = pipelineWithCloud(new CloudPinyin(async () =>
    Response.json(["SUCCESS", [["nihao", ["拟蒿"]]]])));
  const press = (key: string) => send(pipeline, key, { states: 1 });
  const release = (key: string) => send(pipeline, key, { states: 1, isRelease: true });
  expect(press("Shift_L").handled).toBe(false);
  expect(release("Shift_L").subMode).toBe("En");
  press("Shift_R");
  expect(release("Shift_R").subMode).toBe("中");
  await startCloud(pipeline);
  expect(press("Shift_L").asyncCursor).toBe(-1);
  const focused = release("Shift_L");
  expect(focused.handled).toBe(true);
  expect(focused.asyncCursor).toBe(-1);
  expect(focused.subMode).toBe("En");
  expect(focused.commit).toBe("nihao");
  expect(press("Shift_R").handled).toBe(false);
  expect(release("Shift_R").subMode).toBe("中");
  await startCloud(pipeline);
  press("Shift_R");
  await Bun.sleep(320);
  expect(release("Shift_R").handled).toBe(false);
  press("Shift_L");
  press("Shift_R");
  expect(release("Shift_R").handled).toBe(false);
  expect(release("Shift_L").handled).toBe(false);
  const altPress = (key: string) => send(pipeline, key, { states: 8 });
  expect(altPress("Alt_L").handled).toBe(false);
  expect(send(pipeline, "Alt_L", { isRelease: true }).asyncCursor).toBe(-1);
  for (const chord of ["Tab", "Return"]) {
    altPress("Alt_L");
    expect(altPress(chord).handled).toBe(false);
    const result = send(pipeline, "Alt_L", { isRelease: true });
    expect(result.handled).toBe(false);
    expect(result.asyncCursor).toBe(-1);
  }
  press("Shift_L");
  press("A");
  expect(release("Shift_L").handled).toBe(false);
  expect(release("Shift_L").subMode).toBe("中");
  send(pipeline, "Escape");
});

test("a Fcitx recovery reset fences delayed keys without clearing newer input", () => {
  const pipeline = new NeximePipeline({ persistConfig: false, defaultSchemaId: "quanpin" });
  const key = (letter: string, seq: number) => send(pipeline, letter, { source: "fcitx5", seq });
  expect(key("n", 1).preedit).toBe("n");
  expect(pipeline.handleReset("editor", "reset", 2).commit).toBe("");
  expect(key("i", 2).preedit).toBe("");
  expect(key("h", 3).preedit).toBe("h");
  expect(pipeline.handleReset("editor", "reset", 2).commit).toBe("");
  expect(key("a", 4).preedit).toBe("ha");
});

test("Fcitx Shift passes through and only unmodified Tab toggles the populated async row", async () => {
  const pipeline = pipelineWithCloud(new CloudPinyin(async () =>
    Response.json(["SUCCESS", [["nihao", ["拟蒿"]]]])));
  const fcitxKey = (key: string, flags = {}) =>
    send(pipeline, key, { source: "fcitx5", ...flags });
  const tap = (key: string) => {
    expect(fcitxKey(key, { states: 1 }).handled).toBe(false);
    return fcitxKey(key, { isRelease: true, states: 1 });
  };
  const idle = tap("Shift_L");
  expect(idle.handled).toBe(false);
  expect(idle.subMode).toBe("中");

  const placeholder = fcitxKey("n");
  expect(placeholder.reserveAsyncRow).toBe(true);
  expect(placeholder.asyncCandidates).toEqual([]);
  expect(fcitxKey("Tab").asyncCursor).toBe(-1);
  const composing = tap("Shift_R");
  expect(composing.handled).toBe(false);
  expect(composing.subMode).toBe("中");
  expect(composing.preedit).toBe(placeholder.preedit);
  expect(composing.commit).toBe("");
  fcitxKey("Escape");

  const row = await startCloud(pipeline);
  expect(tap("Shift_L").handled).toBe(false);
  expect(fcitxKey("Tab", { states: 1 }).asyncCursor).toBe(-1);
  expect(fcitxKey("Tab", { states: 4 }).handled).toBe(false);
  expect(fcitxKey("Tab", { isRelease: true }).handled).toBe(false);
  const focused = fcitxKey("Tab");
  expect(focused.handled).toBe(true);
  expect(focused.asyncCursor).toBe(0);
  expect(focused.candidates).toEqual(row.candidates);
  expect(tap("Shift_R").asyncCursor).toBe(0);
  expect(fcitxKey("Tab").asyncCursor).toBe(-1);
  fcitxKey("Shift_L", { states: 1 });
  fcitxKey("A", { states: 1 });
  const chordRelease = fcitxKey("Shift_L", { states: 1, isRelease: true });
  expect(chordRelease.handled).toBe(false);
  expect(chordRelease.subMode).toBe("中");
  fcitxKey("Escape");
});

test("delete chords do not delete the primary candidate while the cloud row has focus", async () => {
  const pipeline = pipelineWithCloud(new CloudPinyin(async () =>
    Response.json(["SUCCESS", [["nihao", ["拟蒿"]]]])));
  const deleted: string[] = [];
  pipeline.userDict.deleteWord = (_pinyin, text) => { deleted.push(text); };
  await startCloud(pipeline);
  send(pipeline, "Down");
  expect(send(pipeline, "Delete", { states: 1 }).asyncCursor).toBe(0);
  expect(send(pipeline, "k", { states: 4 }).asyncCursor).toBe(0);
  expect(deleted).toEqual([]);
  send(pipeline, "Up");
  send(pipeline, "Delete", { states: 1 });
  expect(deleted).toHaveLength(1);
  send(pipeline, "Escape");
});

test("punctuation commits the highlighted cloud candidate before the punctuation", async () => {
  const pipeline = pipelineWithCloud(new CloudPinyin(async () =>
    Response.json(["SUCCESS", [["nihao", ["拟蒿", "倪蒿"]]]])));
  await startCloud(pipeline);
  send(pipeline, "Down");
  send(pipeline, "Right");
  expect(send(pipeline, ",").commit).toBe("倪蒿，");
  expect(pipeline.sessions.getActive().rawInput).toBe("");
});

test("cloud focus swallows unlisted selection digits and commits the highlighted candidate before 0", async () => {
  const pipeline = pipelineWithCloud(new CloudPinyin(async () =>
    Response.json(["SUCCESS", [["nihao", ["拟蒿", "倪蒿"]]]])));
  await startCloud(pipeline);
  send(pipeline, "Down");
  send(pipeline, "Right");
  for (const key of ["3", "9"]) {
    const reply = send(pipeline, key);
    expect(reply.handled).toBe(true);
    expect(reply.commit).toBe("");
    expect(reply.asyncCursor).toBe(1);
    expect(pipeline.sessions.getActive().rawInput).toBe("nihao");
  }
  expect(send(pipeline, "0").commit).toBe("倪蒿0");
  expect(pipeline.sessions.getActive().rawInput).toBe("");
});

test("debounced cloud lookup ignores late responses after edits and skips private or inactive contexts", async () => {
  const started = Promise.withResolvers<void>();
  const deferred = Promise.withResolvers<Response>();
  let calls = 0;
  const pipeline = pipelineWithCloud(new CloudPinyin(() => {
    calls++;
    started.resolve();
    return deferred.promise;
  }));
  pipeline.simulateInput({ ic: "editor", input: "nihao" });
  await Bun.sleep(40);
  expect(calls).toBe(0);
  await started.promise;
  send(pipeline, "a");
  send(pipeline, "Up", { password: true });
  deferred.resolve(Response.json(["SUCCESS", [["nihao", ["拟蒿"]]]]));
  await Bun.sleep(200);
  expect(calls).toBe(1);
  expect(pipeline.sessions.getActive().asyncCandidates).toEqual([]);
  send(pipeline, "Up", { privateMode: false });
  pipeline.simulateInput({ ic: "editor", input: "nihao" });
  send(pipeline, "Up", { privateMode: true });
  send(pipeline, "Down", {}, "other");
  await Bun.sleep(200);
  expect(calls).toBe(1);
});
