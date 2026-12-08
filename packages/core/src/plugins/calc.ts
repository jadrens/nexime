import { definePlugin, type RichCandidate } from "@nexime/sdk";

function escapeHtml(s: string): string {
  return s
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}

interface CalcResult {
  exprDisplay: string;
  value: number;
  unitSuffix?: string;
}

const UNIT_NUM_RE = "([+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:e[+-]?\\d+)?)";

const UNIT_CONVERSIONS: Array<{
  re: RegExp;
  convert: (v: number) => { val: number; suffix: string };
}> = [
  { re: new RegExp(`^${UNIT_NUM_RE}\\s*km\\s*(?:to|in|->)\\s*mi$`, "i"), convert: (v) => ({ val: v * 0.621371, suffix: " mi" }) },
  { re: new RegExp(`^${UNIT_NUM_RE}\\s*mi\\s*(?:to|in|->)\\s*km$`, "i"), convert: (v) => ({ val: v * 1.60934, suffix: " km" }) },
  { re: new RegExp(`^${UNIT_NUM_RE}\\s*c\\s*(?:to|in|->)\\s*f$`, "i"), convert: (v) => ({ val: (v * 9) / 5 + 32, suffix: " °F" }) },
  { re: new RegExp(`^${UNIT_NUM_RE}\\s*f\\s*(?:to|in|->)\\s*c$`, "i"), convert: (v) => ({ val: ((v - 32) * 5) / 9, suffix: " °C" }) },
  { re: new RegExp(`^${UNIT_NUM_RE}\\s*mb\\s*(?:to|in|->)\\s*gb$`, "i"), convert: (v) => ({ val: v / 1024, suffix: " GB" }) },
  { re: new RegExp(`^${UNIT_NUM_RE}\\s*gb\\s*(?:to|in|->)\\s*mb$`, "i"), convert: (v) => ({ val: v * 1024, suffix: " MB" }) },
  { re: new RegExp(`^${UNIT_NUM_RE}\\s*kg\\s*(?:to|in|->)\\s*lbs?$`, "i"), convert: (v) => ({ val: v * 2.20462262, suffix: " lb" }) },
  { re: new RegExp(`^${UNIT_NUM_RE}\\s*lbs?\\s*(?:to|in|->)\\s*kg$`, "i"), convert: (v) => ({ val: v / 2.20462262, suffix: " kg" }) },
  { re: new RegExp(`^${UNIT_NUM_RE}\\s*cm\\s*(?:to|in|->)\\s*in$`, "i"), convert: (v) => ({ val: v / 2.54, suffix: " in" }) },
  { re: new RegExp(`^${UNIT_NUM_RE}\\s*in\\s*(?:to|in|->)\\s*cm$`, "i"), convert: (v) => ({ val: v * 2.54, suffix: " cm" }) },
];

const MATH_CONSTANTS: Record<string, number> = {
  pi: Math.PI,
  PI: Math.PI,
  π: Math.PI,
  e: Math.E,
  E: Math.E,
  tau: Math.PI * 2,
  TAU: Math.PI * 2,
  LN2: Math.LN2,
  LN10: Math.LN10,
  SQRT2: Math.SQRT2,
  SQRT1_2: Math.SQRT1_2,
};

const DEG_TO_RAD = Math.PI / 180;
const RAD_TO_DEG = 180 / Math.PI;

