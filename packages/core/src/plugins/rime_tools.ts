import {
  definePlugin,
  type KeyInputEvent,
  type ProcessResult,
  type RichCandidate,
  type Segment,
  type SessionView,
} from "@nexime/sdk";

const MOD_SHIFT = 1 << 0; // 1
const MOD_CTRL = 1 << 2; // 4
const MOD_ALT = 1 << 3; // 8
const MOD_SUPER = 1 << 6; // 64

const SYM_KP_DECIMAL = 65454;
const SYM_KP_0 = 65456;
const SYM_KP_9 = 65465;

const UPPER_DIGITS = ["零", "壹", "贰", "叁", "肆", "伍", "陆", "柒", "捌", "玖"] as const;
const LOWER_DIGITS = ["零", "一", "二", "三", "四", "五", "六", "七", "八", "九"] as const;
const UPPER_SMALL_UNITS = ["", "拾", "佰", "仟"] as const;
const LOWER_SMALL_UNITS = ["", "十", "百", "千"] as const;
const BIG_UNITS_SIMPLE = ["", "万", "亿", "兆"] as const;
const RMB_DEC_UNITS = ["角", "分", "厘", "毫"] as const;
const WEEKDAY_ZH = ["日", "一", "二", "三", "四", "五", "六"] as const;

function stripModifiers(key: string): string {
  return key.includes("+") ? key.slice(key.lastIndexOf("+") + 1) : key;
}

function extractPlainAscii(event: KeyInputEvent): string | null {
  const { sym, key } = event;
  if (sym >= 32 && sym <= 126) {
    return String.fromCharCode(sym);
  }
  if (sym >= SYM_KP_0 && sym <= SYM_KP_9) {
    return String.fromCharCode(48 + (sym - SYM_KP_0));
  }
  if (sym === SYM_KP_DECIMAL) {
    return ".";
  }
  const bare = stripModifiers(key || "");
  if (bare.length === 1 && bare.charCodeAt(0) >= 32 && bare.charCodeAt(0) <= 126) {
    return bare;
  }
  if (bare === "period" || bare === "KP_Decimal") {
    return ".";
  }
  return null;
}

function convertFourDigitSection(
  chunk: string,
  upper: boolean,
  isHighestSection: boolean
): string {
  const digits = upper ? UPPER_DIGITS : LOWER_DIGITS;
  const units = upper ? UPPER_SMALL_UNITS : LOWER_SMALL_UNITS;

  if (!upper && isHighestSection && chunk.length === 2 && chunk[0] === "1") {
    const second = chunk.charCodeAt(1) - 48;
    return second === 0 ? "十" : `十${digits[second]}`;
  }

  let out = "";
  let zeroPending = false;
  const len = chunk.length;

  for (let i = 0; i < len; i++) {
    const d = chunk.charCodeAt(i) - 48;
    const unitIdx = len - 1 - i;
    if (d === 0) {
      zeroPending = true;
    } else {
      if (zeroPending && out.length > 0) {
        out += digits[0];
      }
      zeroPending = false;
      out += digits[d] + units[unitIdx];
    }
  }
  return out;
}

function convertChineseInteger(intRaw: string, upper: boolean): string | null {
  const normalized = intRaw.replace(/^0+/, "") || "0";
  if (normalized === "0") {
    return upper ? UPPER_DIGITS[0] : LOWER_DIGITS[0];
  }
  if (normalized.length > 16) {
    return null;
  }

  const groups: string[] = [];
  for (let end = normalized.length; end > 0; end -= 4) {
    const start = Math.max(0, end - 4);
    groups.unshift(normalized.slice(start, end));
  }

  const zeroChar = upper ? UPPER_DIGITS[0] : LOWER_DIGITS[0];
  let result = "";
  let hadZeroGroup = false;
  let prevGroupEndedWithZero = false;

  for (let g = 0; g < groups.length; g++) {
    const chunk = groups[g];
    const bigUnitIdx = groups.length - 1 - g;
    const val = Number.parseInt(chunk, 10);
    if (val === 0) {
      hadZeroGroup = true;
      continue;
    }

    const needLeadingZero =
      result.length > 0 && (hadZeroGroup || prevGroupEndedWithZero || chunk[0] === "0");
    if (needLeadingZero) {
      result += zeroChar;
    }
    hadZeroGroup = false;
    prevGroupEndedWithZero = chunk[chunk.length - 1] === "0";

    const sectionStr = convertFourDigitSection(chunk, upper, result.length === 0);
    result += sectionStr + BIG_UNITS_SIMPLE[bigUnitIdx];
  }

  return result;
}

