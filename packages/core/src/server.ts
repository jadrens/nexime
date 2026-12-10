import { chmodSync, existsSync, mkdirSync, statSync, unlinkSync } from "node:fs";
import net from "node:net";
import path from "node:path";
import type { Server, ServerWebSocket } from "bun";
import type { RenderState } from "@nexime/sdk";
import { NeximePipeline, type StateUpdatePayload } from "./pipeline";
import { PluginHost } from "./plugin_host";
import { STICKERS_DIR } from "./plugins/stickers";
import {
  FALLBACK_PANEL_HTML,
  FALLBACK_PLAYGROUND_HTML,
  tryHandleSettingsAndPluginsRoute,
} from "./server_settings_api";

interface WsClientData {
  role: "overlay" | "playground" | "unknown";
  placement?: { ic: string; above: boolean };
}

const MIME_BY_EXT: Record<string, string> = {
  ".html": "text/html; charset=utf-8",
  ".js": "application/javascript; charset=utf-8",
  ".mjs": "application/javascript; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".json": "application/json; charset=utf-8",
  ".svg": "image/svg+xml",
  ".png": "image/png",
  ".jpg": "image/jpeg",
  ".jpeg": "image/jpeg",
  ".gif": "image/gif",
  ".webp": "image/webp",
  ".woff2": "font/woff2",
  ".woff": "font/woff",
  ".ttf": "font/ttf",
  ".ico": "image/x-icon",
};

const CORS_HEADERS: Record<string, string> = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
  "Access-Control-Allow-Headers": "Content-Type",
};

function getMimeType(filePath: string): string {
  const ext = path.extname(filePath).toLowerCase();
  return MIME_BY_EXT[ext] || "application/octet-stream";
}

const MAX_UNIX_BUFFER_CHARS = 1_048_576;

function safeResolveUnder(rootDir: string, relPath: string): string | null {
  let decoded: string;
  try {
    decoded = decodeURIComponent(relPath).replace(/^\/+/, "");
  } catch {
    return null;
  }
  if (!decoded || decoded.includes("\0")) {
    return null;
  }
  const resolvedRoot = path.resolve(rootDir);
  const full = path.resolve(resolvedRoot, decoded);
  if (full !== resolvedRoot && !full.startsWith(resolvedRoot + path.sep)) {
    return null;
  }
  return full;
}

function isExistingRegularFile(filePath: string | null): filePath is string {
  if (!filePath) return false;
  try {
    return existsSync(filePath) && statSync(filePath).isFile();
  } catch {
    return false;
  }
}

export interface NeximeServerOptions {
  unixSocketPath?: string;
  host?: string;
  port?: number;
  pipeline?: NeximePipeline;
  panelDistDir?: string;
}

export class NeximeServer {
  readonly unixSocketPath: string;
  readonly host: string;
  public port: number;
  readonly pipeline: NeximePipeline;
  readonly panelDistDir: string;
  readonly startedAt = Date.now();

  private unixServer: net.Server | null = null;
  private unixClients = new Set<net.Socket>();
  private httpServer: Server<WsClientData> | null = null;
  private eventSubscribers = new Set<net.Socket>();
  private wsClients = new Set<ServerWebSocket<WsClientData>>();