function buildMathFuncs(
  angleUnit: "rad" | "deg" = "rad"
): Record<string, { minArgs: number; maxArgs: number; fn: (...args: number[]) => number }> {
  const isDeg = angleUnit === "deg";
  return {
    sin: { minArgs: 1, maxArgs: 1, fn: (x) => Math.sin(isDeg ? x * DEG_TO_RAD : x) },
    cos: { minArgs: 1, maxArgs: 1, fn: (x) => Math.cos(isDeg ? x * DEG_TO_RAD : x) },
    tan: { minArgs: 1, maxArgs: 1, fn: (x) => Math.tan(isDeg ? x * DEG_TO_RAD : x) },
    asin: { minArgs: 1, maxArgs: 1, fn: (x) => (isDeg ? Math.asin(x) * RAD_TO_DEG : Math.asin(x)) },
    acos: { minArgs: 1, maxArgs: 1, fn: (x) => (isDeg ? Math.acos(x) * RAD_TO_DEG : Math.acos(x)) },
    atan: { minArgs: 1, maxArgs: 1, fn: (x) => (isDeg ? Math.atan(x) * RAD_TO_DEG : Math.atan(x)) },
    atan2: { minArgs: 2, maxArgs: 2, fn: (y, x) => (isDeg ? Math.atan2(y, x) * RAD_TO_DEG : Math.atan2(y, x)) },
    sinh: { minArgs: 1, maxArgs: 1, fn: (x) => Math.sinh(x) },
    cosh: { minArgs: 1, maxArgs: 1, fn: (x) => Math.cosh(x) },
    tanh: { minArgs: 1, maxArgs: 1, fn: (x) => Math.tanh(x) },
    sqrt: { minArgs: 1, maxArgs: 1, fn: (x) => Math.sqrt(x) },
    cbrt: { minArgs: 1, maxArgs: 1, fn: (x) => Math.cbrt(x) },
    abs: { minArgs: 1, maxArgs: 1, fn: (x) => Math.abs(x) },
    sign: { minArgs: 1, maxArgs: 1, fn: (x) => Math.sign(x) },
    log: { minArgs: 1, maxArgs: 1, fn: (x) => Math.log10(x) },
    log10: { minArgs: 1, maxArgs: 1, fn: (x) => Math.log10(x) },
    ln: { minArgs: 1, maxArgs: 1, fn: (x) => Math.log(x) },
    log2: { minArgs: 1, maxArgs: 1, fn: (x) => Math.log2(x) },
    exp: { minArgs: 1, maxArgs: 1, fn: (x) => Math.exp(x) },
    pow: { minArgs: 2, maxArgs: 2, fn: (x, y) => Math.pow(x, y) },
    round: { minArgs: 1, maxArgs: 1, fn: (x) => Math.round(x) },
    floor: { minArgs: 1, maxArgs: 1, fn: (x) => Math.floor(x) },
    ceil: { minArgs: 1, maxArgs: 1, fn: (x) => Math.ceil(x) },
    trunc: { minArgs: 1, maxArgs: 1, fn: (x) => Math.trunc(x) },
    min: { minArgs: 1, maxArgs: 64, fn: (...xs) => Math.min(...xs) },
    max: { minArgs: 1, maxArgs: 64, fn: (...xs) => Math.max(...xs) },
    hypot: { minArgs: 1, maxArgs: 64, fn: (...xs) => Math.hypot(...xs) },
  };
}

type MathToken =
  | { kind: "num"; value: number }
  | { kind: "id"; name: string }
  | { kind: "op"; op: string }
  | { kind: "lparen" }
  | { kind: "rparen" }
  | { kind: "comma" };

function tokenizeMathExpr(src: string): MathToken[] | null {
  const tokens: MathToken[] = [];
  let i = 0;
  const n = src.length;

  while (i < n) {
    const ch = src[i];
    if (/\s/.test(ch)) {
      i++;
      continue;
    }

    if (ch === "(") {
      tokens.push({ kind: "lparen" });
      i++;
      continue;
    }
    if (ch === ")") {
      tokens.push({ kind: "rparen" });
      i++;
      continue;
    }
    if (ch === ",") {
      tokens.push({ kind: "comma" });
      i++;
      continue;
    }

    if (src.startsWith("**", i) || src.startsWith("<<", i) || src.startsWith(">>", i)) {
      tokens.push({ kind: "op", op: src.slice(i, i + 2) });
      i += 2;
      continue;
    }

    if ("+-*/%^|&~".includes(ch)) {
      tokens.push({ kind: "op", op: ch });
      i++;
      continue;
    }

    // Hex / Binary / Octal integer literals
    if (ch === "0" && i + 1 < n && /[xXbBoO]/.test(src[i + 1])) {
      const prefix = src.slice(i, i + 2).toLowerCase();
      let j = i + 2;
      const digitRe =
        prefix === "0x" ? /[0-9a-fA-F_]/ : prefix === "0b" ? /[01_]/ : /[0-7_]/;
      while (j < n && digitRe.test(src[j])) j++;
      const digits = src.slice(i + 2, j).replace(/_/g, "");
      if (!digits || (j < n && /[a-zA-Z0-9.]/.test(src[j]))) return null;
      const radix = prefix === "0x" ? 16 : prefix === "0b" ? 2 : 8;
      const parsed = Number.parseInt(digits, radix);
      if (!Number.isFinite(parsed)) return null;
      tokens.push({ kind: "num", value: parsed });
      i = j;
      continue;
    }

    // Decimal & scientific notation literals
    if ((ch >= "0" && ch <= "9") || (ch === "." && i + 1 < n && src[i + 1] >= "0" && src[i + 1] <= "9")) {
      const rest = src.slice(i);
      const m = rest.match(/^(?:\d[\d_]*(?:\.[\d_]*)?|\.\d[\d_]*)(?:[eE][+-]?\d[\d_]*)?/);
      if (!m) return null;
      const rawNum = m[0];
      const nextChar = src[i + rawNum.length];
      if (nextChar && (nextChar === "." || /[a-zA-Z_]/.test(nextChar))) {
        return null;
      }
      const val = Number(rawNum.replace(/_/g, ""));
      if (!Number.isFinite(val)) return null;
      tokens.push({ kind: "num", value: val });
      i += rawNum.length;
      continue;
    }

    // Identifiers (including `Math.xxx` and `π`)
    if (/[a-zA-Z_π]/.test(ch)) {
      const rest = src.slice(i);
      const mathQual = rest.match(/^Math\.([a-zA-Z0-9_]+)/);
      if (mathQual) {
        const member = mathQual[1];
        const mapped = member === "log" ? "ln" : member;
        tokens.push({ kind: "id", name: mapped });
        i += mathQual[0].length;
        continue;
      }
      const idMatch = rest.match(/^(?:π|[a-zA-Z_][a-zA-Z0-9_]*)/);
      if (!idMatch) return null;
      tokens.push({ kind: "id", name: idMatch[0] });
      i += idMatch[0].length;
      continue;
    }

    return null;
  }

  return tokens;
}

