import { definePlugin, type RichCandidate } from "@nexime/sdk";
import {
  getActivePluginDiagnostics,
  getTotalHotReloadCount,
} from "../plugin_host";
import { applySessionPreference, getGlobalSessionManager } from "../session";

function escapeHtml(s: string): string {
  return s
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

function getSettingsUrl(): string {
  const origin = (process.env.NEXIME_PUBLIC_ORIGIN || "http://127.0.0.1:18990")
    .trim()
    .replace(/\/+$/, "");
  return `${origin}/settings`;
}

function tryOpenBrowserNonBlocking(url: string): void {
  try {
    if (process.platform === "win32") {
      const p = Bun.spawn(["cmd", "/c", "start", "", url], {
        stdout: "ignore",
        stderr: "ignore",
      });
      p.unref?.();
    } else if (process.platform === "darwin") {
      const p = Bun.spawn(["open", url], { stdout: "ignore", stderr: "ignore" });
      p.unref?.();
    } else if (process.env.DISPLAY || process.env.WAYLAND_DISPLAY) {
      const p = Bun.spawn(["xdg-open", url], { stdout: "ignore", stderr: "ignore" });
      p.unref?.();
    }
  } catch {
    // Headless or browser launcher absent — safe no-op
  }
}

const SCHEMA_CSS = `
.nx-sys-panel {
  font-family: system-ui, -apple-system, sans-serif;
  background: rgba(24, 26, 31, 0.96);
  border: 1px solid rgba(255, 255, 255, 0.14);
  border-radius: 8px;
  padding: 8px 10px;
  color: #f8fafc;
  min-width: 240px;
}
.nx-plg-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 4px 0;
  border-bottom: 1px solid rgba(148, 163, 184, 0.14);
  font-size: 11.5px;
}
.nx-plg-row:last-child {
  border-bottom: none;
}
.nx-pill {
  font-size: 10px;
  padding: 1px 5px;
  border-radius: 999px;
  background: rgba(47, 101, 245, 0.25);
  color: #bfdbfe;
}
.nx-pill-user {
  background: rgba(16, 185, 129, 0.22);
  color: #6ee7b7;
}
.nx-pill-off {
  background: rgba(148, 163, 184, 0.18);
  color: #94a3b8;
}
`;

export default definePlugin({
  id: "schema_cmd",
  name: "输入方案与插件控制台",
  version: "1.2.0",
  author: "Nexime Team",
  platforms: ["linux", "windows", "android"],
  triggers: ["/schema", "/ui", "/plugins", "/settings"],
  description:
    "提供 F4 / /schema 切换双拼与全拼方案、/ui 缩放调节及 /settings / /plugins 跨平台设置与插件中心入口",
  translators: [
    {
      name: "schema_and_plugins_translator",
      mode: "sync",
      priority: 96,
      translate(ctx): RichCandidate[] {
        const seg = ctx.segments[0];
        if (!seg || seg.tag !== "command") return [];

        if (seg.commandName === "schema") {
          const mgr = getGlobalSessionManager();
          const currentSchema = ctx.schemaId || mgr?.defaultSchemaId || "microsoft";
          const typoEnabled = ctx.typoTolerant;

          const schemaItems: Array<{ id: string; label: string }> = [
            { id: "microsoft", label: "微软双拼" },
            { id: "xiaohe", label: "小鹤双拼" },
            { id: "ziranma", label: "自然码双拼" },
            { id: "sogou", label: "搜狗双拼" },
            { id: "moqi", label: "墨奇双拼" },
            { id: "quanpin", label: "全拼" },
            { id: "chiboard", label: "全拼整句 (驰笔实验)" },
          ];

          const out: RichCandidate[] = schemaItems.map((item, idx) => {
            const active = item.id === currentSchema;
            return {
              id: `schema_opt_${item.id}`,
              text: item.label,
              displayText: `${active ? "✓ " : ""}${item.label}`,
              comment: active ? "当前" : "",
              score: 200 - idx,
              source: "schema_cmd",
              action: {
                type: "plugin_action",
                pluginId: "schema_cmd",
                actionId: "set_schema",
                payload: { schemaId: item.id },
              },
            };
          });

          out.push({
            id: "schema_toggle_typo",
            text: `纠错:${typoEnabled ? "开" : "关"}`,
            comment: "切换",
            score: 185,
            source: "schema_cmd",
            action: {
              type: "plugin_action",
              pluginId: "schema_cmd",
              actionId: "toggle_typo",
            },
          });

          return out;
        }

        if (seg.commandName === "ui") {
          const mgr = getGlobalSessionManager();
          const curScale = mgr?.defaultUiScale ?? 1.0;
          const opts = [
            { scale: 0.88, label: "极简迷你 88%" },
            { scale: 1.0, label: "标准紧凑 100%" },
            { scale: 1.12, label: "舒适放大 112%" },
          ];
          return opts.map((o, idx) => {
            const active = Math.abs(curScale - o.scale) < 0.02;
            return {
              id: `ui_scale_${o.scale}`,
              text: o.label,
              displayText: `${active ? "✓ " : ""}${o.label}`,
              score: 200 - idx,
              source: "schema_cmd",
              action: {
                type: "plugin_action",
                pluginId: "schema_cmd",
                actionId: "set_ui_scale",
                payload: { uiScale: o.scale },
              },
            };
          });
        }

        if (seg.commandName === "settings" || seg.commandName === "plugins") {
          if (getGlobalSessionManager()?.peek(ctx.ic)?.fromFcitx) {
            return [{
              id: "fcitx_settings_help",
              text: "请在 Fcitx5 配置工具中配置 Nexime",
              score: 220,
              source: "schema_cmd",
              action: { type: "plugin_action", pluginId: "schema_cmd", actionId: "dismiss_settings_help" },
            }];
          }
          const plugins = getActivePluginDiagnostics();
          const enabledCount = plugins.filter((p) => p.enabled !== false).length;
          const totalReloads = getTotalHotReloadCount();
          const settingsUrl = getSettingsUrl();

          const rowsHtml = plugins
            .map(
              (p) => `
              <div class="nx-plg-row">
                <div>
                  <span style="font-weight:600;color:${p.enabled !== false ? "#f1f5f9" : "#64748b"};">${escapeHtml(p.name)}</span>
                  <span style="font-size:10px;color:#8e95a2;margin-left:4px;">v${escapeHtml(p.version)}</span>
                </div>
                <div style="display:flex;gap:4px;align-items:center;">
                  <span class="nx-pill ${p.enabled !== false ? "" : "nx-pill-off"}">
                    ${p.enabled !== false ? "已启用" : "已停用"}
                  </span>
                  <span class="nx-pill ${p.origin === "user" ? "nx-pill-user" : ""}">
                    ${p.origin === "user" ? "跨端用户" : "内置"}
                  </span>
                  ${p.reloadCount > 0 ? `<span class="nx-pill">↻${p.reloadCount}</span>` : ""}
                </div>
              </div>
            `
            )
            .join("");

          const html = `
            <div class="nx-sys-panel">
              <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:4px;">
                <span style="font-size:12px;font-weight:700;color:#93c5fd;">跨平台设置与插件中心 (${enabledCount}/${plugins.length} 启用)</span>
                <span class="nx-pill">热重载 ${totalReloads}</span>
              </div>
              <div style="font-size:11px;color:#a5b4fc;margin-bottom:6px;font-family:monospace;">${escapeHtml(settingsUrl)}</div>
              <div>${rowsHtml}</div>
            </div>
          `;

          const openCand: RichCandidate = {
            id: "open_settings_center",
            text: settingsUrl,
            displayText: `打开设置与插件中心 (${settingsUrl})`,
            comment: `${enabledCount}/${plugins.length} 插件已启用`,
            badges: [{ text: "设置中心", tone: "accent" }],
            score: 220,
            source: "schema_cmd",
            action: {
              type: "plugin_action",
              pluginId: "schema_cmd",
              actionId: "open_settings",
              payload: { url: settingsUrl },
            },
            rich: {
              kind: "html",
              placement: "preview",
              pinned: true,
              html,
              css: SCHEMA_CSS,
            },
          };

          if (seg.commandName === "settings") {
            return [
              openCand,
              {
                id: "copy_settings_url",
                text: settingsUrl,
                displayText: `上屏地址: ${settingsUrl}`,
                comment: "回车直接上屏 URL",
                score: 210,
                source: "schema_cmd",
              },
            ];
          }

          return [
            openCand,
            ...plugins.map((p, idx) => ({
              id: `plg_info_${p.id}`,
              text: `${p.name} (${p.id}@${p.version})`,
              displayText: `${p.enabled !== false ? "●" : "○"} ${p.name}`,
              comment: `${p.origin === "user" ? "USER" : "CORE"}${p.settingsSchema?.length ? ` · ${p.settingsSchema.length}项配置` : ""}`,
              score: 205 - idx,
              source: "schema_cmd",
              action: {
                type: "plugin_action" as const,
                pluginId: "schema_cmd",
                actionId: "open_settings",
                payload: { url: `${settingsUrl}#plugin-${encodeURIComponent(p.id)}` },
              },
            })),
          ];
        }

        return [];
      },
    },
  ],
  onAction(ctx) {
    if (ctx.actionId === "set_schema") {
      const schemaId = String(ctx.payload?.schemaId || "microsoft");
      applySessionPreference(ctx.ic, { schemaId });
      ctx.replaceInput("");
    } else if (ctx.actionId === "toggle_typo") {
      applySessionPreference(ctx.ic, { toggleTypoTolerant: true });
      ctx.replaceInput("");
    } else if (ctx.actionId === "set_ui_scale") {
      const uiScale = Number(ctx.payload?.uiScale || 1.0);
      applySessionPreference(ctx.ic, { uiScale });
      ctx.replaceInput("");
    } else if (ctx.actionId === "dismiss_settings_help") {
      ctx.replaceInput("");
    } else if (ctx.actionId === "open_settings") {
      if (getGlobalSessionManager()?.peek(ctx.ic)?.fromFcitx) {
        ctx.replaceInput("");
        return;
      }
      const url =
        typeof ctx.payload?.url === "string" && ctx.payload.url.startsWith("http")
          ? ctx.payload.url
          : getSettingsUrl();
      tryOpenBrowserNonBlocking(url);
      ctx.replaceInput("");
    }
  },
});