  constructor(options?: NeximeServerOptions) {
    const xdg = process.env.XDG_RUNTIME_DIR;
    const uid = process.getuid?.() ?? 1000;
    this.unixSocketPath =
      options?.unixSocketPath ||
      process.env.NEXIME_SOCK ||
      (xdg ? path.join(xdg, "nexime.sock") : `/tmp/nexime-${uid}.sock`);
    this.host = options?.host || process.env.NEXIME_HOST || "127.0.0.1";
    const parsedEnvPort =
      process.env.NEXIME_PORT !== undefined && process.env.NEXIME_PORT.trim() !== ""
        ? Number(process.env.NEXIME_PORT)
        : NaN;
    this.port =
      options?.port ??
      (Number.isInteger(parsedEnvPort) && parsedEnvPort >= 0 && parsedEnvPort <= 65535
        ? parsedEnvPort
        : 18990);
    this.panelDistDir =
      options?.panelDistDir || path.resolve(import.meta.dir, "../../../desktop/panel-ui/dist");
    this.pipeline = options?.pipeline ?? new NeximePipeline();

    this.pipeline.getOverlayCount = () => this.getOverlayClientCount();
    this.pipeline.isOverlayAbove = (ic) => {
      for (const ws of this.wsClients) {
        if (ws.data.role === "overlay" && ws.data.placement?.ic === ic && ws.data.placement.above) {
          return true;
        }
      }
      return false;
    };
    this.pipeline.onRenderBroadcast = (rs) => this.broadcastWsRender(rs);
    this.pipeline.onAsyncStateUpdate = (su, _rs) => {
      if (su.ic === "playground") return;
      this.pushUnixEvent(su);
    };
    this.pipeline.onExternalCommit = (ic, text) => {
      if (ic === "playground") return;
      this.pushUnixEvent({ type: "commit", ic, text });
    };

    // Re-evaluate active session if a plugin hot-reloads while user is composing
    this.pipeline.pluginHost.onReloadCallback = () => {
      const active = this.pipeline.sessions.getActive();
      if (active.rawInput.length > 0) {
        this.pipeline.simulateInput({
          ic: active.ic,
          input: active.rawInput,
          ctx: active.hasSurrounding ? active.lastSurroundingCtx : undefined,
        });
      } else {
        this.pipeline.broadcastSessionRender(active);
      }
    };
  }

  getOverlayClientCount(): number {
    let count = 0;
    for (const ws of this.wsClients) {
      if (ws.data.role === "overlay") count++;
    }
    return count;
  }

  getPlaygroundClientCount(): number {
    let count = 0;
    for (const ws of this.wsClients) {
      if (ws.data.role === "playground") count++;
    }
    return count;
  }

  private getSessionForRole(role: WsClientData["role"]) {
    if (role === "overlay") {
      const all = this.pipeline.sessions.all();
      for (let i = all.length - 1; i >= 0; i--) {
        if (all[i].ic !== "playground") {
          return all[i];
        }
      }
      return this.pipeline.sessions.getOrCreate("default");
    }
    return this.pipeline.sessions.getActive();
  }

  async start(): Promise<void> {
    // 1. Start HTTP + WebSocket Server first so port is known for NEXIME_PUBLIC_ORIGIN
    const self = this;
    this.httpServer = Bun.serve<WsClientData>({
      hostname: this.host,
      port: this.port,
      fetch(req, server) {
        return self.handleHttp(req, server);
      },
      websocket: {
        open(ws) {
          self.wsClients.add(ws);
          try {
            const target = self.getSessionForRole(ws.data.role);
            const rs = target.toRenderState(self.pipeline.hyprland.resolveSync(target.lastCursor));
            ws.send(JSON.stringify({ type: "render", state: rs }));
          } catch {
            // ignore closed socket race
          }
        },
        message(ws, message) {
          const text =
            typeof message === "string" ? message : Buffer.from(message).toString("utf8");
          void self.handleWsMessage(ws, text);
        },
        close(ws) {
          self.wsClients.delete(ws);
        },
      },
    });

    this.port = this.httpServer.port ?? this.port;
    process.env.NEXIME_PUBLIC_ORIGIN = `http://${this.host}:${this.port}`;

    // 2. Initialize plugins & pre-warm SQLite lexicon B-tree root pages
    await this.pipeline.pluginHost.init();
    this.pipeline.lexicon.warmup();

    // 3. Start Unix Socket Server
    await this.startUnixSocket();
  }

