import type { PluginSettingField, PluginSettingValue } from "@nexime/sdk";
import type { CoreSettingsState, PluginItemState } from "./settings_bridge";

function detectBrowserLang(): "zh" | "en" | "ja" {
  if (typeof navigator === "undefined") return "zh";
  const lang = String(navigator.language || "").toLowerCase();
  if (!lang || lang.startsWith("zh")) return "zh";
  if (lang.startsWith("ja")) return "ja";
  return "en";
}

function uiTr(zh: string, en: string, ja: string = en): string {
  const lang = detectBrowserLang();
  if (lang === "zh") return zh;
  if (lang === "ja") return ja;
  return en;
}

export function hydrateSettingsBrandHeader(): void {
  if (typeof document === "undefined" || !document.head) return;

  const brandEl = document.querySelector<HTMLElement>(".nx-topbar .nx-brand");
  if (brandEl && brandEl.dataset.nxBrandHydrated !== "1") {
    brandEl.dataset.nxBrandHydrated = "1";
    const titleEl = brandEl.querySelector<HTMLElement>(".nx-title");
    if (titleEl) {
      titleEl.textContent = uiTr(
        "NexIME 千韵 · 设置与跨端插件中心",
        "NexIME · Settings & Cross-Platform Plugins",
        "NexIME · 設定とクロスプラットフォーム拡張"
      );
    }
  }
}

if (typeof document !== "undefined") {
  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", () => queueMicrotask(hydrateSettingsBrandHeader), { once: true });
  } else {
    queueMicrotask(hydrateSettingsBrandHeader);
  }
}

