#pragma once

namespace nexime::server {

inline constexpr const char kEmbeddedSettingsHtml[] = R"NEXIME_HTML(<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1" />
<title>千韵输入法 Nexime · 设置与插件中心</title>
<style>
  :root {
    --bg: #0f172a;
    --panel: #1e293b;
    --card: #263349;
    --border: rgba(148, 163, 184, 0.2);
    --text: #f8fafc;
    --muted: #94a3b8;
    --accent: #3b82f6;
    --accent-hover: #2563eb;
    --danger: #ef4444;
    --ok: #10b981;
  }
  @media (prefers-color-scheme: light) {
    :root {
      --bg: #f1f5f9;
      --panel: #ffffff;
      --card: #f8fafc;
      --border: rgba(15, 23, 42, 0.12);
      --text: #0f172a;
      --muted: #64748b;
      --accent: #0067c0;
      --accent-hover: #005299;
    }
  }
  * { box-sizing: border-box; }
  body {
    margin: 0;
    font-family: "Segoe UI Variable", "Microsoft YaHei UI", system-ui, sans-serif;
    background: var(--bg);
    color: var(--text);
    display: flex;
    min-height: 100vh;
  }
  aside {
    width: 220px;
    background: var(--panel);
    border-right: 1px solid var(--border);
    padding: 20px 14px;
    display: flex;
    flex-direction: column;
    gap: 6px;
  }
  .brand { font-size: 16px; font-weight: 700; padding: 6px 10px 14px; }
  .brand small { display: block; font-size: 11px; color: var(--muted); font-weight: 500; margin-top: 3px; }
  .nav-btn {
    border: none;
    background: transparent;
    color: var(--text);
    text-align: left;
    padding: 10px 12px;
    border-radius: 8px;
    cursor: pointer;
    font-size: 14px;
    font-weight: 500;
  }
  .nav-btn.active { background: var(--accent); color: #fff; }
  main { flex: 1; padding: 24px 28px; max-width: 820px; overflow-y: auto; }
  h2 { margin: 0 0 16px; font-size: 20px; }
  .section { display: none; }
  .section.active { display: block; }
  .card {
    background: var(--panel);
    border: 1px solid var(--border);
    border-radius: 12px;
    padding: 16px 18px;
    margin-bottom: 14px;
  }
  .row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 16px;
    padding: 8px 0;
  }
  .row + .row { border-top: 1px solid var(--border); }
  .lbl { font-size: 14px; font-weight: 600; }
  .desc { font-size: 12px; color: var(--muted); margin-top: 2px; }
  select, input[type="text"], input[type="number"], input[type="password"], textarea {
    background: var(--card);
    color: var(--text);
    border: 1px solid var(--border);
    border-radius: 8px;
    padding: 7px 10px;
    font-size: 13px;
    min-width: 180px;
  }
  textarea { width: 100%; min-height: 110px; font-family: ui-monospace, Consolas, monospace; }
  button.btn {
    background: var(--accent);
    color: #fff;
    border: none;
    border-radius: 8px;
    padding: 7px 14px;
    font-size: 13px;
    font-weight: 600;
    cursor: pointer;
  }
  button.btn:hover { background: var(--accent-hover); }
  button.btn-danger { background: var(--danger); }
  .chips { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 6px; }
  .chip {
    font-size: 11px;
    padding: 2px 8px;
    border-radius: 999px;
    background: var(--card);
    border: 1px solid var(--border);
    color: var(--muted);
  }
  .plugin-fields { margin-top: 12px; padding-top: 10px; border-top: 1px solid var(--border); }
  #toast {
    position: fixed;
    right: 20px;
    bottom: 20px;
    background: var(--ok);
    color: #fff;
    padding: 8px 14px;
    border-radius: 8px;
    font-size: 13px;
    opacity: 0;
    transition: opacity 0.2s;
    pointer-events: none;
  }
  #toast.show { opacity: 1; }