  private startUnixSocket(): Promise<void> {
    mkdirSync(path.dirname(this.unixSocketPath), { recursive: true });
    if (existsSync(this.unixSocketPath)) {
      try {
        unlinkSync(this.unixSocketPath);
      } catch {
        // ignore
      }
    }

    return new Promise((resolve, reject) => {
      const srv = net.createServer((sock) => {
        this.unixClients.add(sock);
        sock.once("close", () => this.unixClients.delete(sock));
        this.handleUnixConnection(sock);
      });
      srv.once("error", reject);
      srv.listen(this.unixSocketPath, () => {
        try {
          chmodSync(this.unixSocketPath, 0o600);
        } catch {
          // ignore
        }
        this.unixServer = srv;
        resolve();
      });
    });
  }

  private handleUnixConnection(sock: net.Socket): void {
    let buf = "";
    sock.setNoDelay?.(true);
    sock.setEncoding("utf8");

    sock.on("data", (chunk: string | Buffer) => {
      buf += typeof chunk === "string" ? chunk : chunk.toString("utf8");
      if (buf.length > MAX_UNIX_BUFFER_CHARS) {
        this.safeWriteUnix(sock, { type: "error", error: "frame_too_large" });
        this.eventSubscribers.delete(sock);
        sock.destroy();
        return;
      }
      let nl = buf.indexOf("\n");
      while (nl !== -1) {
        const line = buf.slice(0, nl).trim();
        buf = buf.slice(nl + 1);
        if (line.length > 0) {
          this.processUnixLine(sock, line);
        }
        nl = buf.indexOf("\n");
      }
    });

    const cleanup = () => {
      this.eventSubscribers.delete(sock);
    };
    sock.on("close", cleanup);
    sock.on("error", cleanup);
  }

  private processUnixLine(sock: net.Socket, line: string): void {
    let parsed: unknown;
    try {
      parsed = JSON.parse(line);
    } catch {
      this.safeWriteUnix(sock, { type: "error", error: "invalid_json" });
      return;
    }

    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      this.safeWriteUnix(sock, { type: "error", error: "invalid_json_object" });
      return;
    }

    const msg = parsed as Record<string, unknown>;
    const type = msg.type;