export function renderGeneralSectionHtml(coreState: CoreSettingsState): string {
  hydrateSettingsBrandHeader();
  if (coreState.fcitxManaged) {
    return '<div class="nx-card"><h2 class="nx-card-title">由 Fcitx5 管理输入法设置</h2><p class="nx-card-desc">请打开 Fcitx5 配置 → Nexime → 配置。也可通过状态菜单中的「云拼音」快速开关。</p></div>';
  }

  const schemasHtml = coreState.schemas
    .map((s) => {
      const active = s.id === coreState.schemaId;
      return `
        <button type="button" class="nx-schema-item ${active ? "active" : ""}" data-schema-id="${esc(s.id)}">
          <div class="nx-schema-head">
            <span>${esc(s.name)}</span>
            <span class="nx-chip">${active ? "✓ 当前" : esc(s.shortName)}</span>
          </div>
          <div class="nx-schema-desc">${esc(s.description)}</div>
        </button>
      `;
    })
    .join("");

  const scalePct = Math.round(coreState.uiScale * 100);

  return `
    <div class="nx-card">
      <h2 class="nx-card-title">拼音与双拼输入方案 (Input Schemas)</h2>
      <p class="nx-card-desc">点击即刻切换并持久化，全拼、五种主流双拼与驰笔整句跨端一致。</p>
      <div class="nx-schema-grid">${schemasHtml}</div>
    </div>

    <div class="nx-card">
      <h2 class="nx-card-title">候选栏与纠错偏好 (Engine & Candidate Panel)</h2>
      <p class="nx-card-desc">调整邻键纠错、候选排列方向、每页候选个数与界面缩放倍率。</p>

      <div class="nx-setting-row">
        <div>
          <div class="nx-setting-label">邻键纠错与模糊音容错 (Typo-Tolerant)</div>
          <div class="nx-setting-hint">开启后自动纠正 QWERTY 邻键误触并联动 Qwen3 语境重排</div>
        </div>
        <label class="nx-switch">
          <input type="checkbox" id="nx-core-typo" ${coreState.typoTolerant ? "checked" : ""} />
          <span class="nx-slider"></span>
        </label>
      </div>

      <div class="nx-setting-row">
        <div>
          <div class="nx-setting-label">中文输出字形集中转换 (Chinese Output Script)</div>
          <div class="nx-setting-hint">在候选与上屏出口基于 OpenCC 统一归一化，防止端侧/云端模型自由混出简繁体</div>
        </div>
        <div class="nx-control-inline">
          <select id="nx-core-output-script" class="nx-select">
            <option value="simplified" ${coreState.outputScript !== "traditional" ? "selected" : ""}>简体中文 (Simplified)</option>
            <option value="traditional" ${coreState.outputScript === "traditional" ? "selected" : ""}>繁體中文 (Traditional)</option>
          </select>
        </div>
      </div>

      ${coreState.platform !== "android" && coreState.cloudPinyin ? `
      <div class="nx-setting-row">
        <div>
          <div class="nx-setting-label">云拼音（异步候选）</div>
          <div class="nx-setting-hint">将当前拼音发送给选定供应商，不发送上下文；密码和敏感输入时自动停用。</div>
        </div>
        <div class="nx-control-inline">
          <input type="checkbox" id="nx-cloud-pinyin" aria-label="启用云拼音" ${coreState.cloudPinyin.enabled ? "checked" : ""} />
          <select id="nx-cloud-provider" class="nx-select" aria-label="云拼音供应商" ${!coreState.cloudPinyin.enabled ? "disabled" : ""}>
            ${Object.entries({ auto: "自动（百度 → Bing → Google）", baidu: "百度", bing: "Bing", google: "Google" }).map(([value, label]) =>
              `<option value="${value}" ${value === coreState.cloudPinyin.provider ? "selected" : ""}>${label}</option>`).join("")}
          </select>
        </div>
      </div>` : ""}

      ${coreState.platform === "linux" && coreState.qwenDevice ? `
      <div class="nx-setting-row">
        <div>
          <div class="nx-setting-label">AI 推理设备</div>
          <div class="nx-setting-hint">仅影响本地 Qwen 拼音模型。CPU 省显存；GPU 需要可用的 GPU 后端。下次使用模型时生效。</div>
        </div>
        <div class="nx-control-inline">
          <select id="nx-qwen-device" class="nx-select" aria-label="AI 推理设备">
            <option value="cpu" ${coreState.qwenDevice === "cpu" ? "selected" : ""}>CPU（mmap，省显存）</option>
            <option value="gpu" ${coreState.qwenDevice === "gpu" ? "selected" : ""}>GPU</option>
          </select>
        </div>
      </div>` : ""}

      <div class="nx-setting-row">
        <div>
          <div class="nx-setting-label">默认候选面板布局 (Candidate Layout)</div>
          <div class="nx-setting-hint">桌面端推荐横排紧凑，触屏与大屏可选竖排或宫格</div>
        </div>
        <div class="nx-control-inline">
          <select id="nx-core-layout" class="nx-select">
            <option value="horizontal" ${coreState.layout === "horizontal" ? "selected" : ""}>横排紧凑 (Horizontal)</option>
            <option value="vertical" ${coreState.layout === "vertical" ? "selected" : ""}>竖排列表 (Vertical)</option>
            <option value="grid" ${coreState.layout === "grid" ? "selected" : ""}>多列宫格 (Grid)</option>
          </select>
        </div>
      </div>

      <div class="nx-setting-row">
        <div>
          <div class="nx-setting-label">每页候选词数量 (Page Size: <span id="nx-pagesize-val">${coreState.pageSize}</span>)</div>
          <div class="nx-setting-hint">支持 3 - 10 个数字快捷键选词</div>
        </div>
        <div class="nx-control-inline">
          <input type="range" id="nx-core-pagesize" min="3" max="10" step="1" value="${coreState.pageSize}" />
        </div>
      </div>

      <div class="nx-setting-row">
        <div>
          <div class="nx-setting-label">界面缩放比例 (UI Scale: <span id="nx-uiscale-val">${scalePct}%</span>)</div>
          <div class="nx-setting-hint">范围 75% – 150%，适配高分屏与移动端可读性</div>
        </div>
        <div class="nx-control-inline">
          <input type="range" id="nx-core-uiscale" min="0.75" max="1.5" step="0.05" value="${coreState.uiScale}" />
        </div>
      </div>
    </div>
  `;
}

export const TYPESCRIPT_SDK_TEMPLATE = `import { definePlugin } from "@nexime/sdk";

// 开发态 TypeScript 插件源码 (.ts)
// 桌面端可直接热加载；运行 \`bun run cli plugin bundle my_plugin.ts\` 可打包为三端通用 .nexplugin.js！
export default definePlugin({
  id: "quick_memo_ts",
  name: "跨端快捷便签 (TS SDK)",
  version: "1.0.0",
  platforms: ["linux", "windows", "android"],
  triggers: ["/memo"],
  settings: [
    { key: "signature", label: "签名内容", type: "string", default: "Sent via Nexime SDK" },
  ],
  translators: [
    {
      name: "memo_ts_translator",
      mode: "sync",
      translate(ctx) {
        if (!ctx.rawInput.startsWith("/memo")) return [];
        const text = String(ctx.pluginSettings?.signature || "Sent via Nexime SDK");
        return [{ id: "m1", text, comment: "TS SDK", score: 210, source: "quick_memo_ts" }];
      },
    },
  ],
});
`;

export function esc(s: string): string {
  return s
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}

export function platformLabel(p: string): string {
  if (p === "android") return "Android";
  if (p === "windows") return "Windows";
  return "Linux";
}

