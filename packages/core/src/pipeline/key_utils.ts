import {
  expandInputBySchema,
  getSchema,
  segmentQuanpinChunk,
  type ExpandedInput,
} from "../schemas";
import type { Session } from "../session";

// Fcitx5 KeyState bitmasks
export const MOD_SHIFT = 1 << 0; // 1
export const MOD_CTRL = 1 << 2; // 4
export const MOD_ALT = 1 << 3; // 8
export const MOD_SUPER = 1 << 6; // 64

// Fcitx5 / X11 KeySyms
export const SYM_SPACE = 32;
export const SYM_GRAVE = 96;
export const SYM_ISO_LEFT_TAB = 65056;
export const SYM_BACKSPACE = 65288;
export const SYM_TAB = 65289;
export const SYM_RETURN = 65293;
export const SYM_ESCAPE = 65307;
export const SYM_HOME = 65360;
export const SYM_LEFT = 65361;
export const SYM_UP = 65362;
export const SYM_RIGHT = 65363;
export const SYM_DOWN = 65364;
export const SYM_PAGE_UP = 65365;
export const SYM_PAGE_DOWN = 65366;
export const SYM_END = 65367;
export const SYM_KP_SPACE = 65408;
export const SYM_KP_TAB = 65417;
export const SYM_KP_ENTER = 65421;
export const SYM_KP_HOME = 65429;
export const SYM_KP_LEFT = 65430;
export const SYM_KP_UP = 65431;
export const SYM_KP_RIGHT = 65432;
export const SYM_KP_DOWN = 65433;
export const SYM_KP_PAGE_UP = 65434;
export const SYM_KP_PAGE_DOWN = 65435;
export const SYM_KP_END = 65436;
export const SYM_KP_DELETE = 65439;
export const SYM_KP_MULTIPLY = 65450;
export const SYM_KP_ADD = 65451;
export const SYM_KP_SEPARATOR = 65452;
export const SYM_KP_SUBTRACT = 65453;
export const SYM_KP_DECIMAL = 65454;
export const SYM_KP_DIVIDE = 65455;
export const SYM_KP_0 = 65456;
export const SYM_KP_9 = 65465;
export const SYM_KP_EQUAL = 65469;
export const SYM_F4 = 65473;
export const SYM_SHIFT_L = 65505;
export const SYM_SHIFT_R = 65506;
export const SYM_ALT_L = 65513;
export const SYM_ALT_R = 65514;
export const SYM_DELETE = 65535;

export const SHIFT_TAP_TIMEOUT_MS = 300;

const KEY_NAME_TO_ASCII: Record<string, string> = {
  space: " ",
  exclam: "!",
  quotedbl: '"',
  numbersign: "#",
  dollar: "$",
  percent: "%",
  ampersand: "&",
  apostrophe: "'",
  parenleft: "(",
  parenright: ")",
  asterisk: "*",
  plus: "+",
  comma: ",",
  minus: "-",
  period: ".",
  slash: "/",
  colon: ":",
  semicolon: ";",
  less: "<",
  equal: "=",
  greater: ">",
  question: "?",
  at: "@",
  bracketleft: "[",
  backslash: "\\",
  bracketright: "]",
  asciicircum: "^",
  underscore: "_",
  grave: "`",
  braceleft: "{",
  bar: "|",
  braceright: "}",
  asciitilde: "~",
  KP_Space: " ",
  KP_Multiply: "*",
  KP_Add: "+",
  KP_Separator: ",",
  KP_Subtract: "-",
  KP_Decimal: ".",
  KP_Divide: "/",
  KP_Equal: "=",
  KP_0: "0",
  KP_1: "1",
  KP_2: "2",
  KP_3: "3",
  KP_4: "4",
  KP_5: "5",
  KP_6: "6",
  KP_7: "7",
  KP_8: "8",
  KP_9: "9",
};

export function stripKeyModifiers(key: string): string {
  return key.includes("+") ? key.slice(key.lastIndexOf("+") + 1) : key;
}

export function isShiftSym(sym: number, key: string): boolean {
  const bare = stripKeyModifiers(key);
  return sym === SYM_SHIFT_L || sym === SYM_SHIFT_R || bare === "Shift_L" || bare === "Shift_R";
}

export function isShiftTabKey(sym: number, key: string, states: number): boolean {
  const bare = stripKeyModifiers(key);
  if (sym === SYM_ISO_LEFT_TAB || bare === "ISO_Left_Tab") {
    return true;
  }
  return (
    (sym === SYM_TAB || sym === SYM_KP_TAB || bare === "Tab" || bare === "KP_Tab") &&
    (states & MOD_SHIFT) !== 0
  );
}

export function isTabKey(sym: number, key: string): boolean {
  const bare = stripKeyModifiers(key);
  return sym === SYM_TAB || sym === SYM_KP_TAB || bare === "Tab" || bare === "KP_Tab";
}

