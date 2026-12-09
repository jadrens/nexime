import type { RenderState } from "@nexime/sdk";
import { PanelRenderer, type PanelClientEvent } from "./renderer";

interface DemoPreset {
  label: string;
  input: string;
  ctx: string;
  fallbackState: RenderState;
}

function getApiOrigin(): string {
  if (
    typeof window !== "undefined" &&
    (window.location.protocol === "http:" || window.location.protocol === "https:") &&
    window.location.host
  ) {
    return window.location.origin;
  }
  return "http://127.0.0.1:18990";
}

function getPlaygroundWsUrl(): string {
  const origin = getApiOrigin();
  return origin.replace(/^http/, "ws") + "/ws?role=playground";
}

function svgDataUri(svg: string): string {
  return "data:image/svg+xml;utf8," + encodeURIComponent(svg);
}

function ensurePlaygroundBrandHead(): void {
  if (typeof document === "undefined" || !document.head) return;

  if (!document.getElementById("pg-brand-wip-styles")) {
    const styleEl = document.createElement("style");
    styleEl.id = "pg-brand-wip-styles";
    styleEl.textContent = `
      .pg-logo.pg-logo-svg {
        width: 38px;
        height: 38px;
        padding: 0;
        background: transparent !important;
        border-radius: 10px;
        box-shadow: 0 4px 16px rgba(79, 70, 229, 0.36);
      }
      .pg-title-row {
        display: flex;
        align-items: center;
        gap: 9px;
        flex-wrap: wrap;
      }
      .pg-wip-pill {
        display: inline-flex;
        align-items: center;
        gap: 5px;
        padding: 2px 9px;
        border-radius: 999px;
        font-size: 11px;
        font-weight: 700;
        letter-spacing: 0.01em;
        color: #E0F2FE;
        background: linear-gradient(135deg, rgba(30, 58, 138, 0.52), rgba(79, 70, 229, 0.34), rgba(6, 182, 212, 0.26));
        border: 1px solid rgba(56, 189, 248, 0.45);
        white-space: nowrap;
      }
      .pg-wip-dot {
        width: 6px;
        height: 6px;
        border-radius: 50%;
        background: #22D3EE;
        box-shadow: 0 0 8px rgba(34, 211, 238, 0.85);
        flex-shrink: 0;
      }
    `;
    document.head.appendChild(styleEl);
  }
}

