#!/usr/bin/env bun
import { existsSync, mkdirSync, readdirSync, statSync, writeFileSync } from "node:fs";
import net from "node:net";
import path from "node:path";
import { getConfigPath, loadUserConfig, saveUserConfig } from "../../packages/core/src/config";
import {
  getDefaultBaseWordsPath,
  getDefaultCustomPhrasesPath,
  getDefaultLexiconPath,
  getDefaultModelPath,
  getDefaultSingleCharsPath,
  getDefaultTypoGraphPath,
  getUserPluginsDir,
  getXdgRuntimeDir,
} from "../../packages/core/src/paths";
import { SCHEMAS, type SchemaId } from "../../packages/core/src/schemas";

interface QwenSockResponse {
  ok: boolean;
  sleeping?: boolean;
  rss_mb?: number;
  error?: string;
}

interface CoreStatusResponse {
  ok: boolean;
  pid: number;
  uptimeSec: number;
  unixSocket: string;
  httpOrigin: string;
  overlayClients: number;
  playgroundClients: number;
  activeIc: string;
  defaultSchemaId: string;
  typoTolerant: boolean;
  lexiconReady: boolean;
  qwenSocket: string;
  qwenSocketPresent: boolean;
  pluginCount: number;
  totalHotReloads: number;
  state?: {
    visible?: boolean;
    schemaId?: string;
    schemaName?: string;
    subMode?: string;
  };
}

interface CorePluginsResponse {
  ok: boolean;
  platform?: string;
  totalHotReloads: number;
  plugins: Array<{
    id: string;
    name: string;
    version: string;
    origin: "builtin" | "user";
    enabled?: boolean;
    triggers?: string[];
    platforms?: string[];
    reloadCount: number;
    error?: string;
  }>;
}

const MAX_SOCK_LINE_BYTES = 64 * 1024;

function getCoreOrigin(): string {
  return (process.env.NEXIME_PUBLIC_ORIGIN || "http://127.0.0.1:18990")
    .trim()
    .replace(/\/+$/, "");
}

function getQwenSocketPath(): string {
  return process.env.QWEN_PINYIN_SOCK || path.join(getXdgRuntimeDir(), "qwen-pinyin.sock");
}

function getNeximeSocketPath(): string {
  return process.env.NEXIME_SOCK || path.join(getXdgRuntimeDir(), "nexime.sock");
}

async function fetchJsonWithTimeout<T>(url: string, timeoutMs = 1500): Promise<T | null> {
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), timeoutMs);
  try {
    const resp = await fetch(url, { signal: ctrl.signal });
    if (!resp.ok) {
      void resp.body?.cancel().catch(() => {});
      return null;
    }
    return (await resp.json()) as T;
  } catch {
    return null;
  } finally {
    clearTimeout(timer);
  }
}

function sendQwenOp(
  socketPath: string,
  op: "status" | "sleep" | "warmup",
  timeoutMs = 8000
): Promise<QwenSockResponse | null> {
  return new Promise((resolve) => {
    if (!socketPath || !existsSync(socketPath)) {
      resolve(null);
      return;
    }

    let done = false;
    let buf = "";
    let sock: net.Socket;

    try {
      sock = net.createConnection(socketPath);
    } catch {
      resolve(null);
      return;
    }

    const onConnect = () => {
      if (done || sock.destroyed) return;
      try {
        sock.write(JSON.stringify({ op }) + "\n");
      } catch {
        finish(null);
      }
    };

    const onData = (chunk: Buffer | string) => {
      buf += typeof chunk === "string" ? chunk : chunk.toString("utf8");
      const nl = buf.indexOf("\n");
      if (nl !== -1) {
        try {
          finish(JSON.parse(buf.slice(0, nl).trim()) as QwenSockResponse);
        } catch {
          finish(null);
        }
        return;
      }
      if (buf.length > MAX_SOCK_LINE_BYTES) {
        finish(null);
      }
    };

    const onError = () => finish(null);
    const onClose = () => finish(null);

    const finish = (val: QwenSockResponse | null) => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      sock.off("connect", onConnect);
      sock.off("data", onData);
      sock.off("close", onClose);
      try {
        sock.end();
      } catch {
        // ignore
      }
      try {
        sock.destroy();
      } catch {
        // ignore
      }
      sock.unref?.();
      resolve(val);
    };

    const timer = setTimeout(() => finish(null), timeoutMs);

    // Keep an error listener registered for the entire lifetime of the socket
    sock.on("error", onError);
    sock.once("connect", onConnect);
    sock.on("data", onData);
    sock.once("close", onClose);
  });
}