export function isLeftKey(sym: number, key: string): boolean {
  const bare = stripKeyModifiers(key);
  return sym === SYM_LEFT || sym === SYM_KP_LEFT || bare === "Left" || bare === "KP_Left";
}

export function isRightKey(sym: number, key: string): boolean {
  const bare = stripKeyModifiers(key);
  return sym === SYM_RIGHT || sym === SYM_KP_RIGHT || bare === "Right" || bare === "KP_Right";
}

export function isUpKey(sym: number, key: string): boolean {
  const bare = stripKeyModifiers(key);
  return sym === SYM_UP || sym === SYM_KP_UP || bare === "Up" || bare === "KP_Up";
}

export function isDownKey(sym: number, key: string): boolean {
  const bare = stripKeyModifiers(key);
  return sym === SYM_DOWN || sym === SYM_KP_DOWN || bare === "Down" || bare === "KP_Down";
}

export function isPageUpKey(sym: number, key: string): boolean {
  const bare = stripKeyModifiers(key);
  return (
    sym === SYM_PAGE_UP ||
    sym === SYM_KP_PAGE_UP ||
    bare === "Page_Up" ||
    bare === "Prior" ||
    bare === "KP_Page_Up" ||
    bare === "KP_Prior"
  );
}

export function isPageDownKey(sym: number, key: string): boolean {
  const bare = stripKeyModifiers(key);
  return (
    sym === SYM_PAGE_DOWN ||
    sym === SYM_KP_PAGE_DOWN ||
    bare === "Page_Down" ||
    bare === "Next" ||
    bare === "KP_Page_Down" ||
    bare === "KP_Next"
  );
}

export function isHomeOrEndKey(sym: number, key: string): boolean {
  const bare = stripKeyModifiers(key);
  return (
    sym === SYM_HOME ||
    sym === SYM_KP_HOME ||
    sym === SYM_END ||
    sym === SYM_KP_END ||
    bare === "Home" ||
    bare === "KP_Home" ||
    bare === "End" ||
    bare === "KP_End"
  );
}

export function isDeleteKey(sym: number, key: string): boolean {
  const bare = stripKeyModifiers(key);
  return sym === SYM_DELETE || sym === SYM_KP_DELETE || bare === "Delete" || bare === "KP_Delete";
}

export function extractPrintableChar(sym: number, key: string): string | null {
  if (sym >= 32 && sym <= 126) {
    return String.fromCharCode(sym);
  }
  if (sym >= SYM_KP_0 && sym <= SYM_KP_9) {
    return String.fromCharCode(48 + (sym - SYM_KP_0));
  }
  switch (sym) {
    case SYM_KP_SPACE:
      return " ";
    case SYM_KP_MULTIPLY:
      return "*";
    case SYM_KP_ADD:
      return "+";
    case SYM_KP_SEPARATOR:
      return ",";
    case SYM_KP_SUBTRACT:
      return "-";
    case SYM_KP_DECIMAL:
      return ".";
    case SYM_KP_DIVIDE:
      return "/";
    case SYM_KP_EQUAL:
      return "=";
  }

  const stripped = stripKeyModifiers(key);
  if (stripped.length === 1 && stripped.charCodeAt(0) >= 32 && stripped.charCodeAt(0) <= 126) {
    return stripped;
  }
  if (KEY_NAME_TO_ASCII[stripped]) {
    return KEY_NAME_TO_ASCII[stripped];
  }
  return null;
}

export function extractCtrlLetter(sym: number, key: string): string {
  if (sym >= 65 && sym <= 90) {
    return String.fromCharCode(sym + 32);
  }
  if (sym >= 97 && sym <= 122) {
    return String.fromCharCode(sym);
  }
  const bare = stripKeyModifiers(key);
  if (bare.length === 1 && /^[a-zA-Z]$/.test(bare)) {
    return bare.toLowerCase();
  }
  return "";
}

export function resolveSimulatedKeySym(bare: string, explicitSym?: number): number {
  if (explicitSym !== undefined) return explicitSym;
  if (bare.length === 1) return bare.charCodeAt(0);
  switch (bare) {
    case "BackSpace":
      return SYM_BACKSPACE;
    case "Return":
      return SYM_RETURN;
    case "KP_Enter":
      return SYM_KP_ENTER;
    case "Escape":
      return SYM_ESCAPE;
    case "space":
      return SYM_SPACE;
    case "ISO_Left_Tab":
      return SYM_ISO_LEFT_TAB;
    case "Tab":
      return SYM_TAB;
    case "Up":
      return SYM_UP;
    case "Down":
      return SYM_DOWN;
    case "Left":
      return SYM_LEFT;
    case "Right":
      return SYM_RIGHT;
    case "Home":
      return SYM_HOME;
    case "End":
      return SYM_END;
    case "Delete":
      return SYM_DELETE;
    case "Page_Up":
      return SYM_PAGE_UP;
    case "Page_Down":
      return SYM_PAGE_DOWN;
    case "F4":
      return SYM_F4;
    case "Shift_L":
      return SYM_SHIFT_L;
    case "Shift_R":
      return SYM_SHIFT_R;
    case "Alt_L":
      return SYM_ALT_L;
    case "Alt_R":
      return SYM_ALT_R;
    default:
      return 0;
  }
}

