import { definePlugin, type RichCandidate } from "@nexime/sdk";

const KAOMOJI_ITEMS: Array<{ text: string; label: string }> = [
  { text: "(｡･ω･｡)ﾉ♡", label: "比心问候" },
  { text: "ヾ(≧▽≦*)o", label: "开心欢呼" },
  { text: "(╯°□°）╯︵ ┻━┻", label: "掀桌暴走" },
  { text: "┬─┬ノ( º _ ºノ)", label: "摆好桌子" },
  { text: "(づ￣ 3￣)づ", label: "抱抱亲亲" },
  { text: "∑(っ°Д°;)っ", label: "大吃一惊" },
];

const MATH_SYMBOLS = ["α", "β", "γ", "δ", "λ", "π", "∑", "∫", "∞", "≈", "≠", "≤", "≥", "→", "⇒"];

function escapeHtml(s: string): string {
  return s
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

export default definePlugin({
  id: "kaomoji",
  name: "颜文字与数学符号面板",
  version: "1.0.0",
  author: "Nexime Team",
  platforms: ["linux", "windows", "android"],
  triggers: ["/emo", "/sym"],
  description: "支持 /emo 或 /sym 快速挑选颜文字与希腊数学符号芯片",
  translators: [
    {
      name: "kaomoji_translator",
      mode: "sync",
      priority: 85,
      translate(ctx): RichCandidate[] {
        const seg = ctx.segments[0];
        if (
          !seg ||
          seg.tag !== "command" ||
          (seg.commandName !== "emo" && seg.commandName !== "sym")
        ) {
          return [];
        }

        const chipsHtml = MATH_SYMBOLS.map(
          (sym) =>
            `<button data-nexime-commit="${escapeHtml(sym)}" style="background:rgba(99,102,241,0.2);border:1px solid rgba(129,140,248,0.4);color:#e0e7ff;border-radius:6px;padding:3px 8px;cursor:pointer;font-size:13px;">${escapeHtml(sym)}</button>`
        ).join("");

        const html = `
          <div style="font-family:system-ui,sans-serif;background:rgba(15,23,42,0.95);border:1px solid rgba(148,163,184,0.25);border-radius:12px;padding:10px 12px;color:#f8fafc;">
            <div style="font-size:11px;color:#94a3b8;margin-bottom:6px;">点击数学符号直接上屏</div>
            <div style="display:flex;flex-wrap:wrap;gap:5px;">${chipsHtml}</div>
          </div>
        `;

        return KAOMOJI_ITEMS.map((k, idx) => ({
          id: `kao_${idx}`,
          text: k.text,
          comment: k.label,
          badges: [{ text: "颜文字", tone: "accent" }],
          score: 190 - idx,
          source: "kaomoji",
          rich:
            idx === 0
              ? {
                  kind: "html",
                  placement: "preview",
                  pinned: true,
                  html,
                }
              : undefined,
        }));
      },
    },
  ],
});
