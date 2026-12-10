import { existsSync, statSync } from "node:fs";
import path from "node:path";
import type { LayoutMode } from "@nexime/sdk";
import { CLOUD_PINYIN_PROVIDERS, type CloudPinyinConfig, type CloudPinyinProvider } from "./cloud_pinyin";
import { normalizeLayoutMode, normalizeOutputScript, normalizePageSize } from "./config";
import type { NeximePipeline } from "./pipeline";
import { getRuntimePlatform } from "./plugin_host";
import { hasSchema, SCHEMAS } from "./schemas";

const VALID_LAYOUT_SET = new Set<LayoutMode>(["horizontal", "vertical", "grid"]);

function isRegularFile(filePath: string | null): filePath is string {
  if (!filePath) return false;
  try {
    return existsSync(filePath) && statSync(filePath).isFile();
  } catch {
    return false;
  }
}

export const FALLBACK_PANEL_HTML = `<!doctype html>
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
    try { msg = JSON.parse(ev.data); } catch { return; }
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

export const FALLBACK_PLAYGROUND_HTML = `<!doctype html>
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
  <input id="inp" placeholder="输入拼音或命令，例如 xiangfengzhinai, /calc 1024*768, /bqb, /settings" />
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
      try { msg = JSON.parse(e.data); } catch { return; }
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

export const FALLBACK_SETTINGS_HTML = `<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0" />
<title>Nexime 跨平台设置与插件中心</title>
<style>
  body { background: #0f172a; color: #f8fafc; font-family: system-ui, sans-serif; padding: 24px; max-width: 880px; margin: 0 auto; }
  .card { background: #1e293b; border: 1px solid #334155; border-radius: 14px; padding: 18px; margin-bottom: 16px; }
  button, select { background: #3b82f6; color: #fff; border: none; border-radius: 8px; padding: 8px 14px; cursor: pointer; }
  pre { background: #0b1120; padding: 12px; border-radius: 10px; overflow: auto; font-size: 12px; }
</style>
</head>
<body>
  <h2>Nexime 跨平台设置与插件中心 (Fallback UI)</h2>
  <p>请运行 <code>bun run build:ui</code> 构建完整可视化设置与插件工作台 (<code>dist/settings.html</code>)。</p>
  <div class="card"><pre id="out">Loading /api/settings & /api/plugins ...</pre></div>
  <script>
    Promise.all([fetch("/api/settings").then(r => r.json()), fetch("/api/plugins").then(r => r.json())])
      .then(([settings, plugins]) => {
        document.getElementById("out").textContent = JSON.stringify({ settings, plugins }, null, 2);
      });
  </script>
</body>
</html>`;

export function buildCoreSettingsPayload(pipeline: NeximePipeline) {
  const s = pipeline.sessions;
  return {
    ok: true,
    platform: getRuntimePlatform(),
    fcitxManaged: s.fcitxManaged,
    schemaId: s.defaultSchemaId,
    schemas: Object.values(SCHEMAS),
    typoTolerant: s.defaultTypoTolerant,
    outputScript: s.defaultOutputScript,
    pageSize: s.defaultPageSize,
    layout: s.defaultLayout,
    uiScale: s.defaultUiScale,
    cloudPinyin: s.cloudPinyin,
    qwenDevice: s.qwenDevice,
  };
}

async function parseJsonObject(req: Request): Promise<Record<string, unknown> | null> {
  try {
    const raw: unknown = await req.json();
    if (!raw || typeof raw !== "object" || Array.isArray(raw)) {
      return null;
    }
    return raw as Record<string, unknown>;
  } catch {
    return null;
  }
}