export function renderSettingFieldHtml(
  pluginId: string,
  f: PluginSettingField,
  val: PluginSettingValue
): string {
  const attrKey = `data-pfield-plugin="${esc(pluginId)}" data-pfield-key="${esc(f.key)}" data-pfield-type="${esc(f.type)}"`;

  if (f.type === "boolean") {
    return `
      <div class="nx-setting-row">
        <div>
          <div class="nx-setting-label">${esc(f.label)}</div>
          ${f.description ? `<div class="nx-setting-hint">${esc(f.description)}</div>` : ""}
        </div>
        <label class="nx-switch">
          <input type="checkbox" ${attrKey} ${val === true ? "checked" : ""} />
          <span class="nx-slider"></span>
        </label>
      </div>
    `;
  }

  if (f.type === "select") {
    const opts = (f.options ?? [])
      .map(
        (o) =>
          `<option value="${esc(o.value)}" ${String(val) === o.value ? "selected" : ""}>${esc(o.label)}</option>`
      )
      .join("");
    return `
      <div class="nx-setting-row">
        <div>
          <div class="nx-setting-label">${esc(f.label)}</div>
          ${f.description ? `<div class="nx-setting-hint">${esc(f.description)}</div>` : ""}
        </div>
        <select class="nx-select" ${attrKey}>${opts}</select>
      </div>
    `;
  }

  if (f.type === "number") {
    const numVal = typeof val === "number" ? val : Number(f.default) || 0;
    const minAttr = f.min !== undefined ? `min="${f.min}"` : "";
    const maxAttr = f.max !== undefined ? `max="${f.max}"` : "";
    const stepAttr = f.step !== undefined ? `step="${f.step}"` : "";
    return `
      <div class="nx-setting-row">
        <div>
          <div class="nx-setting-label">${esc(f.label)}</div>
          ${f.description ? `<div class="nx-setting-hint">${esc(f.description)}</div>` : ""}
        </div>
        <div class="nx-control-inline">
          ${
            f.min !== undefined && f.max !== undefined
              ? `<input type="range" ${minAttr} ${maxAttr} ${stepAttr} value="${numVal}" data-range-sync="${esc(pluginId)}:${esc(f.key)}" />`
              : ""
          }
          <input type="number" class="nx-input" style="width:88px;" ${minAttr} ${maxAttr} ${stepAttr} value="${numVal}" ${attrKey} />
        </div>
      </div>
    `;
  }

  if (f.type === "color") {
    const hex = typeof val === "string" && val.startsWith("#") ? val : "#3b82f6";
    return `
      <div class="nx-setting-row">
        <div>
          <div class="nx-setting-label">${esc(f.label)}</div>
          ${f.description ? `<div class="nx-setting-hint">${esc(f.description)}</div>` : ""}
        </div>
        <div class="nx-control-inline">
          <input type="color" value="${esc(hex.slice(0, 7))}" data-color-picker="${esc(pluginId)}:${esc(f.key)}" style="width:38px;height:34px;border:none;background:none;cursor:pointer;" />
          <input type="text" class="nx-input" style="width:108px;font-family:monospace;" value="${esc(hex)}" ${attrKey} />
        </div>
      </div>
    `;
  }

  if (f.type === "secret") {
    return `
      <div class="nx-field-stack">
        <div>
          <div class="nx-setting-label">${esc(f.label)}</div>
          ${f.description ? `<div class="nx-setting-hint">${esc(f.description)}</div>` : ""}
        </div>
        <div style="display:flex;gap:8px;">
          <input type="password" class="nx-input" style="flex:1;" value="${esc(String(val ?? ""))}" placeholder="${esc(f.placeholder || "")}" ${attrKey} />
          <button type="button" class="nx-btn" data-toggle-secret="${esc(pluginId)}:${esc(f.key)}">显示</button>
        </div>
      </div>
    `;
  }

  if (f.type === "textarea") {
    return `
      <div class="nx-field-stack">
        <div>
          <div class="nx-setting-label">${esc(f.label)}</div>
          ${f.description ? `<div class="nx-setting-hint">${esc(f.description)}</div>` : ""}
        </div>
        <textarea class="nx-textarea" placeholder="${esc(f.placeholder || "")}" ${attrKey}>${esc(String(val ?? ""))}</textarea>
      </div>
    `;
  }

  return `
    <div class="nx-field-stack">
      <div>
        <div class="nx-setting-label">${esc(f.label)}</div>
        ${f.description ? `<div class="nx-setting-hint">${esc(f.description)}</div>` : ""}
      </div>
      <input type="text" class="nx-input" value="${esc(String(val ?? ""))}" placeholder="${esc(f.placeholder || "")}" ${attrKey} />
    </div>
  `;
}