const DEMO_PRESETS: DemoPreset[] = [
  {
    label: "/calc 1024*768",
    input: "/calc 1024*768",
    ctx: "",
    fallbackState: {
      ic: "playground",
      seq: 1,
      visible: true,
      phase: "sync",
      subMode: "中",
      schemaId: "xiaohe",
      schemaName: "小鹤",
      rawInput: "/calc 1024*768",
      preedit: "/calc 1024*768",
      auxUp: "786,432",
      layout: "vertical",
      pageSize: 5,
      page: 0,
      totalPages: 1,
      cursorInPage: 0,
      globalCursor: 0,
      totalCandidates: 3,
      candidates: [
        {
          id: "calc-dec",
          text: "786432",
          displayText: "786,432",
          comment: "十进制",
          badges: [{ text: "CALC", tone: "accent" }],
          score: 100,
          source: "plugin:calc",
          rich: {
            kind: "card",
            placement: "preview",
            title: "1024 × 768 = 786,432",
            subtitle: "XGA 标准像素总数 · 0.75 MP",
            html: `<div style="display:flex;flex-wrap:wrap;gap:6px;margin-top:4px">
              <button data-nexime-commit="786432">复制 786432</button>
              <button data-nexime-commit="0xC0000">HEX 0xC0000</button>
              <button data-nexime-commit="1024×768=786432">完整算式</button>
            </div>`,
            footer: "点击按钮可直接上屏对应格式",
          },
        },
        {
          id: "calc-hex",
          text: "0xC0000",
          comment: "十六进制",
          badges: [{ text: "HEX", tone: "muted" }],
          score: 90,
          source: "plugin:calc",
        },
        {
          id: "calc-expr",
          text: "1024*768=786432",
          comment: "等式",
          score: 85,
          source: "plugin:calc",
        },
      ],
      anchor: { x: 320, y: 240, cursorH: 24, screenW: 1920, screenH: 1080, scale: 1 },
    },
  },
  {
    label: "/bqb",
    input: "/bqb",
    ctx: "",
    fallbackState: {
      ic: "playground",
      seq: 2,
      visible: true,
      phase: "sync",
      subMode: "中",
      schemaId: "quanpin",
      schemaName: "全拼",
      rawInput: "/bqb",
      preedit: "/bqb",
      auxUp: "表情包画廊",
      layout: "grid",
      pageSize: 8,
      page: 0,
      totalPages: 2,
      cursorInPage: 0,
      globalCursor: 0,
      totalCandidates: 12,
      candidates: [
        ["摸鱼中", "#6366f1", "🐟"],
        ["收到！", "#10b981", "🫡"],
        ["下班啦", "#ec4899", "🎉"],
        ["思考人生", "#f59e0b", "🤔"],
        ["代码能跑", "#8b5cf6", "🚀"],
        ["来杯咖啡", "#06b6d4", "☕"],
        ["太强了", "#ef4444", "🔥"],
        ["晚安玛卡巴卡", "#3b82f6", "🌙"],
      ].map(([title, bg, emoji], idx) => ({
        id: `bqb-${idx}`,
        text: `[${title}]`,
        displayText: title,
        score: 100 - idx,
        source: "plugin:bqb",
        rich: {
          kind: "image",
          placement: "grid-tile",
          title,
          imageUrl: svgDataUri(
            `<svg xmlns="http://www.w3.org/2000/svg" width="88" height="88" viewBox="0 0 88 88">
              <defs><linearGradient id="g" x1="0" y1="0" x2="1" y2="1"><stop offset="0%" stop-color="${bg}" stop-opacity="0.38"/><stop offset="100%" stop-color="#0f172a" stop-opacity="0.9"/></linearGradient></defs>
              <rect width="88" height="88" rx="16" fill="url(#g)" stroke="${bg}" stroke-opacity="0.5"/>
              <text x="44" y="47" font-size="34" text-anchor="middle" dominant-baseline="middle">${emoji}</text>
              <text x="44" y="75" font-size="11" fill="#f8fafc" font-family="sans-serif" text-anchor="middle">${title}</text>
            </svg>`
          ),
        },
      })),
      anchor: { x: 320, y: 240, cursorH: 24, screenW: 1920, screenH: 1080, scale: 1 },
    },
  },
  {
    label: "/color #ec4899",
    input: "/color #ec4899",
    ctx: "",
    fallbackState: {
      ic: "playground",
      seq: 3,
      visible: true,
      phase: "sync",
      subMode: "中",
      schemaId: "xiaohe",
      schemaName: "小鹤",
      rawInput: "/color #ec4899",
      preedit: "/color #ec4899",
      auxUp: "Pink 500",
      layout: "vertical",
      pageSize: 5,
      page: 0,
      totalPages: 1,
      cursorInPage: 0,
      globalCursor: 0,
      totalCandidates: 3,
      candidates: [
        {
          id: "col-hex",
          text: "#ec4899",
          comment: "HEX",
          badges: [{ text: "Tailwind Pink-500", tone: "accent" }],
          score: 100,
          source: "plugin:color",
          rich: {
            kind: "color",
            placement: "preview",
            colorHex: "#ec4899",
            title: "#EC4899",
            subtitle: "rgb(236, 72, 153) · hsl(330, 81%, 60%)",
            html: `<div style="display:flex;gap:6px;margin-top:4px">
              <button data-nexime-commit="#ec4899">#ec4899</button>
              <button data-nexime-commit="rgb(236, 72, 153)">rgb()</button>
              <button data-nexime-commit="hsl(330, 81%, 60%)">hsl()</button>
            </div>`,
          },
        },
        {
          id: "col-rgb",
          text: "rgb(236, 72, 153)",
          comment: "RGB",
          score: 95,
          source: "plugin:color",
          rich: { kind: "color", placement: "inline", colorHex: "#ec4899" },
        },
        {
          id: "col-hsl",
          text: "hsl(330, 81%, 60%)",
          comment: "HSL",
          score: 90,
          source: "plugin:color",
          rich: { kind: "color", placement: "inline", colorHex: "#ec4899" },
        },
      ],
      anchor: { x: 320, y: 240, cursorH: 24, screenW: 1920, screenH: 1080, scale: 1 },
    },
  },
  {
    label: "/sys",
    input: "/sys",
    ctx: "",
    fallbackState: {
      ic: "playground",
      seq: 4,
      visible: true,
      phase: "sync",
      subMode: "中",
      schemaId: "xiaohe",
      schemaName: "小鹤",
      rawInput: "/sys",
      preedit: "/sys",
      auxUp: "系统状态",
      layout: "horizontal",
      pageSize: 5,
      page: 0,
      totalPages: 1,
      cursorInPage: 0,
      globalCursor: 0,
      totalCandidates: 2,
      candidates: [
        {
          id: "sys-1",
          text: "Linux Wayland · Nexime Ready",
          comment: "上屏摘要",
          badges: [{ text: "LIVE", tone: "success" }],
          score: 100,
          source: "plugin:sys",
        },
        {
          id: "sys-2",
          text: new Date().toISOString(),
          displayText: "ISO 时间戳",
          comment: "UTC",
          score: 90,
          source: "plugin:sys",
        },
      ],
      widgets: [
        {
          id: "sys-card",
          slot: "aside",
          html: `<div style="display:grid;grid-template-columns:repeat(3,1fr);gap:8px;min-width:260px">
            <div style="padding:6px 8px;border-radius:7px;background:rgba(99,102,241,0.14)">
              <div style="font-size:10px;color:#94a3b8">Wayland</div>
              <div style="font-size:13px;font-weight:700;color:#e0e7ff">LayerOverlay</div>
            </div>
            <div style="padding:6px 8px;border-radius:7px;background:rgba(16,185,129,0.14)">
              <div style="font-size:10px;color:#94a3b8">Phase 0</div>
              <div style="font-size:13px;font-weight:700;color:#a7f3d0">&lt; 1.2 ms</div>
            </div>
            <div style="padding:6px 8px;border-radius:7px;background:rgba(168,85,247,0.14)">
              <div style="font-size:10px;color:#94a3b8">Qwen LLM</div>
              <div style="font-size:13px;font-weight:700;color:#e9d5ff">Connected</div>
            </div>
          </div>`,
        },
      ],
      anchor: { x: 320, y: 240, cursorH: 24, screenW: 1920, screenH: 1080, scale: 1 },
    },
  },
  {
    label: "/schema",
    input: "/schema",
    ctx: "",
    fallbackState: {
      ic: "playground",
      seq: 5,
      visible: true,
      phase: "sync",
      subMode: "中",
      schemaId: "quanpin",
      schemaName: "全拼",
      rawInput: "/schema",
      preedit: "/schema",
      auxUp: "输入方案切换",
      layout: "vertical",
      pageSize: 5,
      page: 0,
      totalPages: 1,
      cursorInPage: 0,
      globalCursor: 0,
      totalCandidates: 3,
      candidates: [
        {
          id: "sc-qp",
          text: "quanpin",
          displayText: "全拼输入",
          comment: "标准全拼 + AI 纠错",
          badges: [{ text: "当前", tone: "success" }],
          score: 100,
          source: "plugin:schema",
        },
        {
          id: "sc-xh",
          text: "xiaohe",
          displayText: "小鹤双拼",
          comment: "双拼高频方案",
          badges: [{ text: "双拼", tone: "accent" }],
          score: 95,
          source: "plugin:schema",
        },
        {
          id: "sc-mq",
          text: "moqi",
          displayText: "墨奇音形",
          comment: "双拼 + 辅助码",
          badges: [{ text: "音形", tone: "muted" }],
          score: 90,
          source: "plugin:schema",
        },
      ],
      anchor: { x: 320, y: 240, cursorH: 24, screenW: 1920, screenH: 1080, scale: 1 },
    },
  },
  {
    label: "芳文社 + xiangfengzhinai",
    input: "xiangfengzhinai",
    ctx: "芳文社",
    fallbackState: {
      ic: "playground",
      seq: 6,
      visible: true,
      phase: "async_done",
      latencyMs: 138,
      subMode: "中",
      schemaId: "quanpin",
      schemaName: "全拼",
      rawInput: "xiangfengzhinai",
      preedit: "xiang'feng'zhi'nai",
      auxUp: "xiangfengzhinai [AI·138ms]",
      layout: "horizontal",
      pageSize: 5,
      page: 0,
      totalPages: 2,
      cursorInPage: 0,
      globalCursor: 0,
      totalCandidates: 7,
      candidates: [
        {
          id: "ai-0",
          text: "香风智乃",
          comment: "请问您今天要来点兔子吗？",
          badges: [{ text: "AI 上下文", tone: "ai" }],
          score: 120,
          source: "qwen-llm",
        },
        { id: "lex-1", text: "想疯智乃", score: 75, source: "lexicon" },
        { id: "lex-2", text: "香风", score: 65, source: "lexicon" },
        { id: "lex-3", text: "向风", score: 60, source: "lexicon" },
        { id: "lex-4", text: "相逢", score: 58, source: "lexicon" },
      ],
      anchor: { x: 320, y: 240, cursorH: 24, screenW: 1920, screenH: 1080, scale: 1 },
    },
  },
];