function parseMathTokens(tokens: MathToken[], angleUnit: "rad" | "deg" = "rad"): number | null {
  if (tokens.length === 0) return null;
  let pos = 0;
  const mathFuncs = buildMathFuncs(angleUnit);

  const peek = (): MathToken | undefined => tokens[pos];
  const consume = (): MathToken | undefined => tokens[pos++];

  const parseExpr = (depth: number): number | null => {
    if (depth > 64) return null;
    return parseBitOr(depth);
  };

  const parseBitOr = (depth: number): number | null => {
    let left = parseBitAnd(depth);
    if (left === null) return null;
    while (peek()?.kind === "op" && (peek() as { op: string }).op === "|") {
      consume();
      const right = parseBitAnd(depth);
      if (right === null) return null;
      left = (Math.trunc(left) | Math.trunc(right));
    }
    return left;
  };

  const parseBitAnd = (depth: number): number | null => {
    let left = parseShift(depth);
    if (left === null) return null;
    while (peek()?.kind === "op" && (peek() as { op: string }).op === "&") {
      consume();
      const right = parseShift(depth);
      if (right === null) return null;
      left = (Math.trunc(left) & Math.trunc(right));
    }
    return left;
  };

  const parseShift = (depth: number): number | null => {
    let left = parseAddSub(depth);
    if (left === null) return null;
    while (
      peek()?.kind === "op" &&
      ((peek() as { op: string }).op === "<<" || (peek() as { op: string }).op === ">>")
    ) {
      const op = (consume() as { op: string }).op;
      const right = parseAddSub(depth);
      if (right === null) return null;
      left = op === "<<" ? (Math.trunc(left) << Math.trunc(right)) : (Math.trunc(left) >> Math.trunc(right));
    }
    return left;
  };

  const parseAddSub = (depth: number): number | null => {
    let left = parseMulDiv(depth);
    if (left === null) return null;
    while (
      peek()?.kind === "op" &&
      ((peek() as { op: string }).op === "+" || (peek() as { op: string }).op === "-")
    ) {
      const op = (consume() as { op: string }).op;
      const right = parseMulDiv(depth);
      if (right === null) return null;
      left = op === "+" ? left + right : left - right;
    }
    return left;
  };

  const parseMulDiv = (depth: number): number | null => {
    let left = parseUnary(depth);
    if (left === null) return null;
    while (
      peek()?.kind === "op" &&
      ((peek() as { op: string }).op === "*" ||
        (peek() as { op: string }).op === "/" ||
        (peek() as { op: string }).op === "%")
    ) {
      const op = (consume() as { op: string }).op;
      const right = parseUnary(depth);
      if (right === null) return null;
      if (op === "*") left = left * right;
      else if (op === "/") left = left / right;
      else left = left % right;
    }
    return left;
  };

  const parseUnary = (depth: number): number | null => {
    if (depth > 64) return null;
    const t = peek();
    if (t?.kind === "op" && (t.op === "+" || t.op === "-" || t.op === "~")) {
      consume();
      const operand = parseUnary(depth + 1);
      if (operand === null) return null;
      if (t.op === "+") return +operand;
      if (t.op === "-") return -operand;
      return ~Math.trunc(operand);
    }
    return parsePower(depth);
  };

  const parsePower = (depth: number): number | null => {
    const base = parsePrimary(depth);
    if (base === null) return null;
    const t = peek();
    if (t?.kind === "op" && (t.op === "^" || t.op === "**")) {
      consume();
      const exp = parseUnary(depth + 1);
      if (exp === null) return null;
      return Math.pow(base, exp);
    }
    return base;
  };

  const parsePrimary = (depth: number): number | null => {
    if (depth > 64) return null;
    const t = consume();
    if (!t) return null;

    if (t.kind === "num") {
      return t.value;
    }

    if (t.kind === "lparen") {
      const inner = parseExpr(depth + 1);
      if (inner === null || peek()?.kind !== "rparen") return null;
      consume();
      return inner;
    }

    if (t.kind === "id") {
      if (peek()?.kind === "lparen") {
        const spec = Object.prototype.hasOwnProperty.call(mathFuncs, t.name)
          ? mathFuncs[t.name]
          : undefined;
        if (!spec) return null;
        consume(); // '('
        const args: number[] = [];
        if (peek()?.kind !== "rparen") {
          while (true) {
            const arg = parseExpr(depth + 1);
            if (arg === null) return null;
            args.push(arg);
            if (args.length > spec.maxArgs) return null;
            if (peek()?.kind === "comma") {
              consume();
              continue;
            }
            break;
          }
        }
        if (peek()?.kind !== "rparen") return null;
        consume(); // ')'
        if (args.length < spec.minArgs || args.length > spec.maxArgs) return null;
        return spec.fn(...args);
      }

      if (Object.prototype.hasOwnProperty.call(MATH_CONSTANTS, t.name)) {
        return MATH_CONSTANTS[t.name];
      }
      return null;
    }

    return null;
  };

  const val = parseExpr(0);
  if (val === null || pos !== tokens.length || !Number.isFinite(val)) {
    return null;
  }
  return val === 0 ? 0 : val;
}