function convertChineseRmb(intRaw: string, decRaw: string, upper: boolean): string | null {
  const digits = upper ? UPPER_DIGITS : LOWER_DIGITS;
  const intNormalized = intRaw.replace(/^0+/, "") || "0";
  const decTrimmed = decRaw.slice(0, 4).replace(/0+$/, "");

  if (intNormalized === "0" && decTrimmed.length === 0) {
    return `${digits[0]}元整`;
  }

  let out = "";
  const hasInt = intNormalized !== "0";
  if (hasInt) {
    const intZh = convertChineseInteger(intNormalized, upper);
    if (!intZh) return null;
    out += `${intZh}元`;
  }

  if (decTrimmed.length === 0) {
    return `${out}整`;
  }

  let zeroPending = false;
  for (let i = 0; i < decTrimmed.length; i++) {
    const d = decTrimmed.charCodeAt(i) - 48;
    if (d === 0) {
      zeroPending = true;
    } else {
      if (zeroPending && out.length > 0 && !out.endsWith(digits[0])) {
        out += digits[0];
      }
      zeroPending = false;
      out += digits[d] + RMB_DEC_UNITS[i];
    }
  }

  return out;
}

function convertChineseNumeral(
  intRaw: string,
  hasDot: boolean,
  decRaw: string,
  upper: boolean
): string | null {
  const intZh = convertChineseInteger(intRaw, upper);
  if (!intZh) return null;
  if (!hasDot || decRaw.length === 0) {
    return intZh;
  }
  const digits = upper ? UPPER_DIGITS : LOWER_DIGITS;
  let decZh = "";
  for (let i = 0; i < decRaw.length; i++) {
    const d = decRaw.charCodeAt(i) - 48;
    if (d >= 0 && d <= 9) {
      decZh += digits[d];
    }
  }
  return `${intZh}点${decZh}`;
}

export function buildRmbAndNumeralCandidates(numStr: string): RichCandidate[] {
  const trimmed = numStr.trim();
  const m = trimmed.match(/^(\d+)(?:(\.)(\d*))?$/);
  if (!m) return [];

  const intPart = m[1];
  const hasDot = Boolean(m[2]);
  const decPart = m[3] ?? "";

  const rmbUpper = convertChineseRmb(intPart, decPart, true);
  const numLower = convertChineseNumeral(intPart, hasDot, decPart, false);
  const numUpper = convertChineseNumeral(intPart, hasDot, decPart, true);
  const rmbLower = convertChineseRmb(intPart, decPart, false);

  if (!rmbUpper || !numLower) {
    return [
      {
        id: "rmb_overflow",
        text: trimmed,
        displayText: "数值超出范围（最多支持16位整数）",
        comment: "超限",
        score: 200,
        source: "rime_tools",
        action: { type: "noop" },
      },
    ];
  }

  const out: RichCandidate[] = [
    {
      id: `rmb_upper_${trimmed}`,
      text: rmbUpper,
      comment: "金额大写",
      score: 225,
      source: "rime_tools",
    },
    {
      id: `num_lower_${trimmed}`,
      text: numLower,
      comment: "数字小写",
      score: 220,
      source: "rime_tools",
    },
  ];

  if (numUpper && numUpper !== rmbUpper && numUpper !== numLower) {
    out.push({
      id: `num_upper_${trimmed}`,
      text: numUpper,
      comment: "数字大写",
      score: 215,
      source: "rime_tools",
    });
  }

  if (rmbLower && rmbLower !== rmbUpper && rmbLower !== numLower) {
    out.push({
      id: `rmb_lower_${trimmed}`,
      text: rmbLower,
      comment: "金额小写",
      score: 210,
      source: "rime_tools",
    });
  }

  return out;
}

