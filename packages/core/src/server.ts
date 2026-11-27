import { chmodSync, existsSync, mkdirSync, statSync, unlinkSync } from "node:fs";
import net from "node:net";
import path from "node:path";
import type { Server, ServerWebSocket } from "bun";
import type { KeyInputEvent, RenderState } from "@nexime/sdk";
import { NeximePipeline, type StateUpdatePayload } from "./pipeline";
import { PluginHost } from "./plugin_host";
import { STICKERS_DIR } from "./plugins/stickers";

interface WsClientData {
  role: "overlay" | "playground" | "unknown";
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

const FALLBACK_PANEL_HTML = `<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<title>Nexime Panel</title>
<style>
  html, body { margin: 0; padding: 0; background: transparent; overflow: hidden; font-family: system-ui, -apple-system, sans-serif; user-select: none; }
  #root { display: inline-block; padding: 6px; }
  .bar { background: rgba(15, 23, 42, 0.92); color: #f8fafc; border: 1px solid rgba(99, 102, 241, 0.45); border-radius: 14px; padding: 10px 14px; box-shadow: 0 12px 32px rgba(0,0,0,0.38); min-width: 240px; }
  .pre { font-size: 13px; color: #a5b4fc; margin-bottom: 6px; font-weight: 600; }
  .cands { display: flex; gap: 10px; flex-wrap: wrap; align-items: center; }
  .cand { padding: 4px 10px; border-radius: 8px; cursor: pointer; font-size: 15px; display: flex; align-items: center; gap: 6px; }
  .cand.active { background: rgba(99, 102, 241, 0.35); color: #fff; font-weight: 700; }
  .preview { margin-top: 8px; }
</style>
</head>
<body>
<div id="root"></div>
<script>
  const root = document.getElementById("root");
  const params = new URLSearchParams(location.search);
  const role = params.get("role") || "overlay";
  const ws = new WebSocket((location.protocol === "https:" ? "wss://" : "ws://") + location.host + "/ws?role=" + role);
  ws.onopen = () => ws.send(JSON.stringify({ type: "hello", role }));
  ws.onmessage = (ev) => {
    let msg;
    try {
      msg = JSON.parse(ev.data);
    } catch {
      return;
    }
    if (!msg || msg.type !== "render" || !msg.state) return;
    const st = msg.state;
    if (!st.visible) {
      root.innerHTML = "";
      document.title = "NEXIME:" + JSON.stringify({ visible: false, x: st.anchor.x, y: st.anchor.y, w: 1, h: 1 });
      return;
    }
    const candsHtml = st.candidates.map((c, i) =>
      '<div class="cand ' + (i === st.cursorInPage ? 'active' : '') + '" data-idx="' + i + '">' +
      '<span>' + (i + 1) + '. ' + (c.displayText || c.text) + '</span></div>'
    ).join("");
    const activeCand = st.candidates[st.cursorInPage] || st.candidates.find(c => c.rich && c.rich.pinned);
    const previewHtml = activeCand && activeCand.rich && activeCand.rich.html ? '<div class="preview">' + activeCand.rich.html + '</div>' : '';
    root.innerHTML = '<div class="bar"><div class="pre">' + (st.auxUp || st.preedit) + '</div><div class="cands">' + candsHtml + '</div>' + previewHtml + '</div>';
    requestAnimationFrame(() => {
      const rect = root.getBoundingClientRect();
      const w = Math.max(200, Math.ceil(rect.width));
      const h = Math.max(48, Math.ceil(rect.height));
      const x = Math.max(0, Math.min((st.anchor.screenW || 1920) - w, Math.round(st.anchor.x)));
      const y = Math.max(0, Math.min((st.anchor.screenH || 1080) - h, Math.round(st.anchor.y + (st.anchor.cursorH || 24) + 6)));
      document.title = "NEXIME:" + JSON.stringify({ visible: true, x, y, w, h });
    });
  };
  root.addEventListener("click", (e) => {
    const commitBtn = e.target.closest("[data-nexime-commit]");
    if (commitBtn) {
      ws.send(JSON.stringify({ type: "direct_commit", ic: "default", text: commitBtn.getAttribute("data-nexime-commit") }));
      return;
    }
    const candEl = e.target.closest("[data-idx]");
    if (candEl) {
      ws.send(JSON.stringify({ type: "select_on_page", ic: "default", index: Number(candEl.getAttribute("data-idx")) }));
    }
  });
</script>
</body>
</html>`;

const FALLBACK_PLAYGROUND_HTML = `<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<title>Nexime Playground</title>
<style>
  body { background: #0f172a; color: #f8fafc; font-family: system-ui, sans-serif; padding: 32px; max-width: 900px; margin: 0 auto; }
  input { width: 100%; padding: 12px 16px; border-radius: 10px; border: 1px solid #475569; background: #1e293b; color: #fff; font-size: 16px; }
  pre { background: #1e293b; padding: 16px; border-radius: 12px; overflow: auto; font-size: 12px; }
</style>
</head>
<body>
  <h2>Nexime Core Playground (Fallback UI)</h2>
  <input id="inp" placeholder="输入拼音或命令，例如 xiangfengzhinai, /calc 1024*768, /bqb, /color #4f46e5, /sys" />
  <div id="preview" style="margin-top:16px;"></div>
  <pre id="state"></pre>
  <script>
    const inp = document.getElementById("inp");
    const stateEl = document.getElementById("state");
    const prevEl = document.getElementById("preview");
    const ws = new WebSocket((location.protocol === "https:" ? "wss://" : "ws://") + location.host + "/ws?role=playground");
    ws.onopen = () => ws.send(JSON.stringify({ type: "hello", role: "playground" }));
    ws.onmessage = (e) => {
      let msg;
      try {
        msg = JSON.parse(e.data);
      } catch {
        return;
      }
      if (msg && msg.type === "render" && msg.state) {
        stateEl.textContent = JSON.stringify(msg.state, null, 2);
        const c = msg.state.candidates?.[0];
        prevEl.innerHTML = c?.rich?.html || "";
      }
    };
    inp.addEventListener("input", () => {
      fetch("/api/simulate", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ input: inp.value, ctx: "芳文社" }) });
    });
  </script>
</body>
</html>`;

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
      options?.panelDistDir || path.resolve(import.meta.dir, "../../../panel-ui/dist");
    this.pipeline = options?.pipeline ?? new NeximePipeline();