export async function tryHandleSettingsAndPluginsRoute(params: {
  req: Request;
  pathname: string;
  pipeline: NeximePipeline;
  panelDistDir: string;
  corsHeaders: Record<string, string>;
}): Promise<Response | null> {
  const { req, pathname, pipeline, panelDistDir, corsHeaders } = params;

  if (
    (pathname === "/settings" || pathname === "/settings.html") &&
    req.method === "GET"
  ) {
    const noCacheHeaders = {
      ...corsHeaders,
      "Cache-Control": "no-store, no-cache, must-revalidate",
      "Content-Type": "text/html; charset=utf-8",
    };
    const diskPath = path.join(panelDistDir, "settings.html");
    if (isRegularFile(diskPath)) {
      return new Response(Bun.file(diskPath), { headers: noCacheHeaders });
    }
    return new Response(FALLBACK_SETTINGS_HTML, { headers: noCacheHeaders });
  }

  if (pathname === "/api/settings" && req.method === "GET") {
    return Response.json(buildCoreSettingsPayload(pipeline), { headers: corsHeaders });
  }

  if (pathname === "/api/settings" && req.method === "POST") {
    if (pipeline.sessions.fcitxManaged) {
      return Response.json({ ok: false, error: "请在 Fcitx5 配置工具中修改 Nexime 输入法设置" }, { status: 409, headers: corsHeaders });
    }
    const body = await parseJsonObject(req);
    if (!body) {
      return Response.json(
        { ok: false, error: "Expected JSON object body" },
        { status: 400, headers: corsHeaders }
      );
    }

    const qwenDevice = body.qwenDevice;
    if (qwenDevice !== undefined && qwenDevice !== "cpu" && qwenDevice !== "gpu") {
      return Response.json({ ok: false, error: "qwenDevice must be cpu or gpu" }, { status: 400, headers: corsHeaders });
    }
    const active = pipeline.sessions.getActive();
    if (body.cloudPinyin !== undefined) {
      const cloud = body.cloudPinyin as Partial<CloudPinyinConfig> | null;
      if (!cloud || typeof cloud !== "object" || Array.isArray(cloud) ||
          (cloud.enabled !== undefined && typeof cloud.enabled !== "boolean") ||
          (cloud.provider !== undefined && !CLOUD_PINYIN_PROVIDERS.includes(cloud.provider as CloudPinyinProvider))) {
        return Response.json({ ok: false, error: "Invalid cloudPinyin settings" }, { status: 400, headers: corsHeaders });
      }
      pipeline.updateCloudPinyinConfig(cloud);
    }
    if (body.schemaId !== undefined) {
      const nextSchema = String(body.schemaId).trim();
      if (!hasSchema(nextSchema)) {
        return Response.json(
          { ok: false, error: `Unknown schemaId '${nextSchema}'` },
          { status: 400, headers: corsHeaders }
        );
      }
      active.setSchema(nextSchema);
    }
    if (typeof body.typoTolerant === "boolean") {
      active.setTypoTolerant(body.typoTolerant);
    }
    if (body.outputScript !== undefined) {
      const nextScript = String(body.outputScript).trim();
      if (nextScript !== "simplified" && nextScript !== "traditional") {
        return Response.json(
          { ok: false, error: `Invalid outputScript '${nextScript}'` },
          { status: 400, headers: corsHeaders }
        );
      }
      active.setOutputScript(normalizeOutputScript(nextScript, active.outputScript));
    }
    if (body.pageSize !== undefined) {
      const num = Number(body.pageSize);
      if (!Number.isFinite(num) || num < 3 || num > 10) {
        return Response.json(
          { ok: false, error: "pageSize must be between 3 and 10" },
          { status: 400, headers: corsHeaders }
        );
      }
      active.setPageSize(normalizePageSize(num, active.preferredPageSize));
    }
    if (body.layout !== undefined) {
      const nextLayout = String(body.layout).trim() as LayoutMode;
      if (!VALID_LAYOUT_SET.has(nextLayout)) {
        return Response.json(
          { ok: false, error: `Invalid layout '${nextLayout}'` },
          { status: 400, headers: corsHeaders }
        );
      }
      active.setLayout(normalizeLayoutMode(nextLayout, active.preferredLayout));
    }
    if (body.uiScale !== undefined) {
      const nextScale = Number(body.uiScale);
      if (!Number.isFinite(nextScale) || nextScale < 0.75 || nextScale > 1.5) {
        return Response.json(
          { ok: false, error: "uiScale must be between 0.75 and 1.5" },
          { status: 400, headers: corsHeaders }
        );
      }
      active.setUiScale(nextScale);
    }

    if (qwenDevice !== undefined) {
      pipeline.sessions.qwenDevice = qwenDevice;
      pipeline.sessions.savePreferences();
      if (Object.keys(body).length === 1) {
        return Response.json(buildCoreSettingsPayload(pipeline), { headers: corsHeaders });
      }
    }

    if (active.rawInput.length > 0) {
      pipeline.simulateInput({
        ic: active.ic,
        input: active.rawInput,
        ctx: active.hasSurrounding ? active.lastSurroundingCtx : undefined,
      });
    } else {
      pipeline.broadcastSessionRender(active);
    }

    return Response.json(buildCoreSettingsPayload(pipeline), { headers: corsHeaders });
  }

  if (pathname === "/api/plugins" && req.method === "GET") {
    return Response.json(
      {
        ok: true,
        platform: getRuntimePlatform(),
        totalHotReloads: pipeline.pluginHost.totalHotReloads,
        plugins: pipeline.pluginHost.getDiagnostics(),
      },
      { headers: corsHeaders }
    );
  }

  if (pathname === "/api/plugins/toggle" && req.method === "POST") {
    const body = await parseJsonObject(req);
    const id = typeof body?.id === "string" ? body.id.trim() : "";
    if (!id || typeof body?.enabled !== "boolean") {
      return Response.json(
        { ok: false, error: "Expected { id: string, enabled: boolean }" },
        { status: 400, headers: corsHeaders }
      );
    }
    if (!pipeline.pluginHost.getPluginById(id)) {
      return Response.json(
        { ok: false, error: `Plugin '${id}' not found` },
        { status: 404, headers: corsHeaders }
      );
    }
    const enabled = pipeline.pluginHost.setPluginEnabled(id, body.enabled);
    return Response.json(
      {
        ok: true,
        id,
        enabled,
        plugin: pipeline.pluginHost.getDiagnosticById(id),
      },
      { headers: corsHeaders }
    );
  }

  if (pathname === "/api/plugins/settings" && req.method === "POST") {
    const body = await parseJsonObject(req);
    const id = typeof body?.id === "string" ? body.id.trim() : "";
    const values =
      body?.values && typeof body.values === "object" && !Array.isArray(body.values)
        ? (body.values as Record<string, unknown>)
        : null;
    if (!id || !values) {
      return Response.json(
        { ok: false, error: "Expected { id: string, values: Record<string, PluginSettingValue> }" },
        { status: 400, headers: corsHeaders }
      );
    }
    if (!pipeline.pluginHost.getPluginById(id)) {
      return Response.json(
        { ok: false, error: `Plugin '${id}' not found` },
        { status: 404, headers: corsHeaders }
      );
    }
    const resolved = await pipeline.pluginHost.updatePluginSettings(id, values);
    return Response.json(
      {
        ok: true,
        id,
        values: resolved ?? {},
        plugin: pipeline.pluginHost.getDiagnosticById(id),
      },
      { headers: corsHeaders }
    );
  }

  if (pathname === "/api/plugins/install" && req.method === "POST") {
    const body = await parseJsonObject(req);
    const fileName = typeof body?.fileName === "string" ? body.fileName.trim() : "";
    const code = typeof body?.code === "string" ? body.code : "";
    if (!fileName || !code.trim()) {
      return Response.json(
        { ok: false, error: "Expected { fileName: string, code: string }" },
        { status: 400, headers: corsHeaders }
      );
    }
    try {
      const plugin = await pipeline.pluginHost.installUserPlugin(fileName, code);
      return Response.json(
        {
          ok: true,
          plugin,
          totalHotReloads: pipeline.pluginHost.totalHotReloads,
        },
        { headers: corsHeaders }
      );
    } catch (err) {
      return Response.json(
        { ok: false, error: err instanceof Error ? err.message : String(err) },
        { status: 400, headers: corsHeaders }
      );
    }
  }

  if (pathname === "/api/plugins/remove" && req.method === "POST") {
    const body = await parseJsonObject(req);
    const id = typeof body?.id === "string" ? body.id.trim() : "";
    if (!id) {
      return Response.json(
        { ok: false, error: "Expected { id: string }" },
        { status: 400, headers: corsHeaders }
      );
    }
    const removed = await pipeline.pluginHost.removeUserPlugin(id);
    if (!removed) {
      return Response.json(
        { ok: false, id, removed: false, error: `User plugin '${id}' not found or is built-in` },
        { status: 404, headers: corsHeaders }
      );
    }
    return Response.json({ ok: true, id, removed: true }, { headers: corsHeaders });
  }

  return null;
}