export function buildUnicodeCandidates(hexRaw: string): RichCandidate[] {
  const cleaned = hexRaw
    .trim()
    .replace(/^(?:u\+|0x)/i, "");
  if (!/^[0-9a-fA-F]+$/.test(cleaned)) {
    return [];
  }

  const normalizedHex = cleaned.replace(/^0+/, "") || "0";
  const cp = normalizedHex.length <= 6 ? Number.parseInt(normalizedHex, 16) : 0x110000;
  if (!Number.isFinite(cp) || cp < 0 || cp > 0x10ffff) {
    return [
      {
        id: "unicode_overflow",
        text: hexRaw,
        displayText: "Unicode 码位超出范围 (最大 U+10FFFF)",
        comment: "超限",
        score: 200,
        source: "rime_tools",
        action: { type: "noop" },
      },
    ];
  }

  if (cp === 0) {
    return [
      {
        id: "unicode_nul",
        text: "U+0000",
        displayText: "U+0000 (NUL 空字符不可直接上屏)",
        comment: "控制码位",
        score: 200,
        source: "rime_tools",
        action: { type: "noop" },
      },
    ];
  }

  if (cp >= 0xd800 && cp <= 0xdfff) {
    return [
      {
        id: "unicode_surrogate",
        text: hexRaw,
        displayText: `U+${cp.toString(16).toUpperCase()} (UTF-16 代理区保留码位)`,
        comment: "保留码位",
        score: 200,
        source: "rime_tools",
        action: { type: "noop" },
      },
    ];
  }

  const hexUpper = cp.toString(16).toUpperCase().padStart(4, "0");
  const ch = String.fromCodePoint(cp);
  return [
    {
      id: `unicode_cp_${hexUpper}`,
      text: ch,
      comment: `U+${hexUpper}`,
      score: 225,
      source: "rime_tools",
    },
  ];
}

function buildDateShortcutCandidates(raw: string, now = new Date()): RichCandidate[] {
  const pad2 = (n: number) => String(n).padStart(2, "0");
  const yyyy = now.getFullYear();
  const m = now.getMonth() + 1;
  const d = now.getDate();
  const mm = pad2(m);
  const dd = pad2(d);
  const hh = pad2(now.getHours());
  const mi = pad2(now.getMinutes());
  const ss = pad2(now.getSeconds());
  const wk = WEEKDAY_ZH[now.getDay()];

  const isExactWord =
    raw === "date" || raw === "time" || raw === "week" || raw === "timestamp";
  const baseScore = isExactWord ? 210 : 140;

  let items: string[] = [];
  if (raw === "date" || raw === "rq") {
    items = [
      `${yyyy}-${mm}-${dd}`,
      `${yyyy}年${m}月${d}日`,
      `${yyyy}/${mm}/${dd}`,
      `${yyyy}${mm}${dd}`,
    ];
  } else if (raw === "time" || raw === "sj") {
    items = [`${hh}:${mi}`, `${hh}:${mi}:${ss}`];
  } else if (raw === "week" || raw === "xq") {
    items = [`星期${wk}`, `周${wk}`, `礼拜${wk}`];
  } else if (raw === "timestamp" || raw === "ts") {
    items = [String(Math.floor(now.getTime() / 1000)), String(now.getTime())];
  } else if (raw === "dt") {
    items = [`${yyyy}-${mm}-${dd} ${hh}:${mi}:${ss}`, now.toISOString()];
  } else {
    return [];
  }

  return items.map((text, idx) => ({
    id: `rime_dt_${raw}_${idx}`,
    text,
    comment: "",
    score: baseScore - idx * 2,
    source: "rime_tools",
  }));
}

function processRimePrefixKeys(event: KeyInputEvent, session: SessionView): ProcessResult {
  if (event.isRelease || session.englishMode) return { status: "rejected" };
  const states = event.states || 0;
  // Never intercept Ctrl / Alt / Super chords
  if ((states & (MOD_CTRL | MOD_ALT | MOD_SUPER)) !== 0) {
    return { status: "rejected" };
  }

  const ch = extractPlainAscii(event);
  if (!ch) return { status: "rejected" };

  // Start R<number> or U<hex> mode when idle and user presses uppercase R or U
  if (session.rawInput.length === 0) {
    const isUpperR = ch === "R" || (ch === "r" && (states & MOD_SHIFT) !== 0);
    const isUpperU = ch === "U" || (ch === "u" && (states & MOD_SHIFT) !== 0);
    if (isUpperR) {
      session.rawInput = "R";
      return { status: "accepted" };
    }
    if (isUpperU) {
      session.rawInput = "U";
      return { status: "accepted" };
    }
    return { status: "rejected" };
  }

  // Extend R<number> composition with digits and decimal dot
  if (/^R[0-9.]*$/.test(session.rawInput)) {
    if (ch >= "0" && ch <= "9" && (states & MOD_SHIFT) === 0) {
      session.rawInput += ch;
      return { status: "accepted" };
    }
    if (
      ch === "." &&
      (states & MOD_SHIFT) === 0 &&
      session.rawInput.length >= 2 &&
      !session.rawInput.includes(".")
    ) {
      session.rawInput += ".";
      return { status: "accepted" };
    }
    return { status: "rejected" };
  }

  // Extend U<hex> composition with hex digits 0-9 / a-f / A-F
  if (/^U[0-9a-fA-F]*$/.test(session.rawInput)) {
    if (ch >= "0" && ch <= "9" && (states & MOD_SHIFT) === 0) {
      session.rawInput += ch;
      return { status: "accepted" };
    }
    if (/^[a-fA-F]$/.test(ch)) {
      session.rawInput += (states & MOD_SHIFT) !== 0 ? ch.toUpperCase() : ch.toLowerCase();
      return { status: "accepted" };
    }
    return { status: "rejected" };
  }

  return { status: "rejected" };
}