function bootPlayground(): void {
  document.documentElement.classList.add("nx-playground");
  ensurePlaygroundBrandHead();

  const app = document.getElementById("playground-app");
  if (!app) return;

  app.innerHTML = `
    <div class="pg-shell">
      <header class="pg-topbar">
        <div class="pg-brand">
          <div class="pg-logo">千</div>
          <div>
            <div class="pg-title-row">
              <h1 class="pg-title">NexIME 千韵 · Rich Panel &amp; Plugin Workbench</h1>
              <span class="pg-wip-pill" title="Early Preview · 开源早期预览版">
                <span class="pg-wip-dot" aria-hidden="true"></span>
                <span>WIP · 开发中</span>
              </span>
            </div>
            <p class="pg-subtitle">Wayland Layer-Shell WebView Mirror · Async Rime-Style Pipeline Inspector · Open-Source Early Preview</p>
          </div>
        </div>
        <div class="pg-conn-row">
          <div class="pg-status-chip" id="pg-ws-status" data-online="false">
            <span class="pg-dot"></span>
            <span id="pg-ws-label">Connecting WS...</span>
          </div>
          <button type="button" class="pg-btn" id="pg-refresh-btn">Refresh Status &amp; Plugins</button>
        </div>
      </header>

      <div class="pg-grid">
        <div class="pg-col">
          <section class="pg-card">
            <div class="pg-card-head">
              <h2 class="pg-card-title">Interactive Simulator &amp; 1-Click Presets</h2>
              <span class="pg-hint">Calls <code>POST /api/simulate</code> on <code>127.0.0.1:18990</code></span>
            </div>
            <form class="pg-sim-form" id="pg-sim-form">
              <input class="pg-input pg-input-ctx" id="pg-ctx-input" placeholder="Surrounding ctx (e.g. 芳文社)" />
              <input class="pg-input pg-input-main" id="pg-raw-input" placeholder="Type pinyin or /command (e.g. /calc 1024*768)" value="/calc 1024*768" />
              <button type="submit" class="pg-btn pg-btn-primary">Simulate</button>
            </form>
            <div class="pg-presets" id="pg-presets"></div>
          </section>

          <section class="pg-card">
            <div class="pg-card-head">
              <h2 class="pg-card-title">Live Rich Candidate Panel Mirror</h2>
              <span class="pg-hint" id="pg-last-commit">Click candidates or custom HTML buttons to test zero-focus-steal events</span>
            </div>
            <div class="pg-stage">
              <div class="pg-cursor-mock">
                <span id="pg-ctx-preview">芳文社</span><span class="pg-cursor-bar"></span>
              </div>
              <div class="pg-panel-mount-wrap">
                <div id="pg-panel-root" class="nx-panel-root"></div>
              </div>
            </div>
            <div class="pg-geom-bar">
              <span id="pg-geom-title">NEXIME:{"visible":false,"x":0,"y":0,"w":1,"h":1,"seq":0}</span>
              <span id="pg-phase-readout">phase: idle</span>
            </div>
          </section>

          <section class="pg-card">
            <div class="pg-card-head">
              <h2 class="pg-card-title">WebSocket Protocol Event Stream</h2>
              <button type="button" class="pg-btn" id="pg-clear-log">Clear</button>
            </div>
            <div class="pg-log-list" id="pg-log-list"></div>
          </section>
        </div>

        <div class="pg-col">
          <section class="pg-card">
            <div class="pg-card-head">
              <h2 class="pg-card-title">Loaded Plugins (<code>/api/plugins</code>)</h2>
              <span class="pg-hint" id="pg-plugin-count">0 plugins</span>
            </div>
            <div class="pg-plugin-list" id="pg-plugin-list">
              <div class="pg-hint">Fetching plugins from nexime-core...</div>
            </div>
          </section>

          <section class="pg-card">
            <div class="pg-card-head">
              <h2 class="pg-card-title">Engine Diagnostics (<code>/api/status</code>)</h2>
            </div>
            <pre class="pg-pre" id="pg-status-pre">{ "status": "connecting..." }</pre>
          </section>

          <section class="pg-card">
            <div class="pg-card-head">
              <h2 class="pg-card-title">Current <code>RenderState</code> Inspector</h2>
            </div>
            <pre class="pg-pre" id="pg-state-pre">{}</pre>
          </section>
        </div>
      </div>
    </div>
  `;

  const wsStatusEl = document.getElementById("pg-ws-status")!;
  const wsLabelEl = document.getElementById("pg-ws-label")!;
  const presetsEl = document.getElementById("pg-presets")!;
  const simForm = document.getElementById("pg-sim-form") as HTMLFormElement;
  const ctxInput = document.getElementById("pg-ctx-input") as HTMLInputElement;
  const rawInput = document.getElementById("pg-raw-input") as HTMLInputElement;
  const ctxPreview = document.getElementById("pg-ctx-preview")!;
  const panelMount = document.getElementById("pg-panel-root")!;
  const geomTitleEl = document.getElementById("pg-geom-title")!;
  const phaseReadoutEl = document.getElementById("pg-phase-readout")!;
  const lastCommitEl = document.getElementById("pg-last-commit")!;
  const logListEl = document.getElementById("pg-log-list")!;
  const pluginListEl = document.getElementById("pg-plugin-list")!;
  const pluginCountEl = document.getElementById("pg-plugin-count")!;
  const statusPreEl = document.getElementById("pg-status-pre")!;
  const statePreEl = document.getElementById("pg-state-pre")!;

  let ws: WebSocket | null = null;
  let wsConnected = false;

  const pushLog = (dir: "in" | "out" | "commit", summary: string): void => {
    const row = document.createElement("div");
    row.className = "pg-log-row";
    row.dataset.dir = dir;
    const ts = new Date().toLocaleTimeString("en-GB", { hour12: false });
    row.textContent = `[${ts}] ${dir.toUpperCase()}  ${summary}`;
    logListEl.prepend(row);
    while (logListEl.childElementCount > 40) {
      logListEl.lastElementChild?.remove();
    }
  };

  document.getElementById("pg-clear-log")?.addEventListener("click", () => {
    logListEl.replaceChildren();
  });

  const handlePanelEvent = (event: PanelClientEvent): void => {
    pushLog("out", JSON.stringify(event));
    if (event.type === "direct_commit") {
      lastCommitEl.textContent = `Committed: "${event.text}"`;
    }
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify(event));
    } else if (!wsConnected) {
      // Offline preview interactivity for paging/selection
      const cur = renderer.getState();
      if (!cur) return;
      if (event.type === "select_on_page") {
        const picked = event.asyncId ? cur.asyncCandidates?.find((c) => c.id === event.asyncId) : cur.candidates[event.index];
        if (picked) {
          lastCommitEl.textContent = `Selected #${event.index + 1}: "${picked.text}"`;
          renderer.render({ ...cur, cursorInPage: event.asyncId ? cur.cursorInPage : event.index,
            asyncCursor: event.asyncId ? event.index : -1, seq: cur.seq + 1 });
        }
      }
    }
  };

  const updateGeometryReadout = (state: RenderState): void => {
    window.requestAnimationFrame(() => {
      const rect = panelMount.getBoundingClientRect();
      const w = Math.max(1, Math.ceil(rect.width));
      const h = Math.max(1, Math.ceil(rect.height));
      const anchor = state.anchor ?? {
        x: 320,
        y: 240,
        cursorH: 24,
        screenW: 1920,
        screenH: 1080,
        scale: 1,
      };
      let y = Math.round(anchor.y);
      if (y + h > anchor.screenH - 8) {
        y = Math.max(8, Math.round(anchor.y - anchor.cursorH - h - 8));
      } else {
        y = Math.max(8, y);
      }
      const x = Math.max(8, Math.min(Math.round(anchor.x), anchor.screenW - w - 8));
      geomTitleEl.textContent =
        "NEXIME:" +
        JSON.stringify({
          visible: state.visible,
          x,
          y,
          w,
          h,
          seq: state.seq,
        });
      phaseReadoutEl.textContent = `phase: ${state.phase}${
        typeof state.latencyMs === "number" ? ` (${Math.round(state.latencyMs)}ms)` : ""
      } · layout: ${state.layout}`;
      statePreEl.textContent = JSON.stringify(state, null, 2);
    });
  };

  const renderer = new PanelRenderer({
    root: panelMount,
    assetOrigin: getApiOrigin(),
    onEvent: handlePanelEvent,
    onAfterRender: updateGeometryReadout,
  });

  const runSimulate = async (inputVal: string, ctxVal: string, fallback?: RenderState): Promise<void> => {
    ctxPreview.textContent = ctxVal || "在此输入...";
    const payload = {
      ic: "playground",
      input: inputVal,
      rawInput: inputVal,
      text: inputVal,
      ctx: ctxVal,
      surroundingCtx: ctxVal,
      anchor: { x: 320, y: 240, cursorH: 24, screenW: 1920, screenH: 1080, scale: 1 },
    };
    pushLog("out", `POST /api/simulate ${JSON.stringify({ input: inputVal, ctx: ctxVal })}`);
    try {
      const res = await fetch(`${getApiOrigin()}/api/simulate`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(payload),
      });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const data = await res.json();
      const returnedState: RenderState | undefined =
        data?.state && typeof data.state === "object"
          ? data.state
          : typeof data?.visible === "boolean" && Array.isArray(data?.candidates)
          ? (data as RenderState)
          : undefined;
      if (returnedState) {
        renderer.render({ ...returnedState, visible: true });
      }
    } catch (err) {
      pushLog("in", `Simulate fallback (core offline): ${String(err)}`);
      if (fallback) {
        renderer.render(fallback);
      }
    }
  };

  for (const preset of DEMO_PRESETS) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "pg-preset-btn";
    btn.textContent = preset.label;
    btn.addEventListener("click", () => {
      rawInput.value = preset.input;
      ctxInput.value = preset.ctx;
      void runSimulate(preset.input, preset.ctx, preset.fallbackState);
    });
    presetsEl.appendChild(btn);
  }

  simForm.addEventListener("submit", (e) => {
    e.preventDefault();
    const matched = DEMO_PRESETS.find(
      (p) => p.input === rawInput.value.trim() && p.ctx === ctxInput.value.trim()
    );
    void runSimulate(rawInput.value, ctxInput.value, matched?.fallbackState);
  });

  const refreshDiagnostics = async (): Promise<void> => {
    try {
      const [statusRes, pluginsRes] = await Promise.all([
        fetch(`${getApiOrigin()}/api/status`),
        fetch(`${getApiOrigin()}/api/plugins`),
      ]);

      if (statusRes.ok) {
        const statusData = await statusRes.json();
        statusPreEl.textContent = JSON.stringify(statusData, null, 2);
      }

      if (pluginsRes.ok) {
        const rawPlugins = await pluginsRes.json();
        const plugins: Array<Record<string, unknown>> = Array.isArray(rawPlugins)
          ? rawPlugins
          : Array.isArray(rawPlugins?.plugins)
          ? rawPlugins.plugins
          : [];
        pluginCountEl.textContent = `${plugins.length} plugins`;
        pluginListEl.replaceChildren();
        if (plugins.length === 0) {
          pluginListEl.innerHTML = `<div class="pg-hint">No plugins registered.</div>`;
        } else {
          for (const p of plugins) {
            const item = document.createElement("div");
            item.className = "pg-plugin-item";
            const name = String(p.name || p.id || "Plugin");
            const id = String(p.id || "");
            const ver = p.version ? ` v${String(p.version)}` : "";
            const desc = p.description ? String(p.description) : "";
            item.innerHTML = `
              <div class="pg-plugin-top">
                <span class="pg-plugin-name"></span>
                <span class="pg-plugin-id"></span>
              </div>
              ${desc ? `<div class="pg-plugin-desc"></div>` : ""}
            `;
            item.querySelector(".pg-plugin-name")!.textContent = `${name}${ver}`;
            item.querySelector(".pg-plugin-id")!.textContent = id;
            const descEl = item.querySelector(".pg-plugin-desc");
            if (descEl) descEl.textContent = desc;
            pluginListEl.appendChild(item);
          }
        }
      }
    } catch {
      statusPreEl.textContent = JSON.stringify(
        { online: false, note: "Waiting for nexime-core on 127.0.0.1:18990" },
        null,
        2
      );
    }
  };

  document.getElementById("pg-refresh-btn")?.addEventListener("click", () => {
    void refreshDiagnostics();
  });

  // Render initial showcase preset so workbench is immediately populated
  renderer.render(DEMO_PRESETS[0].fallbackState);

  let reconnectDelay = 400;
  const connectWs = (): void => {
    try {
      ws = new WebSocket(getPlaygroundWsUrl());
    } catch {
      window.setTimeout(connectWs, reconnectDelay);
      return;
    }

    ws.addEventListener("open", () => {
      wsConnected = true;
      reconnectDelay = 400;
      wsStatusEl.dataset.online = "true";
      wsLabelEl.textContent = "WS Connected (role=playground)";
      const hello = { type: "hello", role: "playground" };
      ws?.send(JSON.stringify(hello));
      pushLog("out", JSON.stringify(hello));
      void refreshDiagnostics();
    });

    ws.addEventListener("message", (ev: MessageEvent) => {
      if (typeof ev.data !== "string") return;
      try {
        const msg = JSON.parse(ev.data);
        if (msg.type === "render" && msg.state) {
          pushLog(
            "in",
            `render seq=${msg.state.seq} phase=${msg.state.phase} cands=${msg.state.candidates?.length ?? 0} visible=${msg.state.visible}`
          );
          // In playground mirror, keep last visible panel inspectable or show live state
          renderer.render(msg.state);
        } else {
          pushLog("in", ev.data.slice(0, 160));
        }
      } catch {
        // Ignore non-JSON frames
      }
    });

    ws.addEventListener("close", () => {
      wsConnected = false;
      ws = null;
      wsStatusEl.dataset.online = "false";
      wsLabelEl.textContent = "Offline Preview (Reconnecting...)";
      const wait = reconnectDelay;
      reconnectDelay = Math.min(2500, reconnectDelay * 2);
      window.setTimeout(connectWs, wait);
    });

    ws.addEventListener("error", () => {
      try {
        ws?.close();
      } catch {
        // Ignore
      }
    });
  };

  connectWs();
  void refreshDiagnostics();
}

if (document.readyState === "loading") {
  document.addEventListener("DOMContentLoaded", bootPlayground, { once: true });
} else {
  bootPlayground();
}