export function evaluateSafeMath(
  rawExpr: string,
  angleUnit: "rad" | "deg" = "rad"
): CalcResult | null {
  const trimmed = rawExpr.trim();
  if (!trimmed || trimmed.length > 512) return null;

  for (const u of UNIT_CONVERSIONS) {
    const m = trimmed.match(u.re);
    if (m) {
      const num = Number.parseFloat(m[1]);
      if (Number.isFinite(num)) {
        const res = u.convert(num);
        if (Number.isFinite(res.val)) {
          return { exprDisplay: trimmed, value: res.val === 0 ? 0 : res.val, unitSuffix: res.suffix };
        }
      }
    }
  }

  const normalizedOps = trimmed.replace(/×/g, "*").replace(/÷/g, "/");
  const tokens = tokenizeMathExpr(normalizedOps);
  if (!tokens) return null;
  const val = parseMathTokens(tokens, angleUnit);
  if (val === null) return null;
  return { exprDisplay: trimmed, value: val };
}

function formatNumberClean(val: number, precision = 12): string {
  if (Number.isInteger(val)) return String(val);
  const safeDigits = Math.min(15, Math.max(2, Math.round(precision)));
  return Number(val.toPrecision(safeDigits)).toString();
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
  version: "1.1.0",
  author: "Nexime Team",
  platforms: ["linux", "windows", "android"],
  triggers: ["/calc", "="],
  description: "支持 /calc <表达式> 或 =<表达式>，提供 DEC/HEX/BIN 实时交互卡片与角度/精度设置",
  settings: [
    {
      key: "precision",
      label: "小数有效数字精度 (Precision)",
      description: "十进制浮点计算结果保留的有效数字位数 (2 - 15)",
      group: "计算引擎",
      type: "number",
      default: 12,
      min: 2,
      max: 15,
      step: 1,
    },
    {
      key: "angleUnit",
      label: "三角函数角度单位 (Angle Unit)",
      description: "控制 sin / cos / tan 等三角函数的输入与反三角输出单位",
      group: "计算引擎",
      type: "select",
      default: "rad",
      options: [
        { label: "弧度制 (Radians)", value: "rad" },
        { label: "角度制 (Degrees)", value: "deg" },
      ],
    },
    {
      key: "showRadix",
      label: "显示 HEX / BIN 进制转换候选",
      description: "当结果为安全整数时同时提供十六进制与二进制候选项",
      group: "显示样式",
      type: "boolean",
      default: true,
    },
  ],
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

        const angleUnit = ctx.pluginSettings?.angleUnit === "deg" ? "deg" : "rad";
        const precision =
          typeof ctx.pluginSettings?.precision === "number" ? ctx.pluginSettings.precision : 12;
        const enableRadix = ctx.pluginSettings?.showRadix !== false;

        const res = evaluateSafeMath(expr, angleUnit);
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

        const cleanStr = formatNumberClean(res.value, precision) + (res.unitSuffix ?? "");
        const showRadix =
          enableRadix &&
          !res.unitSuffix &&
          Number.isInteger(res.value) &&
          Number.isSafeInteger(res.value);
        const intVal = showRadix ? BigInt(res.value) : 0n;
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
