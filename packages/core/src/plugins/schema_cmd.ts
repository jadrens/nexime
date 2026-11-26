import { definePlugin, type RichCandidate } from "@nexime/sdk";
import {
  getActivePluginDiagnostics,
  getTotalHotReloadCount,
} from "../plugin_host";
import { SCHEMAS } from "../schemas";
import { applySessionPreference, getGlobalSessionManager } from "../session";

function escapeHtml(s: string): string {
  return s
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

const SCHEMA_CSS = `
.nx-sys-panel {
  font-family: system-ui, -apple-system, sans-serif;
  background: rgba(24, 26, 31, 0.96);
  border: 1px solid rgba(255, 255, 255, 0.14);
  border-radius: 8px;
  padding: 8px 10px;
  color: #f8fafc;
  min-width: 210px;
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
`;

export default definePlugin({
  id: "schema_cmd",
  name: "输入方案与插件控制台",
  version: "1.1.0",
  description: "提供 F4 / /schema 切换双拼与全拼方案、/ui 缩放调节及 /plugins 热重载面板",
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

        if (seg.commandName === "plugins") {
          const plugins = getActivePluginDiagnostics();
          const totalReloads = getTotalHotReloadCount();

          const rowsHtml = plugins
            .map(
              (p) => `
              <div class="nx-plg-row">
                <div>
                  <span style="font-weight:600;color:#f1f5f9;">${escapeHtml(p.name)}</span>
                  <span style="font-size:10px;color:#8e95a2;margin-left:4px;">v${escapeHtml(p.version)}</span>
                </div>
                <div style="display:flex;gap:4px;align-items:center;">
                  <span class="nx-pill ${p.origin === "user" ? "nx-pill-user" : ""}">
                    ${p.origin === "user" ? "用户热加载" : "内置"}
                  </span>
                  ${
                    p.reloadCount > 0
                      ? `<span class="nx-pill">↻${p.reloadCount}</span>`
                      : ""
                  }
                </div>
              </div>
            `
            )
            .join("");

          const html = `
            <div class="nx-sys-panel">
              <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:6px;">
                <span style="font-size:12px;font-weight:700;color:#93c5fd;">TS 插件引擎 (${plugins.length})</span>
                <span class="nx-pill">热重载 ${totalReloads}</span>
              </div>
              <div>${rowsHtml}</div>
            </div>
          `;

          return plugins.map((p, idx) => ({
            id: `plg_info_${p.id}`,
            text: `${p.name} (${p.id}@${p.version})`,
            displayText: `${p.name}`,
            comment: p.origin === "user" ? "USER" : "CORE",
            score: 200 - idx,
            source: "schema_cmd",
            action: { type: "noop" },
            rich:
              idx === 0
                ? {
                    kind: "html",
                    placement: "preview",
                    pinned: true,
                    html,
                    css: SCHEMA_CSS,
                  }
                : undefined,
          }));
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
    }
  },
});