</style>
</head>
<body>
<aside>
  <div class="brand">千韵 Nexime<small id="platBadge">Windows 设置与插件中心</small></div>
  <button class="nav-btn active" data-tab="input">输入与双拼方案</button>
  <button class="nav-btn" data-tab="ui">候选外观与 AI</button>
  <button class="nav-btn" data-tab="plugins">跨平台插件中心</button>
</aside>
<main>
  <section id="tab-input" class="section active">
    <h2>输入与双拼方案</h2>
    <div class="card">
      <div class="row">
        <div><div class="lbl">当前输入方案</div><div class="desc">支持全拼与主流双拼方案实时切换</div></div>
        <select id="schemaSelect"></select>
      </div>
      <div class="row">
        <div><div class="lbl">中文输出简繁体（输出端集中转换）</div><div class="desc">统一规范 AI 模型、联想与词库的简繁输出，防止简繁混杂</div></div>
        <select id="outputScriptSelect">
          <option value="simplified">简体中文 (Simplified)</option>
          <option value="traditional">繁體中文 (Traditional)</option>
        </select>
      </div>
      <div class="row">
        <div><div class="lbl">模糊音与邻键纠错</div><div class="desc">自动容忍拼写与相邻键位误触</div></div>
        <input type="checkbox" id="typoCheck" />
      </div>
      <div class="row">
        <div><div class="lbl">每页候选词数量</div><div class="desc">候选栏单页展示个数 (5 - 9)</div></div>
        <input type="number" id="pageSizeInput" min="5" max="9" />
      </div>
      <div class="row">
        <div><div class="lbl">云拼音</div><div class="desc">候选显示在异步区，按 ↓ 进入；密码及隐私输入框不请求云端</div></div>
        <input type="checkbox" id="cloudCheck" />
      </div>
      <div class="row">
        <div><div class="lbl">云拼音供应商</div></div>
        <select id="cloudProviderSelect">
          <option value="auto">自动（百度 → Bing → Google）</option>
          <option value="baidu">百度</option>
          <option value="bing">Bing</option>
          <option value="google">Google</option>
        </select>
      </div>
    </div>
  </section>

  <section id="tab-ui" class="section">
    <h2>候选外观与 AI</h2>
    <div class="card">
      <div class="row">
        <div><div class="lbl">候选栏排列方向</div><div class="desc">横排或竖排候选列表</div></div>
        <select id="layoutSelect">
          <option value="horizontal">横排 (Horizontal)</option>
          <option value="vertical">竖排 (Vertical)</option>
        </select>
      </div>
      <div class="row">
        <div><div class="lbl">色彩主题</div><div class="desc">支持跟随系统深浅色</div></div>
        <select id="themeSelect">
          <option value="auto">跟随系统 (Auto)</option>
          <option value="light">浅色 (Light)</option>
          <option value="dark">深色 (Dark)</option>
        </select>
      </div>
      <div class="row">
        <div><div class="lbl">界面缩放比例</div><div class="desc">候选窗字号与边距倍率</div></div>
        <select id="scaleSelect">
          <option value="0.88">88%</option>
          <option value="1">100%</option>
          <option value="1.12">112%</option>
        </select>
      </div>
      <div class="row">
        <div><div class="lbl">本地 Qwen3 神经网络整句预测</div><div class="desc">启用本地 GGUF 模型异步重排</div></div>
        <input type="checkbox" id="aiCheck" />
      </div>
    </div>
  </section>

  <section id="tab-plugins" class="section">
    <h2>跨平台插件中心</h2>
    <div class="card">
      <div class="lbl" style="margin-bottom:8px;">安装便携插件 (.nexplugin.js / .js / .json)</div>
      <div style="display:flex;gap:8px;margin-bottom:8px;">
        <input type="text" id="instFileName" placeholder="文件名，例如 hello.nexplugin.js" style="flex:1;" />
        <input type="file" id="instFilePicker" accept=".js,.json" />
      </div>
      <textarea id="instCode" placeholder="粘贴 definePlugin({ id, name, triggers, settings, rules }) 代码..."></textarea>
      <div style="margin-top:8px;text-align:right;">
        <button class="btn" id="instBtn">安装并启用插件</button>
      </div>
    </div>
    <div id="pluginList"></div>
  </section>