    this.pipeline.getOverlayCount = () => this.getOverlayClientCount();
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
      if (type === "key_event") {
        const reply = this.pipeline.handleKeyEvent(
          msg as unknown as KeyInputEvent & { forceClassicUI?: boolean }
        );
        this.safeWriteUnix(sock, reply);
        return;
      }

      if (type === "reset") {
        const ack = this.pipeline.handleReset(
          String(msg.ic || "default"),
          msg.reason ? String(msg.reason) : undefined
        );
        this.safeWriteUnix(sock, ack);
        return;
      }

      if (type === "select_candidate") {
        const reply = this.pipeline.handleSelectCandidateClassic(
          String(msg.ic || "default"),
          Number(msg.globalIndex ?? 0)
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
        const target = this.getSessionForRole(role);
        const rs = target.toRenderState(this.pipeline.hyprland.resolveSync(target.lastCursor));
        ws.send(JSON.stringify({ type: "render", state: rs }));
        return;
      }

      const fallbackIc =
        ws.data.role === "playground"
          ? "playground"
          : this.getSessionForRole("overlay").ic;
      const ic = msg.ic ? String(msg.ic) : fallbackIc;

      if (type === "select_on_page") {
        await this.pipeline.handleWebSelectOnPage(ic, Number(msg.index ?? 0));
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

      if (pathname === "/api/plugins" && req.method === "GET") {
        return Response.json(
          {
            ok: true,
            totalHotReloads: this.pipeline.pluginHost.totalHotReloads,
            plugins: this.pipeline.pluginHost.getDiagnostics(),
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

      // 4. Dynamic Panel & Playground HTML (reads from panel-ui/dist on disk dynamically!)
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

      // 5. Static UI bundles (/ui/*, /assets/*, or any built file in panel-ui/dist)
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