export function findAuxDelimiterIndex(rawInput: string): number {
  if (!rawInput || rawInput.startsWith("[") || rawInput.startsWith("`")) return -1;
  const bIdx = rawInput.indexOf("[");
  const gIdx = rawInput.indexOf("`");
  let candidateIdx = -1;
  if (bIdx > 0 && gIdx > 0) candidateIdx = Math.min(bIdx, gIdx);
  else if (bIdx > 0) candidateIdx = bIdx;
  else if (gIdx > 0) candidateIdx = gIdx;
  if (candidateIdx > 0 && rawInput.slice(0, candidateIdx).replace(/'/g, "").length > 0) {
    return candidateIdx;
  }
  return -1;
}

export function deletePreviousSyllable(rawInput: string, schemaId: string): string {
  if (!rawInput) return "";
  if (rawInput.startsWith("/") || rawInput.startsWith("=")) {
    return rawInput.replace(/\s*\S+\s*$/, "");
  }

  // Strip trailing `[aux` or `` `aux `` filter in one chord
  const auxIdx = findAuxDelimiterIndex(rawInput);
  if (auxIdx > 0) {
    return rawInput.slice(0, auxIdx);
  }

  const trimmed = rawInput.replace(/'+$/, "");
  if (!trimmed) return "";

  const expanded = expandInputBySchema(trimmed, schemaId);
  const spans = (
    expanded as ExpandedInput & {
      spans?: Array<{ syllable: string; rawStart: number; rawEnd: number }>;
    }
  ).spans;

  if (Array.isArray(spans) && spans.length > 0) {
    const lastSpan = spans[spans.length - 1];
    const cut = Math.max(0, Math.min(trimmed.length - 1, lastSpan.rawStart));
    return trimmed.slice(0, cut).replace(/'+$/, "");
  }

  const lastApos = trimmed.lastIndexOf("'");
  const tailPart = lastApos === -1 ? trimmed : trimmed.slice(lastApos + 1);
  const schema = getSchema(schemaId);
  if (schema.type === "shuangpin") {
    const step = tailPart.length % 2 === 1 ? 1 : Math.min(2, tailPart.length);
    return trimmed.slice(0, trimmed.length - step).replace(/'+$/, "");
  }

  const qSyls = segmentQuanpinChunk(tailPart);
  const step = qSyls.length > 0 ? qSyls[qSyls.length - 1].length : 1;
  return trimmed.slice(0, Math.max(0, trimmed.length - step)).replace(/'+$/, "");
}

export function computeFallbackSpans(
  rawInput: string,
  schemaType: "quanpin" | "shuangpin" | "chiboard" | "wubi",
  syllables: string[]
): Array<{ syllable: string; rawStart: number; rawEnd: number }> {
  const auxIdx = findAuxDelimiterIndex(rawInput);
  const mainEnd = auxIdx > 0 ? auxIdx : rawInput.length;
  const spans: Array<{ syllable: string; rawStart: number; rawEnd: number }> = [];
  let pos = 0;

  for (let i = 0; i < syllables.length; i++) {
    while (pos < mainEnd && rawInput[pos] === "'") {
      pos++;
    }
    const syl = syllables[i];
    const start = pos;
    let step = schemaType === "shuangpin" ? 2 : syl.length;
    if (pos + step > mainEnd) {
      step = Math.max(0, mainEnd - pos);
    }
    pos += step;
    spans.push({
      syllable: syl,
      rawStart: start,
      rawEnd: i === syllables.length - 1 ? rawInput.length : pos,
    });
  }
  return spans;
}

export function mapChinesePunct(ch: string, session: Session, isComposing: boolean): string | null {
  switch (ch) {
    case ",":
      return "，";
    case ".":
      return "。";
    case "?":
      return "？";
    case "!":
      return "！";
    case ";":
      return "；";
    case ":":
      return "：";
    case "(":
      return "（";
    case ")":
      return "）";
    case "<":
      return "《";
    case ">":
      return "》";
    case "\\":
      return "、";
    case "[":
      return "【";
    case "]":
      return "】";
    case "$":
      return "￥";
    case "^":
      return "……";
    case "_":
      return "——";
    case '"': {
      const out = session.quoteDoubleOpen ? "“" : "”";
      session.quoteDoubleOpen = !session.quoteDoubleOpen;
      return out;
    }
    case "'": {
      if (isComposing) return null; // syllable separator when composing
      const out = session.quoteSingleOpen ? "‘" : "’";
      session.quoteSingleOpen = !session.quoteSingleOpen;
      return out;
    }
    default:
      return null;
  }
}

export function popLastCodePoint(s: string): string {
  const arr = Array.from(s);
  arr.pop();
  return arr.join("");
}