</main>
<div id="toast">已保存</div>
<script>
const toastEl = document.getElementById("toast");
function toast(msg) {
  toastEl.textContent = msg;
  toastEl.classList.add("show");
  setTimeout(() => toastEl.classList.remove("show"), 1600);
}
function esc(s) {
  return String(s ?? "").replace(/&/g,"&amp;").replace(/</g,"&lt;").replace(/>/g,"&gt;").replace(/"/g,"&quot;");
}
document.querySelectorAll(".nav-btn").forEach(btn => {
  btn.addEventListener("click", () => {
    document.querySelectorAll(".nav-btn").forEach(b => b.classList.remove("active"));
    document.querySelectorAll(".section").forEach(s => s.classList.remove("active"));
    btn.classList.add("active");
    document.getElementById("tab-" + btn.dataset.tab).classList.add("active");
  });
});

async function loadSettings() {
  const res = await fetch("/api/settings");
  const s = await res.json();
  document.getElementById("platBadge").textContent = (s.platform || "windows").toUpperCase() + " · 设置与插件中心";
  const sel = document.getElementById("schemaSelect");
  sel.innerHTML = (s.schemas || []).map(sc => `<option value="${esc(sc.id)}">${esc(sc.name)}</option>`).join("");
  sel.value = s.schemaId || "microsoft";
  document.getElementById("outputScriptSelect").value = s.outputScript === "traditional" ? "traditional" : "simplified";
  document.getElementById("typoCheck").checked = !!s.typoTolerant;
  document.getElementById("pageSizeInput").value = s.pageSize || 6;
  document.getElementById("cloudCheck").checked = s.cloudPinyin?.enabled !== false;
  document.getElementById("cloudProviderSelect").value = s.cloudPinyin?.provider || "auto";
  document.getElementById("layoutSelect").value = s.layout || "horizontal";
  document.getElementById("themeSelect").value = s.theme || "auto";
  document.getElementById("scaleSelect").value = String(s.uiScale || 1);
  document.getElementById("aiCheck").checked = !!s.aiEnabled;
}

async function saveSettingsPatch(patch) {
  const res = await fetch("/api/settings", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(patch)
  });
  if (res.ok) toast("设置已保存");
}

document.getElementById("schemaSelect").onchange = e => saveSettingsPatch({ schemaId: e.target.value });
document.getElementById("outputScriptSelect").onchange = e => saveSettingsPatch({ outputScript: e.target.value });
document.getElementById("typoCheck").onchange = e => saveSettingsPatch({ typoTolerant: e.target.checked });
document.getElementById("pageSizeInput").onchange = e => saveSettingsPatch({ pageSize: Number(e.target.value) });
document.getElementById("cloudCheck").onchange = e => saveSettingsPatch({ cloudPinyin: { enabled: e.target.checked } });
document.getElementById("cloudProviderSelect").onchange = e => saveSettingsPatch({ cloudPinyin: { provider: e.target.value } });
document.getElementById("layoutSelect").onchange = e => saveSettingsPatch({ layout: e.target.value });
document.getElementById("themeSelect").onchange = e => saveSettingsPatch({ theme: e.target.value });
document.getElementById("scaleSelect").onchange = e => saveSettingsPatch({ uiScale: Number(e.target.value) });
document.getElementById("aiCheck").onchange = e => saveSettingsPatch({ aiEnabled: e.target.checked });

function renderFieldInput(p, f) {
  const val = (p.settingsValues && p.settingsValues[f.key] !== undefined) ? p.settingsValues[f.key] : f.defaultValue;
  if (f.type === "boolean") {
    return `<input type="checkbox" data-pid="${esc(p.id)}" data-key="${esc(f.key)}" ${val ? "checked" : ""} />`;
  }
  if (f.type === "select" && Array.isArray(f.options)) {
    const opts = f.options.map(o => `<option value="${esc(o.value)}" ${String(val) === String(o.value) ? "selected" : ""}>${esc(o.label)}</option>`).join("");
    return `<select data-pid="${esc(p.id)}" data-key="${esc(f.key)}">${opts}</select>`;
  }
  if (f.type === "number") {
    const minAttr = f.min !== undefined ? `min="${f.min}"` : "";
    const maxAttr = f.max !== undefined ? `max="${f.max}"` : "";
    return `<input type="number" data-pid="${esc(p.id)}" data-key="${esc(f.key)}" value="${esc(val)}" ${minAttr} ${maxAttr} />`;
  }
  return `<input type="text" data-pid="${esc(p.id)}" data-key="${esc(f.key)}" value="${esc(val)}" />`;
}