export function renderPluginDrawerHtml(
  p: PluginItemState,
  draft: Record<string, PluginSettingValue>
): string {
  const grouped = new Map<string, PluginSettingField[]>();
  for (const f of p.settingsSchema) {
    const g = f.group || "插件参数设置";
    const arr = grouped.get(g) ?? [];
    arr.push(f);
    grouped.set(g, arr);
  }

  let fieldsHtml = "";
  if (p.settingsSchema.length === 0 && !p.settingsPanel) {
    fieldsHtml = `<div class="nx-setting-hint">该插件无需额外参数配置，开箱即用。Hooks: ${esc(p.hooks.join(", ") || "none")}</div>`;
  } else {
    for (const [groupName, fields] of grouped.entries()) {
      fieldsHtml += `<div class="nx-group-title">${esc(groupName)}</div>`;
      for (const f of fields) {
        fieldsHtml += renderSettingFieldHtml(p.id, f, draft[f.key] ?? f.default);
      }
    }
  }

  const customPanelHtml = p.settingsPanel
    ? `
      <div class="nx-custom-panel" data-custom-panel-for="${esc(p.id)}">
        ${p.settingsPanel.css ? `<style>${p.settingsPanel.css}</style>` : ""}
        ${p.settingsPanel.title ? `<div class="nx-group-title" style="margin-top:0;">${esc(p.settingsPanel.title)}</div>` : ""}
        <div>${p.settingsPanel.html}</div>
      </div>
    `
    : "";

  const actionButtons =
    p.settingsSchema.length > 0 || p.settingsPanel
      ? `
        <div style="display:flex;gap:8px;justify-content:flex-end;margin-top:14px;">
          <button type="button" class="nx-btn" data-reset-plugin="${esc(p.id)}">恢复默认</button>
          <button type="button" class="nx-btn primary" data-save-plugin="${esc(p.id)}">保存插件设置</button>
        </div>
      `
      : "";

  return `
    <div class="nx-drawer" data-drawer-plugin="${esc(p.id)}">
      ${fieldsHtml}
      ${customPanelHtml}
      ${actionButtons}
    </div>
  `;
}

export function renderPluginCardHtml(
  p: PluginItemState,
  isOpen: boolean,
  draft: Record<string, PluginSettingValue>
): string {
  const hasSettings = p.settingsSchema.length > 0 || Boolean(p.settingsPanel);
  const platChips = p.platforms
    .map((pl) => `<span class="nx-chip">${esc(platformLabel(pl))}</span>`)
    .join("");
  const trigChips = p.triggers
    .map((t) => `<span class="nx-chip trigger">${esc(t)}</span>`)
    .join("");

  return `
    <div class="nx-plugin-card ${p.enabled ? "" : "disabled"}" id="plugin-${esc(p.id)}">
      <div class="nx-plugin-top">
        <div style="flex:1;min-width:0;">
          <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap;">
            <strong style="font-size:15px;">${esc(p.name)}</strong>
            <span class="nx-chip">v${esc(p.version)}</span>
            <span class="nx-badge ${p.origin === "user" ? "success" : "muted"}" style="padding:2px 8px;font-size:11px;">
              ${p.origin === "user" ? "跨端用户插件" : "内置"}
            </span>
            ${p.reloadCount > 0 ? `<span class="nx-chip">热重载 ×${p.reloadCount}</span>` : ""}
          </div>
          <div style="font-size:12.5px;color:var(--nx-text-muted);margin-top:4px;">${esc(p.description || p.id)}</div>
          <div class="nx-plugin-chips">
            <span class="nx-chip">id: ${esc(p.id)}</span>
            ${platChips}
            ${trigChips}
          </div>
          ${p.error ? `<div style="color:var(--nx-danger);font-size:12px;margin-top:6px;">加载错误: ${esc(p.error)}</div>` : ""}
        </div>

        <div style="display:flex;align-items:center;gap:8px;flex-shrink:0;">
          ${
            hasSettings
              ? `<button type="button" class="nx-btn ${isOpen ? "primary" : ""}" data-open-settings="${esc(p.id)}">
                   插件设置 (${p.settingsSchema.length})
                 </button>`
              : `<button type="button" class="nx-btn ${isOpen ? "primary" : ""}" data-open-settings="${esc(p.id)}">详情</button>`
          }
          ${
            p.origin === "user"
              ? `<button type="button" class="nx-btn danger" data-remove-plugin="${esc(p.id)}">卸载</button>`
              : ""
          }
          <label class="nx-switch" title="启用或停用该插件">
            <input type="checkbox" data-toggle-plugin="${esc(p.id)}" ${p.enabled ? "checked" : ""} />
            <span class="nx-slider"></span>
          </label>
        </div>
      </div>
      ${isOpen ? renderPluginDrawerHtml(p, draft) : ""}
    </div>
  `;
}
