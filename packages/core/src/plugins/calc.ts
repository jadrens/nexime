import { definePlugin, type RichCandidate } from "@nexime/sdk";

function escapeHtml(s: string): string {
  return s
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

interface CalcResult {
  exprDisplay: string;
  value: number;
  unitSuffix?: string;
}

const UNIT_CONVERSIONS: Array<{
  re: RegExp;
  convert: (v: number) => { val: number; suffix: string };
}> = [
  { re: /^([+-]?\d+(?:\.\d+)?)\s*km\s*(?:to|in|->)\s*mi$/i, convert: (v) => ({ val: v * 0.621371, suffix: " mi" }) },
  { re: /^([+-]?\d+(?:\.\d+)?)\s*mi\s*(?:to|in|->)\s*km$/i, convert: (v) => ({ val: v * 1.60934, suffix: " km" }) },
  { re: /^([+-]?\d+(?:\.\d+)?)\s*c\s*(?:to|in|->)\s*f$/i, convert: (v) => ({ val: (v * 9) / 5 + 32, suffix: " °F" }) },
  { re: /^([+-]?\d+(?:\.\d+)?)\s*f\s*(?:to|in|->)\s*c$/i, convert: (v) => ({ val: ((v - 32) * 5) / 9, suffix: " °C" }) },
  { re: /^([+-]?\d+(?:\.\d+)?)\s*mb\s*(?:to|in|->)\s*gb$/i, convert: (v) => ({ val: v / 1024, suffix: " GB" }) },
  { re: /^([+-]?\d+(?:\.\d+)?)\s*gb\s*(?:to|in|->)\s*mb$/i, convert: (v) => ({ val: v * 1024, suffix: " MB" }) },
  { re: /^([+-]?\d+(?:\.\d+)?)\s*kg\s*(?:to|in|->)\s*lb$/i, convert: (v) => ({ val: v * 2.20462262, suffix: " lb" }) },
];

const SAFE_MATH_IDENTIFIERS: Record<string, string> = {
  sin: "Math.sin",
  cos: "Math.cos",
  tan: "Math.tan",
  asin: "Math.asin",
  acos: "Math.acos",
  atan: "Math.atan",
  sqrt: "Math.sqrt",
  cbrt: "Math.cbrt",
  abs: "Math.abs",
  log: "Math.log10",
  ln: "Math.log",
  log2: "Math.log2",
  exp: "Math.exp",
  pow: "Math.pow",
  round: "Math.round",
  floor: "Math.floor",
  ceil: "Math.ceil",
  min: "Math.min",
  max: "Math.max",
  pi: "Math.PI",
  PI: "Math.PI",
  e: "Math.E",
  E: "Math.E",
};

function evaluateSafeMath(rawExpr: string): CalcResult | null {
  const trimmed = rawExpr.trim();
  if (!trimmed) return null;

  for (const u of UNIT_CONVERSIONS) {
    const m = trimmed.match(u.re);
    if (m) {
      const num = Number.parseFloat(m[1]);
      if (Number.isFinite(num)) {
        const res = u.convert(num);
        return { exprDisplay: trimmed, value: res.val, unitSuffix: res.suffix };
      }
    }
  }

  // Convert ^ to ** for intuitive power expressions (e.g. 2^10 -> 1024)
  let expr = trimmed.replace(/\^/g, "**");

  // Validate characters before identifier substitution
  // Allow numbers, hex/bin/oct prefixes, operators, parens, commas, whitespace, Math.* identifiers
  const strippedCheck = expr
    .replace(/0x[0-9a-fA-F]+/g, "0")
    .replace(/0b[01]+/g, "0")
    .replace(/0o[0-7]+/g, "0")
    .replace(/Math\.[a-zA-Z0-9_]+/g, "0")
    .replace(/\b(sin|cos|tan|asin|acos|atan|sqrt|cbrt|abs|log|ln|log2|exp|pow|round|floor|ceil|min|max|pi|PI|e|E)\b/g, "0");

  if (!/^[0-9+\-*/%().,\s]+$/.test(strippedCheck)) {
    return null;
  }

  // Substitute bare math functions/constants without clobbering existing Math.xxx or hex literals
  expr = expr.replace(
    /(?<!Math\.)(?<!0x[0-9a-fA-F]*)\b(sin|cos|tan|asin|acos|atan|sqrt|cbrt|abs|log|ln|log2|exp|pow|round|floor|ceil|min|max|pi|PI|e|E)\b/g,
    (m) => SAFE_MATH_IDENTIFIERS[m] ?? m
  );

  try {
    const fn = new Function(`"use strict"; return (${expr});`);
    const val = fn();
    if (typeof val === "number" && Number.isFinite(val)) {
      return { exprDisplay: trimmed, value: val };
    }
  } catch {
    return null;
  }
  return null;
}

function formatNumberClean(val: number): string {
  if (Number.isInteger(val)) return String(val);
  return Number(val.toPrecision(12)).toString();
}

const CALC_CSS = `
.nx-calc-card {
  font-family: system-ui, -apple-system, sans-serif;
  background: linear-gradient(145deg, rgba(30, 41, 59, 0.92), rgba(15, 23, 42, 0.96));
  border: 1px solid rgba(99, 102, 241, 0.35);
  border-radius: 12px;
  padding: 12px 14px;
  color: #f8fafc;
  min-width: 260px;
}
.nx-calc-expr {
  font-size: 12px;
  color: #94a3b8;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
}
.nx-calc-main {
  font-size: 22px;
  font-weight: 700;
  color: #a5b4fc;
  margin: 4px 0 10px;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
}
.nx-calc-grid {
  display: grid;
  grid-template-columns: auto 1fr auto;
  gap: 6px 10px;
  align-items: center;
  font-size: 12px;
}
.nx-calc-tag {
  color: #64748b;
  font-weight: 600;
  font-size: 11px;
}
.nx-calc-val {
  color: #e2e8f0;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.nx-calc-btn {
  background: rgba(99, 102, 241, 0.2);
  border: 1px solid rgba(99, 102, 241, 0.45);
  color: #c7d2fe;
  border-radius: 6px;
  padding: 2px 8px;
  font-size: 11px;
  cursor: pointer;
}
.nx-calc-btn:hover {
  background: rgba(99, 102, 241, 0.4);
}
`;

export default definePlugin({
  id: "calc",
  name: "科学计算与进制转换",
  version: "1.0.0",
  description: "支持 /calc <表达式> 或 =<表达式>，提供 DEC/HEX/BIN 实时交互卡片",
  translators: [
    {
      name: "calc_translator",
      mode: "sync",
      priority: 95,
      translate(ctx): RichCandidate[] {
        const seg = ctx.segments[0];
        if (!seg || seg.tag !== "command" || seg.commandName !== "calc") {
          return [];
        }

        const expr = (seg.commandArgs ?? "").trim();
        if (!expr) {
          const quickHtml = `
            <div class="nx-calc-card">
              <div class="nx-calc-expr">Nexime 科学计算器 · 输入算式即时求值</div>
              <div style="margin-top:8px;display:flex;flex-wrap:wrap;gap:6px;">
                <button class="nx-calc-btn" data-nexime-commit="786432">1024×768 = 786432</button>
                <button class="nx-calc-btn" data-nexime-commit="65536">2^16 = 65536</button>
                <button class="nx-calc-btn" data-nexime-commit="3.14159265359">π ≈ 3.14159</button>
              </div>
            </div>
          `;
          return [
            {
              id: "calc_prompt_1",
              text: "786432",
              displayText: "示例: 1024 * 768",
              comment: "继续输入算式，如 1024*768, 2^10, 0xff, 100km to mi",
              badges: [{ text: "计算器", tone: "accent" }],
              score: 150,
              source: "calc",
              action: { type: "replace_input", newInput: "/calc 1024*768" },
              rich: {
                kind: "html",
                placement: "preview",
                pinned: true,
                html: quickHtml,
                css: CALC_CSS,
              },
            },
          ];
        }

        const res = evaluateSafeMath(expr);
        if (!res) {
          return [
            {
              id: "calc_pending",
              text: expr,
              displayText: `${expr} = …`,
              comment: "等待完整表达式…",
              badges: [{ text: "计算中", tone: "muted" }],
              score: 120,
              source: "calc",
            },
          ];
        }

        const cleanStr = formatNumberClean(res.value) + (res.unitSuffix ?? "");
        const intVal = Number.isInteger(res.value)
          ? BigInt(Math.trunc(res.value))
          : BigInt(Math.trunc(res.value));
        const showRadix = !res.unitSuffix && Math.abs(res.value) <= Number.MAX_SAFE_INTEGER;
        const hexStr = showRadix
          ? (intVal < 0n ? "-0x" + (-intVal).toString(16).toUpperCase() : "0x" + intVal.toString(16).toUpperCase())
          : "";
        const binStr = showRadix
          ? (intVal < 0n ? "-0b" + (-intVal).toString(2) : "0b" + intVal.toString(2))
          : "";
        const formattedComma = res.value.toLocaleString("en-US", {
          maximumFractionDigits: 8,
        }) + (res.unitSuffix ?? "");
        const eqText = `${res.exprDisplay} = ${cleanStr}`;

        const radixRows = showRadix
          ? `
            <span class="nx-calc-tag">DEC</span>
            <span class="nx-calc-val">${escapeHtml(cleanStr)}</span>
            <button class="nx-calc-btn" data-nexime-commit="${escapeHtml(cleanStr)}">上屏</button>
            <span class="nx-calc-tag">HEX</span>
            <span class="nx-calc-val">${escapeHtml(hexStr)}</span>
            <button class="nx-calc-btn" data-nexime-commit="${escapeHtml(hexStr)}">上屏</button>
            <span class="nx-calc-tag">BIN</span>
            <span class="nx-calc-val">${escapeHtml(binStr.length > 26 ? binStr.slice(0, 26) + "…" : binStr)}</span>
            <button class="nx-calc-btn" data-nexime-commit="${escapeHtml(binStr)}">上屏</button>
          `
          : `
            <span class="nx-calc-tag">结果</span>
            <span class="nx-calc-val">${escapeHtml(cleanStr)}</span>
            <button class="nx-calc-btn" data-nexime-commit="${escapeHtml(cleanStr)}">上屏</button>
          `;

        const cardHtml = `
          <div class="nx-calc-card">
            <div class="nx-calc-expr">${escapeHtml(res.exprDisplay)} =</div>
            <div class="nx-calc-main">${escapeHtml(formattedComma)}</div>
            <div class="nx-calc-grid">
              ${radixRows}
              <span class="nx-calc-tag">等式</span>
              <span class="nx-calc-val">${escapeHtml(eqText)}</span>
              <button class="nx-calc-btn" data-nexime-commit="${escapeHtml(eqText)}">上屏</button>
            </div>
          </div>
        `;

        const out: RichCandidate[] = [
          {
            id: "calc_dec",
            text: cleanStr,
            comment: `= ${formattedComma}`,
            badges: [{ text: "DEC", tone: "accent" }],
            score: 200,
            source: "calc",
            rich: {
              kind: "html",
              placement: "preview",
              pinned: true,
              html: cardHtml,
              css: CALC_CSS,
            },
          },
          {
            id: "calc_eq",
            text: eqText,
            comment: "完整算式",
            badges: [{ text: "算式", tone: "muted" }],
            score: 190,
            source: "calc",
          },
        ];

        if (showRadix) {
          out.push(
            {
              id: "calc_hex",
              text: hexStr,
              comment: "十六进制",
              badges: [{ text: "HEX", tone: "success" }],
              score: 185,
              source: "calc",
            },
            {
              id: "calc_bin",
              text: binStr,
              comment: "二进制",
              badges: [{ text: "BIN", tone: "warn" }],
              score: 180,
              source: "calc",
            }
          );
        }

        return out;
      },
    },
  ],
});
