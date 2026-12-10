import { readFile } from "node:fs/promises";
import { definePlugin, type RichCandidate } from "@nexime/sdk";

function escapeHtml(s: string): string {
  return s
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

interface ParsedColor {
  r: number;
  g: number;
  b: number;
  hex: string;
  rgbStr: string;
  hslStr: string;
  tailwindHint: string;
}

const NAMED_COLORS: Record<string, string> = {
  indigo: "#4f46e5",
  violet: "#7c3aed",
  emerald: "#10b981",
  rose: "#f43f5e",
  sky: "#0ea5e9",
  amber: "#f59e0b",
  coral: "#ff7f50",
  cyan: "#06b6d4",
  teal: "#14b8a6",
  pink: "#ec4899",
  red: "#ef4444",
  blue: "#3b82f6",
  green: "#22c55e",
  slate: "#64748b",
};

const TAILWIND_PALETTE: Array<{ name: string; r: number; g: number; b: number }> = [
  { name: "indigo-600", r: 79, g: 70, b: 229 },
  { name: "violet-600", r: 124, g: 58, b: 237 },
  { name: "blue-500", r: 59, g: 130, b: 246 },
  { name: "sky-500", r: 14, g: 165, b: 233 },
  { name: "emerald-500", r: 16, g: 185, b: 129 },
  { name: "amber-500", r: 245, g: 158, b: 11 },
  { name: "rose-500", r: 244, g: 63, b: 94 },
  { name: "pink-500", r: 236, g: 72, b: 153 },
  { name: "slate-800", r: 30, g: 41, b: 59 },
];

function rgbToHsl(r: number, g: number, b: number): [number, number, number] {
  const rn = r / 255;
  const gn = g / 255;
  const bn = b / 255;
  const max = Math.max(rn, gn, bn);
  const min = Math.min(rn, gn, bn);
  let h = 0;
  let s = 0;
  const l = (max + min) / 2;
  if (max !== min) {
    const d = max - min;
    s = l > 0.5 ? d / (2 - max - min) : d / (max + min);
    switch (max) {
      case rn:
        h = (gn - bn) / d + (gn < bn ? 6 : 0);
        break;
      case gn:
        h = (bn - rn) / d + 2;
        break;
      default:
        h = (rn - gn) / d + 4;
        break;
    }
    h /= 6;
  }
  return [Math.round(h * 360), Math.round(s * 100), Math.round(l * 100)];
}

function hslToRgb(h: number, s: number, l: number): [number, number, number] {
  const sn = s / 100;
  const ln = l / 100;
  const c = (1 - Math.abs(2 * ln - 1)) * sn;
  const x = c * (1 - Math.abs(((h / 60) % 2) - 1));
  const m = ln - c / 2;
  let r1 = 0, g1 = 0, b1 = 0;
  if (h < 60) [r1, g1, b1] = [c, x, 0];
  else if (h < 120) [r1, g1, b1] = [x, c, 0];
  else if (h < 180) [r1, g1, b1] = [0, c, x];
  else if (h < 240) [r1, g1, b1] = [0, x, c];
  else if (h < 300) [r1, g1, b1] = [x, 0, c];
  else [r1, g1, b1] = [c, 0, x];
  return [
    Math.round((r1 + m) * 255),
    Math.round((g1 + m) * 255),
    Math.round((b1 + m) * 255),
  ];
}

function parseCssColor(raw: string): ParsedColor | null {
  const s = (NAMED_COLORS[raw.trim().toLowerCase()] ?? raw.trim()).toLowerCase();
  let r = 0, g = 0, b = 0;

  const hex6 = s.match(/^#?([0-9a-f]{6})$/i);
  const hex3 = s.match(/^#?([0-9a-f]{3})$/i);
  const rgbMatch = s.match(/^rgba?\(\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})/i);
  const hslMatch = s.match(/^hsla?\(\s*(\d{1,3})\s*,\s*(\d{1,3})%?\s*,\s*(\d{1,3})%?/i);

  if (hex6) {
    r = Number.parseInt(hex6[1].slice(0, 2), 16);
    g = Number.parseInt(hex6[1].slice(2, 4), 16);
    b = Number.parseInt(hex6[1].slice(4, 6), 16);
  } else if (hex3) {
    r = Number.parseInt(hex3[1][0] + hex3[1][0], 16);
    g = Number.parseInt(hex3[1][1] + hex3[1][1], 16);
    b = Number.parseInt(hex3[1][2] + hex3[1][2], 16);
  } else if (rgbMatch) {
    r = Math.min(255, Number.parseInt(rgbMatch[1], 10));
    g = Math.min(255, Number.parseInt(rgbMatch[2], 10));
    b = Math.min(255, Number.parseInt(rgbMatch[3], 10));
  } else if (hslMatch) {
    const h = Number.parseInt(hslMatch[1], 10) % 360;
    const sat = Math.min(100, Number.parseInt(hslMatch[2], 10));
    const lig = Math.min(100, Number.parseInt(hslMatch[3], 10));
    [r, g, b] = hslToRgb(h, sat, lig);
  } else {
    return null;
  }

  const hex =
    "#" +
    [r, g, b]
      .map((n) => n.toString(16).padStart(2, "0"))
      .join("")
      .toLowerCase();
  const [h, sat, lig] = rgbToHsl(r, g, b);
  let bestTw = TAILWIND_PALETTE[0].name;
  let bestDist = Infinity;
  for (const tw of TAILWIND_PALETTE) {
    const dist = (tw.r - r) ** 2 + (tw.g - g) ** 2 + (tw.b - b) ** 2;
    if (dist < bestDist) {
      bestDist = dist;
      bestTw = tw.name;
    }
  }

  return {
    r,
    g,
    b,
    hex,
    rgbStr: `rgb(${r}, ${g}, ${b})`,
    hslStr: `hsl(${h}, ${sat}%, ${lig}%)`,
    tailwindHint: bestTw,
  };
}

const WIDGET_CSS = `
.nx-wcard {
  font-family: system-ui, -apple-system, sans-serif;
  background: linear-gradient(155deg, rgba(15, 23, 42, 0.95), rgba(30, 41, 59, 0.92));
  border: 1px solid rgba(148, 163, 184, 0.25);
  border-radius: 12px;
  padding: 12px 14px;
  color: #f8fafc;
  min-width: 265px;
}
.nx-wchips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 8px;
}
.nx-wchip {
  background: rgba(255, 255, 255, 0.08);
  border: 1px solid rgba(255, 255, 255, 0.18);
  color: #e2e8f0;
  border-radius: 6px;
  padding: 3px 8px;
  font-size: 11px;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  cursor: pointer;
}
.nx-wchip:hover {
  background: rgba(99, 102, 241, 0.35);
}
.nx-bar-track {
  height: 8px;
  border-radius: 999px;
  background: rgba(148, 163, 184, 0.18);
  overflow: hidden;
  margin-top: 4px;
}
.nx-bar-fill {
  height: 100%;
  border-radius: 999px;
}
`;

export default definePlugin({
  id: "widgets",
  name: "富媒体桌面小组件",
  version: "1.0.0",
  author: "Nexime Team",
  platforms: ["linux", "windows", "android"],
  triggers: ["/color", "/time", "/sys", "/html"],
  description: "提供 /color 色卡、/time 时钟日历、/sys 实时系统监控与 /html 实时沙盒",
  translators: [
    {
      name: "widgets_sync_translator",
      mode: "sync",
      priority: 90,
      translate(ctx): RichCandidate[] {
        const seg = ctx.segments[0];
        if (!seg || seg.tag !== "command") return [];

        if (seg.commandName === "color") {
          const arg = (seg.commandArgs || "#4f46e5").trim() || "#4f46e5";
          const parsed = parseCssColor(arg) ?? parseCssColor("#4f46e5")!;
          const html = `
            <div class="nx-wcard">
              <div style="display:flex;align-items:center;gap:12px;">
                <div style="width:46px;height:46px;border-radius:10px;background:${parsed.hex};box-shadow:0 0 16px ${parsed.hex}88;border:2px solid rgba(255,255,255,0.65);"></div>
                <div>
                  <div style="font-size:16px;font-weight:700;font-family:monospace;">${escapeHtml(parsed.hex.toUpperCase())}</div>
                  <div style="font-size:11px;color:#94a3b8;">近似 Tailwind: <span style="color:#cbd5e1;">${escapeHtml(parsed.tailwindHint)}</span></div>
                </div>
              </div>
              <div class="nx-wchips">
                <button class="nx-wchip" data-nexime-commit="${escapeHtml(parsed.hex)}">${escapeHtml(parsed.hex)}</button>
                <button class="nx-wchip" data-nexime-commit="${escapeHtml(parsed.rgbStr)}">${escapeHtml(parsed.rgbStr)}</button>
                <button class="nx-wchip" data-nexime-commit="${escapeHtml(parsed.hslStr)}">${escapeHtml(parsed.hslStr)}</button>
                <button class="nx-wchip" data-nexime-commit="${escapeHtml(parsed.tailwindHint)}">${escapeHtml(parsed.tailwindHint)}</button>
              </div>
            </div>
          `;
          return [
            {
              id: "color_hex",
              text: parsed.hex,
              comment: `Tailwind ~ ${parsed.tailwindHint}`,
              badges: [{ text: "HEX", tone: "accent" }],
              score: 200,
              source: "widgets",
              rich: {
                kind: "html",
                placement: "preview",
                pinned: true,
                colorHex: parsed.hex,
                html,
                css: WIDGET_CSS,
              },
            },
            {
              id: "color_rgb",
              text: parsed.rgbStr,
              comment: "CSS RGB",
              badges: [{ text: "RGB", tone: "success" }],
              score: 190,
              source: "widgets",
              rich: { kind: "color", placement: "inline", colorHex: parsed.hex },
            },
            {
              id: "color_hsl",
              text: parsed.hslStr,
              comment: "CSS HSL",
              badges: [{ text: "HSL", tone: "warn" }],
              score: 185,
              source: "widgets",
              rich: { kind: "color", placement: "inline", colorHex: parsed.hex },
            },
          ];
        }

        if (seg.commandName === "time" || seg.commandName === "date") {
          const now = new Date();
          const pad = (n: number) => String(n).padStart(2, "0");
          const weekdays = ["日", "一", "二", "三", "四", "五", "六"];
          const dateStd = `${now.getFullYear()}-${pad(now.getMonth() + 1)}-${pad(now.getDate())}`;
          const timeStd = `${pad(now.getHours())}:${pad(now.getMinutes())}:${pad(now.getSeconds())}`;
          const fullStd = `${dateStd} ${timeStd}`;
          const zhDate = `${now.getFullYear()}年${now.getMonth() + 1}月${now.getDate()}日 星期${weekdays[now.getDay()]}`;
          const isoStr = now.toISOString();
          const unixSec = String(Math.floor(now.getTime() / 1000));

          const html = `
            <div class="nx-wcard">
              <div style="font-size:11px;color:#94a3b8;">${escapeHtml(zhDate)}</div>
              <div style="font-size:24px;font-weight:800;letter-spacing:1px;color:#38bdf8;font-family:monospace;margin:4px 0;">${escapeHtml(timeStd)}</div>
              <div class="nx-wchips">
                <button class="nx-wchip" data-nexime-commit="${escapeHtml(fullStd)}">${escapeHtml(fullStd)}</button>
                <button class="nx-wchip" data-nexime-commit="${escapeHtml(zhDate)}">${escapeHtml(zhDate)}</button>
                <button class="nx-wchip" data-nexime-commit="${escapeHtml(unixSec)}">Unix: ${escapeHtml(unixSec)}</button>
              </div>
            </div>
          `;

          return [
            {
              id: "time_full",
              text: fullStd,
              comment: "标准日期时间",
              badges: [{ text: "时间", tone: "accent" }],
              score: 200,
              source: "widgets",
              rich: { kind: "html", placement: "preview", pinned: true, html, css: WIDGET_CSS },
            },
            {
              id: "time_zh",
              text: zhDate,
              comment: "中文日期",
              score: 192,
              source: "widgets",
            },
            {
              id: "time_iso",
              text: isoStr,
              comment: "ISO-8601",
              score: 186,
              source: "widgets",
            },
            {
              id: "time_unix",
              text: unixSec,
              comment: "Unix 时间戳(秒)",
              score: 180,
              source: "widgets",
            },
          ];
        }

        if (seg.commandName === "html") {
          const snippet =
            (seg.commandArgs ?? "").trim() ||
            `<div style="padding:10px;border-radius:10px;background:linear-gradient(90deg,#6366f1,#ec4899);color:#fff;font-weight:700;">✨ Nexime 实时 HTML 沙盒卡片! <button data-nexime-commit="Hello from HTML Sandbox!" style="margin-left:8px;padding:2px 8px;border-radius:6px;border:none;background:#fff;color:#312e81;cursor:pointer;">点我上屏</button></div>`;
          const wrapped = `
            <div class="nx-wcard">
              <div style="font-size:11px;color:#94a3b8;margin-bottom:6px;">HTML 实时渲染预览 (/html)</div>
              <div>${snippet}</div>
            </div>
          `;
          return [
            {
              id: "html_sandbox",
              text: snippet,
              displayText: "上屏 HTML 源码",
              comment: "实时 WebView DOM 渲染",
              badges: [{ text: "HTML", tone: "accent" }],
              score: 200,
              source: "widgets",
              rich: {
                kind: "html",
                placement: "preview",
                pinned: true,
                html: wrapped,
                css: WIDGET_CSS,
              },
            },
          ];
        }

        return [];
      },
    },
    {
      name: "sys_monitor_async_translator",
      mode: "async",
      priority: 94,
      timeoutMs: 300,
      async translate(ctx): Promise<RichCandidate[]> {
        const seg = ctx.segments[0];
        if (!seg || seg.tag !== "command" || seg.commandName !== "sys") {
          return [];
        }

        const [memRaw, loadRaw] = await Promise.all([
          readFile("/proc/meminfo", "utf8").catch(() => ""),
          readFile("/proc/loadavg", "utf8").catch(() => "0.00 0.00 0.00"),
        ]);

        const parseKb = (key: string): number => {
          const m = memRaw.match(new RegExp(`^${key}:\\s+(\\d+)`, "m"));
          return m ? Number.parseInt(m[1], 10) : 0;
        };

        const totalKb = parseKb("MemTotal") || 16 * 1024 * 1024;
        const availKb = parseKb("MemAvailable") || totalKb / 2;
        const usedKb = Math.max(0, totalKb - availKb);
        const memPct = Math.min(100, Math.round((usedKb / totalKb) * 100));
        const usedGb = (usedKb / 1048576).toFixed(1);
        const totalGb = (totalKb / 1048576).toFixed(1);

        const loadParts = loadRaw.trim().split(/\s+/);
        const load1 = Number.parseFloat(loadParts[0] || "0") || 0;
        const load5 = loadParts[1] || "0.00";
        const cpuPct = Math.min(100, Math.round((load1 / 8) * 100));

        const summary = `[System] Load ${load1.toFixed(2)} (${load5}) | RAM ${usedGb}/${totalGb} GB (${memPct}%)`;
        const html = `
          <div class="nx-wcard">
            <div style="display:flex;justify-content:space-between;font-size:12px;font-weight:700;margin-bottom:8px;">
              <span>Linux 实时遥测 (/proc)</span>
              <span style="color:#34d399;">ONLINE</span>
            </div>
            <div style="font-size:11px;color:#cbd5e1;display:flex;justify-content:space-between;">
              <span>CPU Load (1m / 5m)</span>
              <span style="font-family:monospace;">${load1.toFixed(2)} / ${escapeHtml(load5)}</span>
            </div>
            <div class="nx-bar-track">
              <div class="nx-bar-fill" style="width:${Math.max(4, cpuPct)}%;background:linear-gradient(90deg,#38bdf8,#818cf8);"></div>
            </div>
            <div style="font-size:11px;color:#cbd5e1;display:flex;justify-content:space-between;margin-top:10px;">
              <span>内存占用 (RAM)</span>
              <span style="font-family:monospace;">${usedGb} / ${totalGb} GB (${memPct}%)</span>
            </div>
            <div class="nx-bar-track">
              <div class="nx-bar-fill" style="width:${Math.max(4, memPct)}%;background:linear-gradient(90deg,#34d399,#f59e0b);"></div>
            </div>
            <div class="nx-wchips">
              <button class="nx-wchip" data-nexime-commit="${escapeHtml(summary)}">上屏系统摘要</button>
            </div>
          </div>
        `;

        return [
          {
            id: "sys_summary",
            text: summary,
            displayText: `RAM ${usedGb}/${totalGb}GB · Load ${load1.toFixed(2)}`,
            comment: "回车上屏实时指标",
            badges: [{ text: "监控", tone: "success" }],
            score: 210,
            source: "widgets",
            rich: {
              kind: "html",
              placement: "preview",
              pinned: true,
              html,
              css: WIDGET_CSS,
            },
          },
        ];
      },
    },
  ],
});