async function sendWsSchemaUpdate(origin: string, schemaId: string): Promise<boolean> {
  const cleanOrigin = origin.trim().replace(/\/+$/, "");
  const wsUrl = cleanOrigin.replace(/^http/i, "ws") + "/ws?role=playground";
  return new Promise((resolve) => {
    let settled = false;
    let sentAction = false;
    let ackTimer: ReturnType<typeof setTimeout> | null = null;
    let ws: WebSocket | null = null;

    const finish = (ok: boolean) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      if (ackTimer !== null) {
        clearTimeout(ackTimer);
        ackTimer = null;
      }
      if (ws) {
        ws.onopen = null;
        ws.onmessage = null;
        ws.onerror = null;
        ws.onclose = null;
        try {
          if (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING) {
            ws.close(1000);
          }
        } catch {
          // ignore
        }
      }
      resolve(ok);
    };

    const timer = setTimeout(() => finish(sentAction), 1500);
    try {
      ws = new WebSocket(wsUrl);
    } catch {
      finish(false);
      return;
    }

    ws.onopen = () => {
      if (settled || !ws) return;
      try {
        ws.send(
          JSON.stringify({
            type: "plugin_action",
            ic: "default",
            pluginId: "schema_cmd",
            actionId: "set_schema",
            payload: { schemaId },
          })
        );
        sentAction = true;
        ackTimer = setTimeout(() => finish(true), 80);
      } catch {
        finish(false);
      }
    };

    ws.onmessage = (ev) => {
      if (!sentAction || settled) return;
      try {
        const msg = JSON.parse(typeof ev.data === "string" ? ev.data : String(ev.data)) as {
          type?: string;
          state?: { schemaId?: string };
        };
        if (msg.type === "render" && msg.state?.schemaId === schemaId) {
          finish(true);
        }
      } catch {
        // ignore non-JSON frames
      }
    };

    ws.onerror = () => finish(false);
    ws.onclose = () => finish(sentAction);
  });
}