    try {
      if (type === "get_fcitx_settings") {
        this.safeWriteUnix(sock, {
          type: "fcitx_settings_snapshot", fcitxSettings: this.pipeline.getFcitxSettings(),
        });
        return;
      }
      if (msg.fcitxSettings !== undefined || type === "fcitx_settings") {
        this.pipeline.applyFcitxSettings(msg.fcitxSettings);
        if (type === "fcitx_settings") {
          this.safeWriteUnix(sock, { type: "fcitx_settings_ack" });
          return;
        }
      }
      if (type === "key_event") {
        const reply = this.pipeline.handleKeyEvent(
          msg as unknown as Parameters<NeximePipeline["handleKeyEvent"]>[0]
        );
        this.safeWriteUnix(sock, reply);
        return;
      }

      if (type === "reset") {
        const ack = this.pipeline.handleReset(
          String(msg.ic || "default"),
          msg.reason ? String(msg.reason) : undefined,
          typeof msg.seq === "number" ? msg.seq : undefined
        );
        this.safeWriteUnix(sock, ack);
        return;
      }

      if (type === "select_candidate") {
        const reply = this.pipeline.handleSelectCandidateClassic(
          String(msg.ic || "default"),
          Number(msg.globalIndex ?? 0),
          typeof msg.asyncId === "string" ? msg.asyncId : undefined
        );
        this.safeWriteUnix(sock, reply);
        return;
      }

      if (type === "subscribe_events") {
        this.eventSubscribers.add(sock);
        this.safeWriteUnix(sock, { type: "subscribed" });
        return;
      }

      if (type === "ping") {
        this.safeWriteUnix(sock, { type: "pong", ok: true });
        return;
      }

      this.safeWriteUnix(sock, { type: "error", error: "unknown_message_type" });
    } catch (err) {
      this.safeWriteUnix(sock, {
        type: "error",
        error: err instanceof Error ? err.message : String(err),
      });
    }
  }

  private safeWriteUnix(sock: net.Socket, payload: unknown): void {
    if (sock.destroyed || !sock.writable) return;
    try {
      sock.write(JSON.stringify(payload) + "\n");
    } catch {
      this.eventSubscribers.delete(sock);
    }
  }

  private pushUnixEvent(
    payload: StateUpdatePayload | { type: "commit"; ic: string; text: string }
  ): void {
    const serialized = JSON.stringify(payload) + "\n";
    for (const sub of this.eventSubscribers) {
      if (sub.destroyed || !sub.writable) {
        this.eventSubscribers.delete(sub);
        continue;
      }
      try {
        sub.write(serialized);
      } catch {
        this.eventSubscribers.delete(sub);
      }
    }
  }

  private broadcastWsRender(state: RenderState): void {
    if (this.wsClients.size === 0) return;
    const isPlaygroundIc = state.ic === "playground";
    const msg = JSON.stringify({ type: "render", state });
    for (const ws of this.wsClients) {
      if (isPlaygroundIc && ws.data.role === "overlay") {
        continue;
      }
      try {
        ws.send(msg);
      } catch {
        this.wsClients.delete(ws);
      }
    }
  }

  private async handleWsMessage(
    ws: ServerWebSocket<WsClientData>,
    raw: string
  ): Promise<void> {
    let parsed: unknown;
    try {
      parsed = JSON.parse(raw);
    } catch {
      return;
    }

    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      return;
    }

    const msg = parsed as Record<string, unknown>;
    const type = msg.type;

    try {
      if (type === "hello") {
        const role = msg.role === "overlay" ? "overlay" : "playground";
        ws.data.role = role;
        ws.data.placement = undefined;
        const target = this.getSessionForRole(role);
        const rs = target.toRenderState(this.pipeline.hyprland.resolveSync(target.lastCursor));
        ws.send(JSON.stringify({ type: "render", state: rs }));
        return;
      }

      if (type === "overlay_placement") {
        if (ws.data.role === "overlay" && typeof msg.ic === "string" && msg.ic !== "playground" &&
            typeof msg.above === "boolean") {
          ws.data.placement = { ic: msg.ic, above: msg.above };
        }
        return;
      }

      const fallbackIc =
        ws.data.role === "playground"
          ? "playground"
          : this.getSessionForRole("overlay").ic;
      const ic = msg.ic ? String(msg.ic) : fallbackIc;

      if (type === "select_on_page") {
        await this.pipeline.handleWebSelectOnPage(ic, Number(msg.index ?? 0),
          typeof msg.asyncId === "string" ? msg.asyncId : undefined);
        return;
      }

      if (type === "page") {
        this.pipeline.handleWebPage(ic, Number(msg.delta ?? 1));
        return;
      }

      if (type === "direct_commit") {
        this.pipeline.handleWebDirectCommit(ic, String(msg.text ?? ""));
        return;
      }

      if (type === "plugin_action") {
        const safePayload =
          msg.payload && typeof msg.payload === "object" && !Array.isArray(msg.payload)
            ? (msg.payload as Record<string, unknown>)
            : {};
        await this.pipeline.handleWebPluginAction(
          ic,
          String(msg.pluginId ?? ""),
          String(msg.actionId ?? ""),
          safePayload
        );
      }
    } catch (err) {
      console.error("[NeximeServer] WebSocket message handler error:", err);
    }
  }

  private async handleHttp(
    req: Request,
    server: Server<WsClientData>
  ): Promise<Response> {
    try {
      if (req.method === "OPTIONS") {
        return new Response(null, { status: 204, headers: CORS_HEADERS });
      }

      const url = new URL(req.url);
      const pathname = url.pathname;

      // 1. WebSocket upgrade
      if (pathname === "/ws") {
        const qRole = url.searchParams.get("role");
        const role: WsClientData["role"] =
          qRole === "overlay" ? "overlay" : qRole === "playground" ? "playground" : "unknown";
        const upgraded = server.upgrade(req, { data: { role } });
        if (upgraded) return undefined as unknown as Response;
        return new Response("WebSocket upgrade failed", { status: 400, headers: CORS_HEADERS });
      }

      // 1.5. Shared Cross-Platform Settings & Plugin Center routes (/settings, /api/settings, /api/plugins/*)
      const settingsResp = await tryHandleSettingsAndPluginsRoute({
        req,
        pathname,
        pipeline: this.pipeline,
        panelDistDir: this.panelDistDir,
        corsHeaders: CORS_HEADERS,
      });
      if (settingsResp) {
        return settingsResp;
      }

      // 2. JSON APIs
      if (pathname === "/api/status" && req.method === "GET") {
        const active = this.pipeline.sessions.getActive();
        const rs = active.toRenderState(this.pipeline.hyprland.resolveSync(active.lastCursor));
        return Response.json(
          {
            ok: true,
            pid: process.pid,
            uptimeSec: Math.round((Date.now() - this.startedAt) / 1000),
            unixSocket: this.unixSocketPath,
            httpOrigin: `http://${this.host}:${this.port}`,
            overlayClients: this.getOverlayClientCount(),
            playgroundClients: this.getPlaygroundClientCount(),
            activeIc: active.ic,
            defaultSchemaId: this.pipeline.sessions.defaultSchemaId,
            typoTolerant: this.pipeline.sessions.defaultTypoTolerant,
            lexiconReady: this.pipeline.lexicon.isReady(),
            qwenSocket: this.pipeline.qwenDaemon.getSocketPath(),
            qwenSocketPresent: this.pipeline.qwenDaemon.isSocketPresent(),
            pluginCount: this.pipeline.pluginHost.getDiagnostics().length,
            totalHotReloads: this.pipeline.pluginHost.totalHotReloads,
            state: rs,
          },
          { headers: CORS_HEADERS }
        );
      }

      if (pathname === "/api/simulate" && req.method === "POST") {
        try {
          const rawBody: unknown = await req.json();
          if (!rawBody || typeof rawBody !== "object" || Array.isArray(rawBody)) {
            return Response.json(
              { ok: false, error: "Expected JSON object body" },
              { status: 400, headers: CORS_HEADERS }
            );
          }
          const body = rawBody as Record<string, unknown>;
          const ic = body.ic ? String(body.ic) : "playground";
          if (body.reset) {
            this.pipeline.handleReset(ic, "simulate_reset");
            const s = this.pipeline.sessions.getOrCreate(ic);
            return Response.json(
              {
                ok: true,
                state: s.toRenderState(this.pipeline.hyprland.resolveSync(s.lastCursor)),
              },
              { headers: CORS_HEADERS }
            );
          }

          let state = this.pipeline.simulateInput({
            ic,
            key: typeof body.key === "string" ? body.key : undefined,
            sym: typeof body.sym === "number" ? body.sym : undefined,
            states: typeof body.states === "number" ? body.states : undefined,
            input: typeof body.input === "string" ? body.input : undefined,
            ctx: typeof body.ctx === "string" ? body.ctx : undefined,
            schemaId: typeof body.schemaId === "string" ? body.schemaId : undefined,
          });

          if (body.waitAsync) {
            const s = this.pipeline.sessions.getOrCreate(ic);
            const deadline = Date.now() + 1300;
            while (s.phase === "sync" && Date.now() < deadline) {
              await Bun.sleep(15);
            }
            state = s.toRenderState(this.pipeline.hyprland.resolveSync(s.lastCursor));
          }

          return Response.json({ ok: true, state }, { headers: CORS_HEADERS });
        } catch (err) {
          return Response.json(
            { ok: false, error: err instanceof Error ? err.message : String(err) },
            { status: 400, headers: CORS_HEADERS }
          );
        }
      }

      // 3. Stickers static files (/stickers/*)
      if (pathname.startsWith("/stickers/")) {
        const rel = pathname.slice("/stickers/".length);
        const filePath = safeResolveUnder(STICKERS_DIR, rel);
        if (isExistingRegularFile(filePath)) {
          return new Response(Bun.file(filePath), {
            headers: {
              ...CORS_HEADERS,
              "Content-Type": getMimeType(filePath),
              "Cache-Control": "public, max-age=300",
            },
          });
        }
        return new Response("Sticker not found", { status: 404, headers: CORS_HEADERS });
      }

      // 4. Dynamic Panel & Playground HTML (reads from desktop/panel-ui/dist on disk dynamically!)
      const noCacheHeaders = {
        ...CORS_HEADERS,
        "Cache-Control": "no-store, no-cache, must-revalidate",
      };
      if (pathname === "/panel" || pathname === "/panel.html") {
        const diskPath = path.join(this.panelDistDir, "panel.html");
        if (isExistingRegularFile(diskPath)) {
          return new Response(Bun.file(diskPath), {
            headers: { ...noCacheHeaders, "Content-Type": "text/html; charset=utf-8" },
          });
        }
        return new Response(FALLBACK_PANEL_HTML, {
          headers: { ...noCacheHeaders, "Content-Type": "text/html; charset=utf-8" },
        });
      }

      if (pathname === "/" || pathname === "/playground" || pathname === "/playground.html") {
        const pgPath = path.join(this.panelDistDir, "playground.html");
        const idxPath = path.join(this.panelDistDir, "index.html");
        const chosen = isExistingRegularFile(pgPath)
          ? pgPath
          : isExistingRegularFile(idxPath)
            ? idxPath
            : null;
        if (chosen) {
          return new Response(Bun.file(chosen), {
            headers: { ...noCacheHeaders, "Content-Type": "text/html; charset=utf-8" },
          });
        }
        return new Response(FALLBACK_PLAYGROUND_HTML, {
          headers: { ...noCacheHeaders, "Content-Type": "text/html; charset=utf-8" },
        });
      }

      // 5. Static UI bundles (/ui/*, /assets/*, or any built file in desktop/panel-ui/dist)
      const strippedRel = pathname.startsWith("/ui/")
        ? pathname.slice("/ui/".length)
        : pathname.slice(1);
      const distCandidate = safeResolveUnder(this.panelDistDir, strippedRel);
      if (isExistingRegularFile(distCandidate)) {
        return new Response(Bun.file(distCandidate), {
          headers: {
            ...noCacheHeaders,
            "Content-Type": getMimeType(distCandidate),
          },
        });
      }

      return new Response("Not Found", { status: 404, headers: CORS_HEADERS });
    } catch (err) {
      return Response.json(
        { ok: false, error: err instanceof Error ? err.message : String(err) },
        { status: 500, headers: CORS_HEADERS }
      );
    }
  }

  async stop(): Promise<void> {
    for (const sub of this.eventSubscribers) {
      sub.destroy();
    }
    this.eventSubscribers.clear();
    for (const sock of this.unixClients) {
      sock.destroy();
    }
    this.unixClients.clear();

    if (this.unixServer) {
      await new Promise<void>((resolve) => this.unixServer!.close(() => resolve()));
      this.unixServer = null;
    }
    if (existsSync(this.unixSocketPath)) {
      try {
        unlinkSync(this.unixSocketPath);
      } catch {
        // ignore
      }
    }

    if (this.httpServer) {
      this.httpServer.stop(true);
      this.httpServer = null;
    }

    this.pipeline.qwenDaemon.close();
    this.pipeline.pluginHost.close();
    this.pipeline.userDict.close();
    this.pipeline.lexicon.close();
  }
}

export { PluginHost };
