#!/usr/bin/env bun
import { existsSync, readdirSync, statSync } from "node:fs";
import net from "node:net";
import path from "node:path";
import { getConfigPath, loadUserConfig, saveUserConfig } from "../packages/core/src/config";
import {
  getDefaultBaseWordsPath,
  getDefaultCustomPhrasesPath,
  getDefaultLexiconPath,
  getDefaultModelPath,
  getDefaultSingleCharsPath,
  getDefaultTypoGraphPath,
  getUserPluginsDir,
  getXdgRuntimeDir,
} from "../packages/core/src/paths";
import { SCHEMAS, type SchemaId } from "../packages/core/src/schemas";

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
  totalHotReloads: number;
  plugins: Array<{
    id: string;
    name: string;
    version: string;
    origin: "builtin" | "user";
    reloadCount: number;
    error?: string;
  }>;
}

function getCoreOrigin(): string {
  return process.env.NEXIME_PUBLIC_ORIGIN || "http://127.0.0.1:18990";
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
    if (!resp.ok) return null;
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
    if (!existsSync(socketPath)) {
      resolve(null);
      return;
    }

    let done = false;
    let buf = "";
    const sock = net.createConnection(socketPath);

    const finish = (val: QwenSockResponse | null) => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      sock.destroy();
      resolve(val);
    };

    const timer = setTimeout(() => finish(null), timeoutMs);

    sock.once("connect", () => {
      sock.write(JSON.stringify({ op }) + "\n");
    });

    sock.on("data", (chunk) => {
      buf += chunk.toString("utf8");
      const nl = buf.indexOf("\n");
      if (nl !== -1) {
        try {
          finish(JSON.parse(buf.slice(0, nl).trim()) as QwenSockResponse);
        } catch {
          finish(null);
        }
      }
    });

    sock.once("error", () => finish(null));
    sock.once("close", () => finish(null));
  });
}

async function sendWsSchemaUpdate(origin: string, schemaId: string): Promise<boolean> {
  const wsUrl = origin.replace(/^http/, "ws") + "/ws?role=playground";
  return new Promise((resolve) => {
    let settled = false;
    const finish = (ok: boolean) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      try {
        ws.close();
      } catch {
        // ignore
      }
      resolve(ok);
    };

    const timer = setTimeout(() => finish(false), 1500);
    let ws: WebSocket;
    try {
      ws = new WebSocket(wsUrl);
    } catch {
      clearTimeout(timer);
      resolve(false);
      return;
    }

    ws.onopen = () => {
      ws.send(
        JSON.stringify({
          type: "plugin_action",
          ic: "default",
          pluginId: "schema_cmd",
          actionId: "set_schema",
          payload: { schemaId },
        })
      );
      setTimeout(() => finish(true), 80);
    };
    ws.onerror = () => finish(false);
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
  const sockPath = getQwenSocketPath();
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
    const out = (await new Response(proc.stdout).text()).trim();
    await proc.exited;
    return out || "inactive";
  } catch {
    return "unavailable";
  }
}

function detectWaylandSocket(): string | null {
  const runtimeDir = getXdgRuntimeDir();
  if (process.env.WAYLAND_DISPLAY) {
    const p = path.join(runtimeDir, process.env.WAYLAND_DISPLAY);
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
  const bridgeSo = "/usr/lib/fcitx5/libnexime.so";
  const addonConf = "/usr/share/fcitx5/addon/nexime.conf";
  report(
    existsSync(bridgeSo) && existsSync(addonConf),
    "fcitx5 Bridge Addon",
    existsSync(bridgeSo) ? `${bridgeSo} installed` : `${bridgeSo} not installed (run scripts/install.sh)`,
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
    const sizeInfo = present ? ` (${formatBytes(statSync(item.filePath).size)})` : "";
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

function printUsage(): void {
  console.log(`Nexime CLI

Usage:
  bun run scripts/nexime-cli.ts <command> [options]
  bun run cli <command>

Commands:
  status [--json]          Show live Nexime Core, plugins, overlay, and Qwen3 LLM RSS/sleep state
  schema [id]              List schemas or switch active schema (microsoft|xiaohe|ziranma|sogou|moqi|quanpin)
  sleep                    Hibernate Qwen3 LLM daemon immediately to free RAM/VRAM
  wakeup                   Warm up Qwen3 LLM daemon into memory
  doctor                   Check Bun, fcitx5 libnexime.so, Wayland, dictionaries, GGUF, and systemd units
  help                     Show this help message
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