function formatBytes(bytes: number): string {
  if (bytes >= 1024 ** 3) return `${(bytes / 1024 ** 3).toFixed(2)} GB`;
  if (bytes >= 1024 ** 2) return `${(bytes / 1024 ** 2).toFixed(1)} MB`;
  if (bytes >= 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${bytes} B`;
}

async function cmdStatus(asJson: boolean): Promise<void> {
  const origin = getCoreOrigin();
  const [core, pluginsResp] = await Promise.all([
    fetchJsonWithTimeout<CoreStatusResponse>(`${origin}/api/status`),
    fetchJsonWithTimeout<CorePluginsResponse>(`${origin}/api/plugins`),
  ]);

  const qwenSock = core?.qwenSocket || getQwenSocketPath();
  const qwen = await sendQwenOp(qwenSock, "status", 2000);

  if (asJson) {
    console.log(JSON.stringify({ core, plugins: pluginsResp?.plugins ?? [], qwen }, null, 2));
    return;
  }

  console.log("=== Nexime Live Status ===");
  if (core?.ok) {
    const schemaDef = SCHEMAS[core.defaultSchemaId];
    const schemaLabel = schemaDef
      ? `${core.defaultSchemaId} (${schemaDef.name})`
      : core.defaultSchemaId;
    console.log(`Core Daemon   : ONLINE (PID ${core.pid}, uptime ${core.uptimeSec}s)`);
    console.log(`Endpoints     : ${core.httpOrigin} | ${core.unixSocket}`);
    console.log(
      `Active Schema : ${schemaLabel} [typoTolerant=${core.typoTolerant ? "on" : "off"}]`
    );
    console.log(`Lexicon DB    : ${core.lexiconReady ? "READY" : "UNAVAILABLE"}`);
    console.log(
      `Wayland Panel : ${
        core.overlayClients > 0 ? `CONNECTED (${core.overlayClients} overlay)` : "DISCONNECTED (classic UI fallback)"
      }${core.playgroundClients > 0 ? `, ${core.playgroundClients} playground` : ""}${
        core.state?.visible ? " [VISIBLE]" : " [IDLE]"
      }`
    );
    const plgList = pluginsResp?.plugins ?? [];
    const plgSummary =
      plgList.length > 0
        ? plgList
            .map((p) => `${p.id}${p.origin === "user" ? "(user)" : ""}`)
            .join(", ")
        : `${core.pluginCount} loaded`;
    console.log(
      `TS Plugins    : ${core.pluginCount} loaded (hot-reloads: ${core.totalHotReloads}) — ${plgSummary}`
    );
  } else {
    const saved = loadUserConfig();
    console.log(`Core Daemon   : OFFLINE (${origin}/api/status unreachable)`);
    console.log(`Saved Schema  : ${saved.schemaId} (${getConfigPath()})`);
  }

  if (qwen?.ok) {
    const stateLabel = qwen.sleeping ? "HIBERNATED (0 MB VRAM / idle sleep)" : "AWAKE (model warm)";
    const rssStr = typeof qwen.rss_mb === "number" ? `${qwen.rss_mb.toFixed(1)} MB RSS` : "unknown RSS";
    console.log(`Qwen3 LLM     : ${stateLabel} — ${rssStr} (${qwenSock})`);
  } else if (existsSync(qwenSock)) {
    console.log(`Qwen3 LLM     : UNRESPONSIVE (${qwenSock})`);
  } else {
    console.log(`Qwen3 LLM     : OFFLINE (socket missing: ${qwenSock})`);
  }
}

async function cmdSchema(targetSchema?: string): Promise<void> {
  const origin = getCoreOrigin();
  const validIds = Object.keys(SCHEMAS) as SchemaId[];

  if (!targetSchema) {
    const core = await fetchJsonWithTimeout<CoreStatusResponse>(`${origin}/api/status`);
    const activeId = core?.defaultSchemaId || loadUserConfig().schemaId;
    console.log("Available Nexime Input Schemas:");
    for (const id of validIds) {
      const def = SCHEMAS[id];
      const mark = id === activeId ? "* " : "  ";
      console.log(`${mark}${id.padEnd(10)} ${def.name} — ${def.description}`);
    }
    console.log(`\nSwitch schema with: bun run cli schema <${validIds.join("|")}>`);
    return;
  }

  const normalized = targetSchema.trim().toLowerCase();
  if (!SCHEMAS[normalized]) {
    console.error(
      `[nexime-cli] Unknown schema '${targetSchema}'. Valid schemas: ${validIds.join(", ")}`
    );
    process.exit(1);
  }

  const cfg = loadUserConfig();
  saveUserConfig({ ...cfg, schemaId: normalized });

  const liveUpdated = await sendWsSchemaUpdate(origin, normalized);
  const def = SCHEMAS[normalized];
  console.log(
    `Switched schema -> ${normalized} (${def.name})${
      liveUpdated ? " [applied live + saved]" : ` [saved to ${getConfigPath()}]`
    }`
  );
}

async function cmdPower(mode: "sleep" | "warmup"): Promise<void> {
  let sockPath = getQwenSocketPath();
  if (!existsSync(sockPath)) {
    const core = await fetchJsonWithTimeout<CoreStatusResponse>(
      `${getCoreOrigin()}/api/status`,
      800
    );
    if (core?.qwenSocket && existsSync(core.qwenSocket)) {
      sockPath = core.qwenSocket;
    }
  }

  if (!existsSync(sockPath)) {
    console.error(`[nexime-cli] Qwen daemon socket not found at ${sockPath}`);
    process.exit(1);
  }

  const resp = await sendQwenOp(sockPath, mode, 12000);
  if (!resp || !resp.ok) {
    console.error(`[nexime-cli] Failed to ${mode} Qwen daemon:`, resp?.error || "timeout/error");
    process.exit(1);
  }

  const stateStr = resp.sleeping ? "HIBERNATED" : "AWAKE";
  const rssStr = typeof resp.rss_mb === "number" ? `${resp.rss_mb.toFixed(1)} MB` : "n/a";
  console.log(`Qwen3 LLM Daemon -> ${stateStr} (RSS: ${rssStr})`);
}

async function checkSystemdUnit(unit: string): Promise<string> {
  try {
    const proc = Bun.spawn(["systemctl", "--user", "is-active", unit], {
      stdout: "pipe",
      stderr: "ignore",
    });
    let timedOut = false;
    const timer = setTimeout(() => {
      timedOut = true;
      try {
        proc.kill();
      } catch {
        // ignore
      }
    }, 1500);
    try {
      const out = (await new Response(proc.stdout).text()).trim();
      await proc.exited;
      if (timedOut) return "timeout";
      return out || "inactive";
    } finally {
      clearTimeout(timer);
    }
  } catch {
    return "unavailable";
  }
}

function detectWaylandSocket(): string | null {
  const runtimeDir = getXdgRuntimeDir();
  if (process.env.WAYLAND_DISPLAY) {
    const wlDisplay = process.env.WAYLAND_DISPLAY.trim();
    const p = path.isAbsolute(wlDisplay) ? wlDisplay : path.join(runtimeDir, wlDisplay);
    if (existsSync(p)) return p;
  }
  if (existsSync(runtimeDir)) {
    try {
      const match = readdirSync(runtimeDir).find(
        (f) => /^wayland-\d+$/.test(f) && !f.endsWith(".lock")
      );
      if (match) return path.join(runtimeDir, match);
    } catch {
      // ignore
    }
  }
  return null;
}

async function cmdDoctor(): Promise<void> {
  console.log("=== Nexime Environment Doctor ===\n");
  let warnings = 0;

  const report = (ok: boolean, label: string, detail: string, optional = false) => {
    const tag = ok ? "[ OK ]" : optional ? "[WARN]" : "[MISS]";
    if (!ok) warnings++;
    console.log(`${tag} ${label.padEnd(26)} ${detail}`);
  };

  // 1. Bun runtime
  report(true, "Bun Runtime", `v${Bun.version} (${process.execPath})`);

  // 2. fcitx5 bridge addon
  const bridgePaths = ["/usr/lib/fcitx5/libnexime.so"];
  if (process.platform === "linux") {
    for (const entry of readdirSync("/usr/lib")) {
      if (entry.includes("-linux-gnu")) {
        bridgePaths.push(path.join("/usr/lib", entry, "fcitx5/libnexime.so"));
      }
    }
  }
  const bridgeSo = bridgePaths.find((file) => existsSync(file));
  const addonConf = "/usr/share/fcitx5/addon/nexime.conf";
  report(
    Boolean(bridgeSo) && existsSync(addonConf),
    "fcitx5 Bridge Addon",
    bridgeSo ? `${bridgeSo} installed` : "libnexime.so not installed",
    true
  );

  // 3. Wayland display socket
  const wlSock = detectWaylandSocket();
  report(
    Boolean(wlSock),
    "Wayland Display",
    wlSock ?? `No wayland-* socket found in ${getXdgRuntimeDir()}`,
    true
  );

  // 4. Dictionary & GGUF assets
  const assetChecks: Array<{ label: string; filePath: string; optional?: boolean }> = [
    { label: "SQLite Lexicon", filePath: getDefaultLexiconPath() },
    { label: "Typo Graph", filePath: getDefaultTypoGraphPath() },
    { label: "Single Chars Dict", filePath: getDefaultSingleCharsPath() },
    { label: "Custom Phrases", filePath: getDefaultCustomPhrasesPath(), optional: true },
    { label: "Rime Base Words DB", filePath: getDefaultBaseWordsPath(), optional: true },
    { label: "Qwen3 GGUF Model", filePath: getDefaultModelPath(), optional: true },
  ];

  for (const item of assetChecks) {
    const present = existsSync(item.filePath);
    let sizeInfo = "";
    if (present) {
      try {
        sizeInfo = ` (${formatBytes(statSync(item.filePath).size)})`;
      } catch {
        sizeInfo = "";
      }
    }
    report(present, item.label, `${item.filePath}${sizeInfo}`, item.optional ?? false);
  }

  // 5. User plugins dir
  const userPluginsDir = getUserPluginsDir();
  report(true, "User Plugins Dir", userPluginsDir);

  // 6. Systemd user units
  const units = [
    "nexime-core.service",
    "nexime-overlay.service",
    "qwen-pinyin-daemon.service",
  ];
  for (const u of units) {
    const state = await checkSystemdUnit(u);
    report(state === "active", `systemd:${u}`, state, true);
  }

  // 7. Live sockets & HTTP
  const neximeSock = getNeximeSocketPath();
  const coreStatus = await fetchJsonWithTimeout<CoreStatusResponse>(`${getCoreOrigin()}/api/status`);
  report(
    Boolean(coreStatus?.ok) && existsSync(neximeSock),
    "Live Nexime Core",
    coreStatus?.ok
      ? `${getCoreOrigin()} & ${neximeSock} (plugins=${coreStatus.pluginCount})`
      : "Not currently reachable",
    true
  );

  const qwenSock = getQwenSocketPath();
  const qwenStatus = await sendQwenOp(qwenSock, "status", 1500);
  report(
    Boolean(qwenStatus?.ok),
    "Live Qwen3 Daemon",
    qwenStatus?.ok
      ? `${qwenSock} (${qwenStatus.sleeping ? "hibernated" : "awake"}, ${qwenStatus.rss_mb?.toFixed(1)} MB RSS)`
      : `${qwenSock} not reachable`,
    true
  );

  console.log(
    warnings === 0
      ? "\nAll checks passed!"
      : `\nCompleted with ${warnings} warning(s)/missing optional component(s).`
  );
}

export async function bundlePortablePlugin(
  entryFile: string,
  explicitOutFile?: string
): Promise<{ outPath: string; code: string; bytes: number }> {
  const resolvedEntry = path.resolve(entryFile);
  if (!existsSync(resolvedEntry) || !statSync(resolvedEntry).isFile()) {
    throw new Error(`Plugin entry file not found: ${resolvedEntry}`);
  }

  const defaultOutName =
    path.basename(resolvedEntry).replace(/\.(?:ts|mts|js|mjs)$/i, "") + ".nexplugin.js";
  const resolvedOut = explicitOutFile
    ? path.resolve(explicitOutFile)
    : path.join(path.dirname(resolvedEntry), defaultOutName);

  const sdkIndexPath = path.resolve(import.meta.dir, "../../packages/sdk/src/index.ts");
  const virtualEntryNamespace = "nexime-portable-entry";

  const buildRes = await Bun.build({
    entrypoints: ["virtual:nexime-plugin-entry.ts"],
    target: "browser",
    format: "iife",
    minify: false,
    plugins: [
      {
        name: "nexime-portable-plugin-bundler",
        setup(build) {
          build.onResolve({ filter: /^virtual:nexime-plugin-entry\.ts$/ }, () => ({
            path: "entry.ts",
            namespace: virtualEntryNamespace,
          }));
          build.onLoad({ filter: /.*/, namespace: virtualEntryNamespace }, () => ({
            loader: "ts",
            resolveDir: path.dirname(resolvedEntry),
            contents: `
              const __g = globalThis as { __neximeRegisterPlugin?: (p: unknown) => void };
              const __origRegister = __g.__neximeRegisterPlugin;
              let __didRegister = false;
              __g.__neximeRegisterPlugin = (plugin: unknown) => {
                __didRegister = true;
                if (typeof __origRegister === "function") {
                  __origRegister(plugin);
                }
              };
              import * as __pluginMod from ${JSON.stringify(resolvedEntry)};
              if (__origRegister === undefined) {
                delete __g.__neximeRegisterPlugin;
              } else {
                __g.__neximeRegisterPlugin = __origRegister;
              }
              const __exported = (__pluginMod as { default?: unknown; plugin?: unknown }).default ??
                (__pluginMod as { plugin?: unknown }).plugin;
              if (!__didRegister && __exported && typeof __origRegister === "function") {
                __origRegister(__exported);
              }
            `,
          }));
          build.onResolve({ filter: /^@nexime\/sdk$/ }, () => ({
            path: sdkIndexPath,
          }));
        },
      },
    ],
  });

  if (!buildRes.success || buildRes.outputs.length === 0) {
    const logs = buildRes.logs.map((l) => l.message).join("\n");
    throw new Error(`Failed to bundle plugin ${resolvedEntry}:\n${logs}`);
  }

  const rawJs = await buildRes.outputs[0].text();
  const banner = `// Nexime Portable Cross-Platform Plugin Bundle (.nexplugin.js)\n// Targets: Linux Desktop | Windows Desktop | Android QuickJS/WebView\n`;
  const finalCode = banner + rawJs;

  mkdirSync(path.dirname(resolvedOut), { recursive: true });
  writeFileSync(resolvedOut, finalCode, "utf8");
  const bytes = Buffer.byteLength(finalCode, "utf8");
  return { outPath: resolvedOut, code: finalCode, bytes };
}

async function cmdPlugin(subArgs: string[]): Promise<void> {
  const action = subArgs[0] || "list";
  if (action === "bundle") {
    let entry: string | undefined;
    let outFile: string | undefined;
    for (let i = 1; i < subArgs.length; i++) {
      const arg = subArgs[i];
      if (arg === "-o" || arg === "--out" || arg === "--outfile") {
        outFile = subArgs[++i];
      } else if (!arg.startsWith("-") && !entry) {
        entry = arg;
      }
    }
    if (!entry) {
      console.error(
        "Usage: bun run cli plugin bundle <entry.ts> [-o <out.nexplugin.js>]"
      );
      process.exit(1);
    }
    const res = await bundlePortablePlugin(entry, outFile);
    console.log(
      `[nexime-cli] Bundled portable cross-platform plugin -> ${res.outPath} (${formatBytes(res.bytes)})`
    );
    return;
  }

  if (action === "list") {
    const resp = await fetchJsonWithTimeout<CorePluginsResponse>(
      `${getCoreOrigin()}/api/plugins`
    );
    if (!resp?.ok) {
      console.log(
        `Core daemon offline. User plugins directory: ${getUserPluginsDir()}`
      );
      return;
    }
    console.log(`Loaded Plugins (${resp.plugins.length}, platform=${resp.platform || "linux"}):`);
    for (const p of resp.plugins) {
      const state = p.enabled === false ? "[OFF]" : "[ON ]";
      const tag = p.origin === "user" ? "user" : "core";
      console.log(`  ${state} ${p.id.padEnd(14)} v${p.version.padEnd(6)} (${tag}) ${p.name}`);
    }
    return;
  }

  console.error(`[nexime-cli] Unknown plugin subcommand '${action}'. Use 'bundle' or 'list'.`);
  process.exit(1);
}

async function cmdSettings(noOpen = false): Promise<void> {
  const core = await fetchJsonWithTimeout<CoreStatusResponse>(`${getCoreOrigin()}/api/status`, 800);
  const origin = core?.httpOrigin || getCoreOrigin();
  const settingsUrl = `${origin.replace(/\/+$/, "")}/settings`;
  console.log(`Nexime Shared Cross-Platform Settings & Plugin Center:`);
  console.log(`  ${settingsUrl}`);

  if (noOpen) return;
  try {
    if (process.platform === "win32") {
      const p = Bun.spawn(["cmd", "/c", "start", "", settingsUrl], {
        stdout: "ignore",
        stderr: "ignore",
      });
      p.unref?.();
    } else if (process.platform === "darwin") {
      const p = Bun.spawn(["open", settingsUrl], { stdout: "ignore", stderr: "ignore" });
      p.unref?.();
    } else if (process.env.DISPLAY || process.env.WAYLAND_DISPLAY) {
      const p = Bun.spawn(["xdg-open", settingsUrl], { stdout: "ignore", stderr: "ignore" });
      p.unref?.();
    }
  } catch {
    // URL already printed to stdout
  }
}

function printUsage(): void {
  console.log(`Nexime CLI

Usage:
  bun run desktop/linux/nexime-cli.ts <command> [options]
  bun run cli <command>

Commands:
  status [--json]                         Show live Nexime Core, plugins, overlay, and Qwen3 LLM state
  schema [id]                             List schemas or switch active schema (microsoft|xiaohe|ziranma|sogou|moqi|quanpin|chiboard)
  settings [--no-open]                    Print and open the shared cross-platform Settings & Plugin Center (/settings)
  plugin list                             List built-in and user plugins with enabled status
  plugin bundle <entry.ts> [-o <out.js>]  Bundle a @nexime/sdk plugin into a zero-import portable .nexplugin.js
  sleep                                   Hibernate Qwen3 LLM daemon immediately to free RAM/VRAM
  wakeup                                  Warm up Qwen3 LLM daemon into memory
  doctor                                  Check Bun, fcitx5 libnexime.so, Wayland, dictionaries, GGUF, and systemd units
  help                                    Show this help message
`);
}

async function main(): Promise<void> {
  const args = process.argv.slice(2);
  const sub = args[0] || "help";

  switch (sub) {
    case "status":
      await cmdStatus(args.includes("--json"));
      break;
    case "schema":
      await cmdSchema(args[1]);
      break;
    case "settings":
      await cmdSettings(args.includes("--no-open") || args.includes("--print"));
      break;
    case "plugin":
    case "plugins":
      await cmdPlugin(args.slice(1));
      break;
    case "sleep":
      await cmdPower("sleep");
      break;
    case "wakeup":
    case "wake":
    case "warmup":
      await cmdPower("warmup");
      break;
    case "doctor":
      await cmdDoctor();
      break;
    case "help":
    case "-h":
    case "--help":
      printUsage();
      break;
    default:
      console.error(`[nexime-cli] Unknown command: ${sub}\n`);
      printUsage();
      process.exit(1);
  }
}

if (import.meta.main) {
  main().catch((err) => {
    console.error("[nexime-cli] Error:", err);
    process.exit(1);
  });
}