function segmentRimePrefixes(rawInput: string): Segment[] | null {
  if (/^R[0-9.]*$/.test(rawInput) || /^U[0-9a-fA-F]*$/.test(rawInput)) {
    return [
      {
        tag: "raw",
        raw: rawInput,
        expandedPinyin: "",
        displayPreedit: rawInput,
        inlinePreedit: rawInput,
      },
    ];
  }
  return null;
}

export default definePlugin({
  id: "rime_tools",
  name: "Rime 快捷工具箱 (日期/金额/Unicode)",
  version: "1.0.0",
  author: "Nexime Team",
  platforms: ["linux", "windows", "android"],
  triggers: ["/rmb", "/u", "R", "U", "date", "time", "week", "timestamp"],
  description:
    "对标 Rime date_translator / number_translator / unicode：支持 date/rq、time/sj、week/xq、timestamp/ts、R金额大写(/rmb)与 U十六进制码位(/u)",
  processors: [
    {
      name: "rime_tools_processor",
      priority: 75,
      process: processRimePrefixKeys,
    },
  ],
  segmentors: [
    {
      name: "rime_tools_segmentor",
      priority: 90,
      segment(rawInput): Segment[] | null {
        return segmentRimePrefixes(rawInput);
      },
    },
  ],
  translators: [
    {
      name: "rime_tools_translator",
      mode: "sync",
      priority: 92,
      translate(ctx): RichCandidate[] {
        const seg = ctx.segments[0];
        if (!seg) return [];

        // 1. Command forms: /rmb <number> and /u <hex>
        if (seg.tag === "command") {
          if (seg.commandName === "rmb") {
            const arg = (seg.commandArgs ?? "").trim();
            if (!arg) {
              return [
                {
                  id: "rmb_prompt",
                  text: "",
                  displayText: "输入数字转人民币大写，例如 /rmb 1234.56",
                  comment: "R<数字>",
                  score: 180,
                  source: "rime_tools",
                  action: { type: "noop" },
                },
              ];
            }
            return buildRmbAndNumeralCandidates(arg);
          }

          if (seg.commandName === "u" || seg.commandName === "unicode") {
            const arg = (seg.commandArgs ?? "").trim();
            if (!arg) {
              return [
                {
                  id: "unicode_prompt",
                  text: "",
                  displayText: "输入十六进制码位，例如 /u 4e2d → 中",
                  comment: "U<十六进制>",
                  score: 180,
                  source: "rime_tools",
                  action: { type: "noop" },
                },
              ];
            }
            return buildUnicodeCandidates(arg);
          }
          return [];
        }

        // 2. Rime prefix forms: R<number> and U<hex>
        if (seg.raw.startsWith("R") && /^R[0-9.]*$/.test(seg.raw)) {
          const numPart = seg.raw.slice(1);
          if (!numPart) {
            return [
              {
                id: "r_prefix_prompt",
                text: "R",
                displayText: "R · 继续输入数字转中文金额大写 (如 R1234.56)",
                comment: "金额大写",
                score: 180,
                source: "rime_tools",
              },
            ];
          }
          return buildRmbAndNumeralCandidates(numPart);
        }

        if (seg.raw.startsWith("U") && /^U[0-9a-fA-F]*$/.test(seg.raw)) {
          const hexPart = seg.raw.slice(1);
          if (!hexPart) {
            return [
              {
                id: "u_prefix_prompt",
                text: "U",
                displayText: "U · 继续输入十六进制码位 (如 U4e2d → 中)",
                comment: "Unicode",
                score: 180,
                source: "rime_tools",
              },
            ];
          }
          return buildUnicodeCandidates(hexPart);
        }

        // 3. Phonetic date / time / week / timestamp shortcuts
        if (seg.tag === "pinyin" || seg.tag === "shuangpin") {
          return buildDateShortcutCandidates(seg.raw);
        }

        return [];
      },
    },
  ],
});