async function loadPlugins() {
  const res = await fetch("/api/plugins");
  const data = await res.json();
  const listEl = document.getElementById("pluginList");
  listEl.innerHTML = (data.plugins || []).map(p => {
    const trigs = (p.triggers || []).map(t => `<span class="chip">${esc(t)}</span>`).join("");
    const plats = (p.platforms || []).map(pl => `<span class="chip">${esc(pl)}</span>`).join("");
    const fields = (p.settingsSchema || []).map(f => `
      <div class="row">
        <div><div class="lbl">${esc(f.label)}</div><div class="desc">${esc(f.description || "")}</div></div>
        ${renderFieldInput(p, f)}
      </div>
    `).join("");
    const panelHtml = (p.settingsPanel && p.settingsPanel.html)
      ? `<div class="plugin-fields">${p.settingsPanel.html}</div>` : "";
    const removeBtn = p.origin === "user"
      ? `<button class="btn btn-danger" data-remove="${esc(p.id)}" style="margin-left:10px;">移除</button>` : "";
    return `
      <div class="card">
        <div class="row">
          <div>
            <div class="lbl">${esc(p.name)} <small style="color:var(--muted);">v${esc(p.version)} · ${p.origin === "builtin" ? "内置" : "便携插件"}</small></div>
            <div class="desc">${esc(p.description || "")}</div>
            <div class="chips">${trigs}${plats}</div>
          </div>
          <div style="display:flex;align-items:center;">
            <input type="checkbox" data-toggle="${esc(p.id)}" ${p.enabled ? "checked" : ""} />
            ${removeBtn}
          </div>
        </div>
        ${fields ? `<div class="plugin-fields">${fields}</div>` : ""}
        ${panelHtml}
      </div>
    `;
  }).join("");

  listEl.querySelectorAll("[data-toggle]").forEach(el => {
    el.onchange = async () => {
      await fetch("/api/plugins/toggle", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ id: el.dataset.toggle, enabled: el.checked })
      });
      toast("插件状态已更新");
    };
  });
  listEl.querySelectorAll("[data-remove]").forEach(el => {
    el.onclick = async () => {
      await fetch("/api/plugins/remove", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ id: el.dataset.remove })
      });
      toast("插件已移除");
      loadPlugins();
    };
  });
  listEl.querySelectorAll("[data-pid]").forEach(el => {
    el.onchange = async () => {
      const val = el.type === "checkbox" ? el.checked : (el.type === "number" ? Number(el.value) : el.value);
      await fetch("/api/plugins/settings", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ id: el.dataset.pid, values: { [el.dataset.key]: val } })
      });
      toast("插件配置已保存");
    };
  });
}

document.getElementById("instFilePicker").onchange = async (e) => {
  const file = e.target.files && e.target.files[0];
  if (!file) return;
  document.getElementById("instFileName").value = file.name;
  document.getElementById("instCode").value = await file.text();
};

document.getElementById("instBtn").onclick = async () => {
  const fileName = document.getElementById("instFileName").value.trim();
  const code = document.getElementById("instCode").value;
  const res = await fetch("/api/plugins/install", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ fileName, code })
  });
  const out = await res.json();
  if (out.ok) {
    document.getElementById("instCode").value = "";
    toast("插件安装成功");
    loadPlugins();
  } else {
    toast(out.error || "安装失败");
  }
};

loadSettings();
loadPlugins();
</script>
</body>
</html>
)NEXIME_HTML";

} // namespace nexime::server
