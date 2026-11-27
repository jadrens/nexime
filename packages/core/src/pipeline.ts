import type {
  CandidateBadge,
  KeyInputEvent,
  RenderState,
  RichCandidate,
  Segment,
  TranslationContext,
} from "@nexime/sdk";
import { HyprlandCursorResolver } from "./hyprland";
import { copyImageToWaylandClipboard, PluginHost } from "./plugin_host";
import {
  expandInputBySchema,
  getSchema,
  hasSchema,
  segmentQuanpinChunk,
  shouldConsumeSemicolonAsShuangpin,
  VALID_SYLLABLES,
  type ExpandedInput,
} from "./schemas";
import { Session, SessionManager } from "./session";
import { QwenDaemonTranslator } from "./translators/qwen_daemon";
import { SqliteLexiconTranslator } from "./translators/sqlite_lexicon";
import { UserDictTranslator } from "./translators/user_dict";

// Fcitx5 KeyState bitmasks
const MOD_SHIFT = 1 << 0; // 1
const MOD_CTRL = 1 << 2; // 4
const MOD_ALT = 1 << 3; // 8
const MOD_SUPER = 1 << 6; // 64

// Fcitx5 / X11 KeySyms
const SYM_SPACE = 32;
const SYM_GRAVE = 96;
const SYM_ISO_LEFT_TAB = 65056;
const SYM_BACKSPACE = 65288;
const SYM_TAB = 65289;
const SYM_RETURN = 65293;
const SYM_ESCAPE = 65307;
const SYM_HOME = 65360;
const SYM_LEFT = 65361;
const SYM_UP = 65362;
const SYM_RIGHT = 65363;
const SYM_DOWN = 65364;
const SYM_PAGE_UP = 65365;
const SYM_PAGE_DOWN = 65366;
const SYM_END = 65367;
const SYM_KP_SPACE = 65408;
const SYM_KP_TAB = 65417;
const SYM_KP_ENTER = 65421;
const SYM_KP_HOME = 65429;
const SYM_KP_LEFT = 65430;
const SYM_KP_UP = 65431;
const SYM_KP_RIGHT = 65432;
const SYM_KP_DOWN = 65433;
const SYM_KP_PAGE_UP = 65434;
const SYM_KP_PAGE_DOWN = 65435;
const SYM_KP_END = 65436;
const SYM_KP_DELETE = 65439;
const SYM_KP_MULTIPLY = 65450;
const SYM_KP_ADD = 65451;
const SYM_KP_SEPARATOR = 65452;
const SYM_KP_SUBTRACT = 65453;
const SYM_KP_DECIMAL = 65454;
const SYM_KP_DIVIDE = 65455;
const SYM_KP_0 = 65456;
const SYM_KP_9 = 65465;
const SYM_KP_EQUAL = 65469;
const SYM_F4 = 65473;
const SYM_SHIFT_L = 65505;
const SYM_SHIFT_R = 65506;
const SYM_DELETE = 65535;

const SHIFT_TAP_TIMEOUT_MS = 300;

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

const BUILTIN_COMMAND_PALETTE: Array<{
  cmd: string;
  replace: string;
  title: string;
  desc: string;
}> = [
  { cmd: "/calc", replace: "/calc ", title: "/calc 科学计算器", desc: "支持四则/幂运算/Math函数/进制转换与交互卡片" },
  { cmd: "/bqb", replace: "/bqb", title: "/bqb 表情包画廊", desc: "网格预览 SVG/PNG 表情贴纸，一键复制或上屏" },
  { cmd: "/color", replace: "/color #4f46e5", title: "/color 色彩调色盘", desc: "实时预览 HEX / RGB / HSL 与色卡按钮" },
  { cmd: "/sys", replace: "/sys", title: "/sys 系统监控卡片", desc: "实时读取 Linux CPU 负载与内存占用进度条" },
  { cmd: "/time", replace: "/time", title: "/time 时钟与时间戳", desc: "数字时钟卡片与 ISO / Unix 时间格式" },
  { cmd: "/schema", replace: "/schema", title: "/schema 切换输入方案", desc: "微软双拼 / 小鹤 / 自然码 / 搜狗 / 墨奇 / 全拼" },
  { cmd: "/ui", replace: "/ui", title: "/ui 界面尺寸调节", desc: "极简迷你 / 紧凑默认 / 舒适偏大" },
  { cmd: "/plugins", replace: "/plugins", title: "/plugins 插件热重载中心", desc: "查看已加载 TS 插件与 fs.watch 热重载计数" },
  { cmd: "/wiki", replace: "/wiki 香风智乃", title: "/wiki ACG 百科卡片", desc: "角色设定与萌娘百科富媒体预览卡" },
  { cmd: "/rmb", replace: "/rmb ", title: "/rmb 人民币大写转换", desc: "数字转中文财务大写金额与中文小写数字 (同 R1234.56)" },
  { cmd: "/u", replace: "/u ", title: "/u Unicode 码位查字", desc: "输入十六进制码位输出对应字符 (同 U4e2d → 中)" },
  { cmd: "/html", replace: "/html ", title: "/html 实时 HTML 沙盒", desc: "实时渲染自定义 HTML 富文本组件" },
];

export interface KeyReplyPayload {
  type: "key_reply";
  ic: string;
  seq: number;
  handled: boolean;
  commit: string;
  preedit: string;
  auxUp: string;
  subMode: "中" | "En";
  useOverlay: boolean;
  pageSize: number;
  page: number;
  cursorInPage: number;
  candidates: Array<{ id: string; text: string; comment: string; globalIndex: number }>;
}

export interface StateUpdatePayload {
  type: "state_update";
  ic: string;
  seq: number;
  preedit: string;
  auxUp: string;
  subMode: "中" | "En";
  useOverlay: boolean;
  pageSize: number;
  page: number;
  cursorInPage: number;
  candidates: Array<{ id: string; text: string; comment: string; globalIndex: number }>;
}

const PHONETIC_LEARNABLE_SOURCES = new Set<string>([
  "user_dict",
  "sqlite_lexicon",
  "lexicon_acg",
  "sentence_dag",
  "single_chars",
  "custom_phrase",
  "qwen_daemon",
]);

function stripKeyModifiers(key: string): string {
  return key.includes("+") ? key.slice(key.lastIndexOf("+") + 1) : key;
}

function isShiftSym(sym: number, key: string): boolean {
  const bare = stripKeyModifiers(key);
  return sym === SYM_SHIFT_L || sym === SYM_SHIFT_R || bare === "Shift_L" || bare === "Shift_R";
}

function isShiftTabKey(sym: number, key: string, states: number): boolean {
  const bare = stripKeyModifiers(key);
  if (sym === SYM_ISO_LEFT_TAB || bare === "ISO_Left_Tab") {
    return true;
  }
  return (
    (sym === SYM_TAB || sym === SYM_KP_TAB || bare === "Tab" || bare === "KP_Tab") &&
    (states & MOD_SHIFT) !== 0
  );
}

function isTabKey(sym: number, key: string): boolean {
  const bare = stripKeyModifiers(key);
  return sym === SYM_TAB || sym === SYM_KP_TAB || bare === "Tab" || bare === "KP_Tab";
}

function isLeftKey(sym: number, key: string): boolean {
  const bare = stripKeyModifiers(key);
  return sym === SYM_LEFT || sym === SYM_KP_LEFT || bare === "Left" || bare === "KP_Left";
}

function isRightKey(sym: number, key: string): boolean {
  const bare = stripKeyModifiers(key);
  return sym === SYM_RIGHT || sym === SYM_KP_RIGHT || bare === "Right" || bare === "KP_Right";
}

function isUpKey(sym: number, key: string): boolean {
  const bare = stripKeyModifiers(key);
  return sym === SYM_UP || sym === SYM_KP_UP || bare === "Up" || bare === "KP_Up";
}

function isDownKey(sym: number, key: string): boolean {
  const bare = stripKeyModifiers(key);
  return sym === SYM_DOWN || sym === SYM_KP_DOWN || bare === "Down" || bare === "KP_Down";
}

function isPageUpKey(sym: number, key: string): boolean {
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

function isPageDownKey(sym: number, key: string): boolean {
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

function isHomeOrEndKey(sym: number, key: string): boolean {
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

function isDeleteKey(sym: number, key: string): boolean {
  const bare = stripKeyModifiers(key);
  return sym === SYM_DELETE || sym === SYM_KP_DELETE || bare === "Delete" || bare === "KP_Delete";
}

function extractPrintableChar(sym: number, key: string): string | null {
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

function extractCtrlLetter(sym: number, key: string): string {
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

function findAuxDelimiterIndex(rawInput: string): number {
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

function deletePreviousSyllable(rawInput: string, schemaId: string): string {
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

function computeFallbackSpans(
  rawInput: string,
  schemaType: "quanpin" | "shuangpin",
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

function mapChinesePunct(ch: string, session: Session, isComposing: boolean): string | null {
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

function isFreeformArgCommand(rawInput: string): boolean {
  if (rawInput.startsWith("=")) return true;
  const lower = rawInput.toLowerCase();
  return (
    lower === "/calc" ||
    lower.startsWith("/calc ") ||
    lower === "/color" ||
    lower.startsWith("/color ") ||
    lower === "/html" ||
    lower.startsWith("/html ") ||
    lower === "/wiki" ||
    lower.startsWith("/wiki ") ||
    lower === "/rmb" ||
    lower.startsWith("/rmb ") ||
    lower === "/u" ||
    lower.startsWith("/u ") ||
    lower === "/unicode" ||
    lower.startsWith("/unicode ")
  );
}

function popLastCodePoint(s: string): string {
  const arr = Array.from(s);
  arr.pop();
  return arr.join("");
}

export function mergeBadges(
  a?: CandidateBadge[],
  b?: CandidateBadge[]
): CandidateBadge[] | undefined {
  if (!a?.length && !b?.length) return undefined;
  const seen = new Set<string>();
  const merged: CandidateBadge[] = [];
  for (const item of [...(a ?? []), ...(b ?? [])]) {
    if (!seen.has(item.text)) {
      seen.add(item.text);
      merged.push(item);
    }
  }
  return merged;
}

export class NeximePipeline {
  readonly sessions: SessionManager;
  readonly pluginHost: PluginHost;
  readonly userDict: UserDictTranslator;
  readonly lexicon: SqliteLexiconTranslator;
  readonly qwenDaemon: QwenDaemonTranslator;
  readonly hyprland: HyprlandCursorResolver;

  public getOverlayCount: () => number = () => 0;
  public onAsyncStateUpdate?: (
    stateUpdate: StateUpdatePayload,
    renderState: RenderState
  ) => void;
  public onExternalCommit?: (ic: string, text: string) => void;
  public onRenderBroadcast?: (renderState: RenderState) => void;

  constructor(options?: {
    pluginHost?: PluginHost;
    userDict?: UserDictTranslator;
    lexicon?: SqliteLexiconTranslator;
    qwenDaemon?: QwenDaemonTranslator;
    hyprland?: HyprlandCursorResolver;
    defaultSchemaId?: string;
    persistConfig?: boolean;
  }) {
    this.sessions = new SessionManager({
      defaultSchemaId: options?.defaultSchemaId,
      persistConfig: options?.persistConfig,
    });
    this.pluginHost = options?.pluginHost ?? new PluginHost();
    this.userDict = options?.userDict ?? new UserDictTranslator();
    this.lexicon = options?.lexicon ?? new SqliteLexiconTranslator();
    this.qwenDaemon = options?.qwenDaemon ?? new QwenDaemonTranslator();
    this.hyprland = options?.hyprland ?? new HyprlandCursorResolver();

    const prevOnCacheRefreshed = this.hyprland.onCacheRefreshed;
    this.hyprland.onCacheRefreshed = () => {
      prevOnCacheRefreshed?.();
      const active = this.sessions.getActive();
      if (!active.englishMode && active.rawInput.length > 0) {
        this.broadcastSessionRender(active);
      }
    };
  }

  private computeUseOverlay(session: Session): boolean {
    return this.getOverlayCount() > 0 && !session.forceClassicUI;
  }

  private summarizeForBridge(session: Session): Array<{
    id: string;
    text: string;
    comment: string;
    globalIndex: number;
  }> {
    const baseOffset = Math.max(0, session.page) * Math.max(1, session.pageSize);
    return session.pageCandidates.map((c, idx) => ({
      id: c.id,
      text: c.displayText || c.text,
      comment: c.comment || "",
      globalIndex: baseOffset + idx,
    }));
  }

  private buildKeyReply(
    session: Session,
    handled: boolean,
    commit = ""
  ): KeyReplyPayload {
    const visible = !session.englishMode && session.rawInput.length > 0;
    return {
      type: "key_reply",
      ic: session.ic,
      seq: session.seq,
      handled,
      commit,
      preedit: visible ? session.preedit : "",
      auxUp: visible ? session.auxUp : "",
      subMode: session.englishMode ? "En" : "中",
      useOverlay: this.computeUseOverlay(session),
      pageSize: session.pageSize,
      page: visible ? session.page : 0,
      cursorInPage: visible ? session.cursorInPage : 0,
      candidates: visible ? this.summarizeForBridge(session) : [],
    };
  }

  private buildStateUpdate(session: Session): StateUpdatePayload {
    const visible = !session.englishMode && session.rawInput.length > 0;
    return {
      type: "state_update",
      ic: session.ic,
      seq: session.seq,
      preedit: visible ? session.preedit : "",
      auxUp: visible ? session.auxUp : "",
      subMode: session.englishMode ? "En" : "中",
      useOverlay: this.computeUseOverlay(session),
      pageSize: session.pageSize,
      page: visible ? session.page : 0,
      cursorInPage: visible ? session.cursorInPage : 0,
      candidates: visible ? this.summarizeForBridge(session) : [],
    };
  }

  broadcastSessionRender(session: Session): RenderState {
    const anchor = this.hyprland.resolveSync(session.lastCursor);
    const rs = session.toRenderState(anchor);
    this.onRenderBroadcast?.(rs);
    return rs;
  }

  handleReset(ic: string, reason?: string): { type: "ack"; commit: string } {
    const session = this.sessions.getOrCreate(ic);
    session.shiftAlonePending = false;
    session.shiftPressAt = 0;
    let commit = "";
    if (reason === "switch_im" && session.rawInput.length > 0) {
      commit = session.rawInput;
      session.appendCommittedContext(commit);
    }
    session.clearCompose();
    this.broadcastSessionRender(session);
    return { type: "ack", commit };
  }

  private trackIdlePassthroughContext(
    session: Session,
    sym: number,
    bareKey: string,
    ch: string | null
  ): void {
    if (sym === SYM_BACKSPACE || bareKey === "BackSpace") {
      session.popCommittedContext();
    } else if (sym === SYM_SPACE || sym === SYM_KP_SPACE || ch === " ") {
      session.appendCommittedContext(" ");
    } else if (ch && ch.charCodeAt(0) >= 33 && ch.charCodeAt(0) <= 126) {
      session.appendCommittedContext(ch);
    }
  }

  private commitEntireCompositionSync(session: Session): string {
    let out = "";
    let guard = 0;
    while (session.rawInput.length > 0 && guard++ < 16) {
      out +=
        session.allCandidates.length > 0
          ? this.executeCandidateSelectionSync(session, session.globalCursor)
          : this.commitRawInput(session);
    }
    return out;
  }

  private deleteHighlightedUserWord(session: Session): void {
    const cand = session.highlightedCandidate;
    const seg = session.segments[0];
    if (!cand || !seg || (seg.tag !== "pinyin" && seg.tag !== "shuangpin")) return;
    const fullPyKey = seg.expandedPinyin.replace(/'/g, "").toLowerCase();
    const consumed = cand.consumedSyllables;
    const candPyKey =
      consumed && seg.syllables && consumed < seg.syllables.length
        ? seg.syllables.slice(0, consumed).join("").toLowerCase()
        : fullPyKey;
    if (candPyKey) {
      this.userDict.deleteWord?.(candPyKey, cand.text);
    }
  }

  handleKeyEvent(
    event: KeyInputEvent & { forceClassicUI?: boolean }
  ): KeyReplyPayload {
    const ic = typeof event.ic === "string" && event.ic ? event.ic : "default";
    const session = this.sessions.getOrCreate(ic);
    if (typeof event.program === "string" && event.program) {
      session.program = event.program;
    }
    if (typeof event.seq === "number" && Number.isFinite(event.seq) && event.seq >= 0) {
      session.seq = Math.max(session.seq, Math.trunc(event.seq));
    }
    if (typeof event.forceClassicUI === "boolean") {
      session.forceClassicUI = event.forceClassicUI;
    }
    if (
      event.cursor &&
      typeof event.cursor === "object" &&
      typeof event.cursor.x === "number" &&
      Number.isFinite(event.cursor.x) &&
      typeof event.cursor.y === "number" &&
      Number.isFinite(event.cursor.y)
    ) {
      session.lastCursor = event.cursor;
    }
    session.effectiveContext(typeof event.ctx === "string" ? event.ctx : undefined);

    const sym =
      typeof event.sym === "number" && Number.isFinite(event.sym) ? Math.trunc(event.sym) : 0;
    const key = typeof event.key === "string" ? event.key : "";
    const bareKey = stripKeyModifiers(key);
    const states =
      typeof event.states === "number" && Number.isFinite(event.states)
        ? Math.trunc(event.states)
        : 0;
    const isRelease = Boolean(event.isRelease);
    const safeEvent: KeyInputEvent = {
      ic,
      program: session.program,
      seq: session.seq,
      sym,
      key,
      states,
      isRelease,
      ctx: typeof event.ctx === "string" ? event.ctx : "",
      cursor: session.lastCursor,
    };
    const hasCtrlAltSuper = (states & (MOD_CTRL | MOD_ALT | MOD_SUPER)) !== 0;

    // 1. Bare Shift_L / Shift_R tap processor (<= 300ms timeout)
    if (isShiftSym(sym, key)) {
      if (!isRelease) {
        if (!hasCtrlAltSuper) {
          if (!session.shiftAlonePending) {
            session.shiftAlonePending = true;
            session.shiftPressAt = Date.now();
          }
        } else {
          session.shiftAlonePending = false;
          session.shiftPressAt = 0;
        }
        return this.buildKeyReply(session, false);
      } else {
        const elapsed =
          session.shiftPressAt > 0 ? Date.now() - session.shiftPressAt : SHIFT_TAP_TIMEOUT_MS + 1;
        const isValidTap =
          session.shiftAlonePending && !hasCtrlAltSuper && elapsed <= SHIFT_TAP_TIMEOUT_MS;
        session.shiftAlonePending = false;
        session.shiftPressAt = 0;
        if (isValidTap) {
          session.englishMode = !session.englishMode;
          let commitOnToggle = "";
          if (session.englishMode && session.rawInput.length > 0) {
            commitOnToggle = session.rawInput;
            session.appendCommittedContext(commitOnToggle);
          }
          session.clearCompose();
          this.broadcastSessionRender(session);
          return this.buildKeyReply(session, true, commitOnToggle);
        }
        return this.buildKeyReply(session, false);
      }
    }

    // Any non-Shift key cancels bare-Shift tap tracking
    session.shiftAlonePending = false;
    session.shiftPressAt = 0;

    // Ignore non-Shift key releases
    if (isRelease) {
      return this.buildKeyReply(session, false);
    }

    // 1.5. Rime F4 / Ctrl+` schema switcher shortcut
    const isCtrlGrave =
      (states & MOD_CTRL) !== 0 &&
      (sym === SYM_GRAVE || bareKey === "grave" || bareKey === "`");
    if (sym === SYM_F4 || bareKey === "F4" || isCtrlGrave) {
      session.englishMode = false;
      if (session.rawInput === "/schema") {
        session.clearCompose();
      } else {
        session.rawInput = "/schema";
        this.runPipelineForSession(session);
      }
      this.broadcastSessionRender(session);
      return this.buildKeyReply(session, true);
    }

    // 1.8. Composing Ctrl / Shift+Delete chords BEFORE `if (hasCtrlAltSuper)`
    if (!session.englishMode && session.rawInput.length > 0) {
      const pureCtrl =
        (states & MOD_CTRL) !== 0 && (states & (MOD_ALT | MOD_SUPER)) === 0;
      const shiftDelete =
        (states & MOD_SHIFT) !== 0 &&
        (states & (MOD_CTRL | MOD_ALT | MOD_SUPER)) === 0 &&
        isDeleteKey(sym, key);

      if (shiftDelete) {
        this.deleteHighlightedUserWord(session);
        this.runPipelineForSession(session);
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true);
      }

      if (pureCtrl) {
        const ctrlCh = extractCtrlLetter(sym, key);
        const inCmd =
          session.rawInput.startsWith("/") || session.rawInput.startsWith("=");

        if (sym === SYM_BACKSPACE || bareKey === "BackSpace" || ctrlCh === "w") {
          session.rawInput = deletePreviousSyllable(session.rawInput, session.schemaId);
          if (session.rawInput.length === 0) {
            session.clearCompose();
          } else {
            this.runPipelineForSession(session);
          }
          this.broadcastSessionRender(session);
          return this.buildKeyReply(session, true);
        }

        if (ctrlCh === "u" || ctrlCh === "g") {
          session.clearCompose();
          this.broadcastSessionRender(session);
          return this.buildKeyReply(session, true);
        }

        if (ctrlCh === "h") {
          session.rawInput = popLastCodePoint(session.rawInput);
          if (session.rawInput.length === 0) {
            session.clearCompose();
          } else {
            this.runPipelineForSession(session);
          }
          this.broadcastSessionRender(session);
          return this.buildKeyReply(session, true);
        }

        if (ctrlCh === "m") {
          const commit = inCmd
            ? this.executeCandidateSelectionSync(session, session.globalCursor)
            : this.commitRawInput(session);
          this.broadcastSessionRender(session);
          return this.buildKeyReply(session, true, commit);
        }

        if (ctrlCh === "n" || ctrlCh === "j") {
          session.moveCursor(1);
          this.broadcastSessionRender(session);
          return this.buildKeyReply(session, true);
        }

        if (ctrlCh === "p") {
          session.moveCursor(-1);
          this.broadcastSessionRender(session);
          return this.buildKeyReply(session, true);
        }

        if (ctrlCh === "k") {
          this.deleteHighlightedUserWord(session);
          this.runPipelineForSession(session);
          this.broadcastSessionRender(session);
          return this.buildKeyReply(session, true);
        }
      }
    }

    // 2. Custom plugin processors (runs BEFORE Ctrl/Alt/Super passthrough so plugins like cloud_llm can bind Alt+Return!)
    if (!session.englishMode) {
      for (const proc of this.pluginHost.getProcessors()) {
        try {
          const res = proc.process(safeEvent, session);
          if (res.status === "noop_passthrough") {
            return this.buildKeyReply(session, false);
          }
          if (res.status === "accepted") {
            const commit = res.commit ?? "";
            if (commit) {
              session.appendCommittedContext(commit);
              session.clearCompose();
            } else if (session.rawInput.length > 0) {
              this.runPipelineForSession(session);
            } else {
              session.clearCompose();
            }
            this.broadcastSessionRender(session);
            return this.buildKeyReply(session, true, commit);
          }
        } catch (err) {
          console.error(`[Pipeline] Processor ${proc.name} error:`, err);
        }
      }
    }

    // 3. Unhandled Ctrl / Alt / Super combos pass straight through to OS/application
    if (hasCtrlAltSuper) {
      return this.buildKeyReply(session, false);
    }

    const ch = extractPrintableChar(sym, key);

    // 4. English mode passthrough (still tracks rolling context for seamless mode switching)
    if (session.englishMode) {
      this.trackIdlePassthroughContext(session, sym, bareKey, ch);
      return this.buildKeyReply(session, false);
    }

    const composing = session.rawInput.length > 0;
    const inCommandMode =
      session.rawInput.startsWith("/") || session.rawInput.startsWith("=");

    // 5. Command / Quick-Math mode processor (`/...` or `=...`)
    if (!composing && (ch === "/" || ch === "=")) {
      session.rawInput = ch;
      this.runPipelineForSession(session);
      this.broadcastSessionRender(session);
      return this.buildKeyReply(session, true);
    }

    if (inCommandMode) {
      if (sym === SYM_ESCAPE || bareKey === "Escape") {
        session.clearCompose();
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true);
      }
      if (sym === SYM_BACKSPACE || bareKey === "BackSpace") {
        session.rawInput = popLastCodePoint(session.rawInput);
        if (session.rawInput.length === 0) {
          session.clearCompose();
        } else {
          this.runPipelineForSession(session);
        }
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true);
      }
      if (isShiftTabKey(sym, key, states) || isUpKey(sym, key) || isLeftKey(sym, key)) {
        session.moveCursor(-1);
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true);
      }
      if (isTabKey(sym, key) || isDownKey(sym, key) || isRightKey(sym, key)) {
        session.moveCursor(1);
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true);
      }
      if (isPageUpKey(sym, key)) {
        session.movePage(-1);
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true);
      }
      if (isPageDownKey(sym, key)) {
        session.movePage(1);
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true);
      }
      if (
        sym === SYM_RETURN ||
        sym === SYM_KP_ENTER ||
        bareKey === "Return" ||
        bareKey === "KP_Enter"
      ) {
        const commit = this.executeCandidateSelectionSync(session, session.globalCursor);
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true, commit);
      }

      const freeform = isFreeformArgCommand(session.rawInput);
      if (!freeform && (states & MOD_SHIFT) === 0) {
        if (ch === "-") {
          session.movePage(-1);
          this.broadcastSessionRender(session);
          return this.buildKeyReply(session, true);
        }
        if (ch === "=") {
          session.movePage(1);
          this.broadcastSessionRender(session);
          return this.buildKeyReply(session, true);
        }
      }

      // Unshifted 1..9 selects candidates in menu/gallery commands (/bqb, /schema, /plugins, /time, /sys)
      if (
        !freeform &&
        ch &&
        ch >= "1" &&
        ch <= "9" &&
        (states & MOD_SHIFT) === 0 &&
        session.pageCandidates.length > 0 &&
        session.rawInput !== "/"
      ) {
        const idx = ch.charCodeAt(0) - 49;
        if (idx < session.pageCandidates.length) {
          const commit = this.executeCandidateSelectionSync(
            session,
            session.page * session.pageSize + idx
          );
          this.broadcastSessionRender(session);
          return this.buildKeyReply(session, true, commit);
        }
      }

      // Space in zero-arg instant commands (/sys, /time, /date, /schema, /plugins, /hello) selects;
      // in /bqb or /img without space yet, appends space to allow `/bqb cat` query filtering!
      if (sym === SYM_SPACE || sym === SYM_KP_SPACE || ch === " ") {
        const lower = session.rawInput.toLowerCase();
        const isZeroArgSelect =
          lower === "/sys" ||
          lower === "/time" ||
          lower === "/date" ||
          lower === "/schema" ||
          lower === "/ui" ||
          lower === "/plugins" ||
          lower === "/hello";
        if (isZeroArgSelect && session.allCandidates.length > 0) {
          const commit = this.executeCandidateSelectionSync(session, session.globalCursor);
          this.broadcastSessionRender(session);
          return this.buildKeyReply(session, true, commit);
        }
        session.rawInput += " ";
        this.runPipelineForSession(session);
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true);
      }

      if (ch && ch.charCodeAt(0) >= 32 && ch.charCodeAt(0) <= 126) {
        session.rawInput += ch;
        this.runPipelineForSession(session);
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true);
      }

      return this.buildKeyReply(session, true);
    }

    // 6. Normal Pinyin / Shuangpin composing navigation & selection
    if (composing) {
      if (sym === SYM_ESCAPE || bareKey === "Escape") {
        session.clearCompose();
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true);
      }
      if (sym === SYM_BACKSPACE || bareKey === "BackSpace") {
        session.rawInput = popLastCodePoint(session.rawInput);
        if (session.rawInput.length === 0) {
          session.clearCompose();
        } else {
          this.runPipelineForSession(session);
        }
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true);
      }
      if (isShiftTabKey(sym, key, states) || isUpKey(sym, key) || isLeftKey(sym, key)) {
        session.moveCursor(-1);
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true);
      }
      if (isTabKey(sym, key) || isDownKey(sym, key) || isRightKey(sym, key)) {
        session.moveCursor(1);
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true);
      }
      if (isHomeOrEndKey(sym, key) || isDeleteKey(sym, key)) {
        return this.buildKeyReply(session, true);
      }
      if (isPageUpKey(sym, key) || (ch === "-" && (states & MOD_SHIFT) === 0)) {
        session.movePage(-1);
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true);
      }
      if (isPageDownKey(sym, key) || (ch === "=" && (states & MOD_SHIFT) === 0)) {
        session.movePage(1);
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true);
      }
      if (sym === SYM_SPACE || sym === SYM_KP_SPACE || ch === " ") {
        const commit =
          session.allCandidates.length > 0
            ? this.executeCandidateSelectionSync(session, session.globalCursor)
            : this.commitRawInput(session);
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true, commit);
      }
      if (
        sym === SYM_RETURN ||
        sym === SYM_KP_ENTER ||
        bareKey === "Return" ||
        bareKey === "KP_Enter"
      ) {
        if ((states & MOD_SHIFT) !== 0) {
          const formatted = (session.preedit || session.rawInput)
            .replace(/'+/g, " ")
            .replace(/\s+/g, " ")
            .trim();
          const commit = formatted || session.rawInput;
          session.appendCommittedContext(commit);
          session.clearCompose();
          this.broadcastSessionRender(session);
          return this.buildKeyReply(session, true, commit);
        }
        const commit = this.commitRawInput(session);
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true, commit);
      }

      // Digits while composing: 1..pageSize selects (or no-ops on short last page);
      // 0 or > pageSize (7,8,9) performs Rime ExpressEditor commit of #1 + digit!
      if (ch && ch >= "0" && ch <= "9" && (states & MOD_SHIFT) === 0) {
        const digit = ch.charCodeAt(0) - 48;
        if (digit >= 1 && digit <= session.pageSize) {
          const idx = digit - 1;
          if (idx < session.pageCandidates.length) {
            const commit = this.executeCandidateSelectionSync(
              session,
              session.page * session.pageSize + idx
            );
            this.broadcastSessionRender(session);
            return this.buildKeyReply(session, true, commit);
          }
          // Short last page: swallow without committing
          return this.buildKeyReply(session, true);
        }
        // ExpressEditor commit of current candidate + digit
        const prefix = this.commitEntireCompositionSync(session);
        const fullCommit = prefix + ch;
        session.appendCommittedContext(ch);
        session.clearCompose();
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true, fullCommit);
      }

      if (ch === "'") {
        if (!session.rawInput.endsWith("'")) {
          session.rawInput += "'";
          this.runPipelineForSession(session);
          this.broadcastSessionRender(session);
        }
        return this.buildKeyReply(session, true);
      }
      if (
        ch === ";" &&
        (states & MOD_SHIFT) === 0 &&
        shouldConsumeSemicolonAsShuangpin(session.rawInput, session.schemaId)
      ) {
        session.rawInput += ";";
        this.runPipelineForSession(session);
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true);
      }
      if (
        (ch === "[" || ch === "`") &&
        (states & MOD_SHIFT) === 0 &&
        !session.rawInput.includes("[") &&
        !session.rawInput.includes("`")
      ) {
        session.rawInput += ch;
        this.runPipelineForSession(session);
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true);
      }

      // Uppercase A..Z (or Shift+letter) while composing appends uppercase to rawInput
      if (ch && ((ch >= "A" && ch <= "Z") || (ch >= "a" && ch <= "z" && (states & MOD_SHIFT) !== 0))) {
        session.rawInput += ch.toUpperCase();
        this.runPipelineForSession(session);
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true);
      }
    }

    // 7. Lowercase a..z starts or extends pinyin/shuangpin composition
    if (ch && ch >= "a" && ch <= "z" && (states & MOD_SHIFT) === 0) {
      session.rawInput += ch;
      this.runPipelineForSession(session);
      this.broadcastSessionRender(session);
      return this.buildKeyReply(session, true);
    }

    // 7.5. Protect numeric `.` and `:` (e.g. `3.14`, `12:30`) when idle context ends with `[0-9]`
    if (!composing && (ch === "." || ch === ":")) {
      if (/[0-9]$/.test(session.effectiveContext())) {
        session.appendCommittedContext(ch);
        return this.buildKeyReply(session, false);
      }
    }

    // 8. Chinese punctuation (when composing: commit highlighted candidate + punct!)
    if (ch) {
      const punct = mapChinesePunct(ch, session, composing);
      if (punct) {
        const prefix = composing ? this.commitEntireCompositionSync(session) : "";
        const fullCommit = prefix + punct;
        session.appendCommittedContext(punct);
        session.clearCompose();
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true, fullCommit);
      }
    }

    // 9. Idle passthrough tracking (BackSpace, Space, printable ASCII 33..126)
    this.trackIdlePassthroughContext(session, sym, bareKey, ch);
    return this.buildKeyReply(session, false);
  }

  handleSelectCandidateClassic(ic: string, globalIndex: number): KeyReplyPayload {
    const session = this.sessions.getOrCreate(ic);
    if (
      !Number.isInteger(globalIndex) ||
      globalIndex < 0 ||
      globalIndex >= session.allCandidates.length
    ) {
      return this.buildKeyReply(session, false);
    }
    session.seq += 1;
    const commit = this.executeCandidateSelectionSync(session, globalIndex);
    this.broadcastSessionRender(session);
    return this.buildKeyReply(session, true, commit);
  }

  async handleWebSelectOnPage(ic: string, indexOnPage: number): Promise<void> {
    const session = this.sessions.getOrCreate(ic);
    if (
      !Number.isInteger(indexOnPage) ||
      indexOnPage < 0 ||
      indexOnPage >= session.pageCandidates.length
    ) {
      return;
    }
    const globalIndex = session.page * Math.max(1, session.pageSize) + indexOnPage;
    session.seq += 1;
    const commit = await this.executeCandidateSelectionAsync(session, globalIndex);
    if (commit) {
      this.onExternalCommit?.(session.ic, commit);
    }
    const rs = this.broadcastSessionRender(session);
    this.onAsyncStateUpdate?.(this.buildStateUpdate(session), rs);
  }

  handleWebPage(ic: string, delta: number): void {
    if (!Number.isFinite(delta)) return;
    const session = this.sessions.getOrCreate(ic);
    const prevPage = session.page;
    session.movePage(delta);
    if (session.page !== prevPage) {
      session.seq += 1;
    }
    const rs = this.broadcastSessionRender(session);
    this.onAsyncStateUpdate?.(this.buildStateUpdate(session), rs);
  }

  handleWebDirectCommit(ic: string, text: string): void {
    const session = this.sessions.getOrCreate(ic);
    session.seq += 1;
    session.appendCommittedContext(text);
    session.clearCompose();
    if (text) {
      this.onExternalCommit?.(session.ic, text);
    }
    const rs = this.broadcastSessionRender(session);
    this.onAsyncStateUpdate?.(this.buildStateUpdate(session), rs);
  }

  async handleWebPluginAction(
    ic: string,
    pluginId: string,
    actionId: string,
    payload?: Record<string, unknown>
  ): Promise<void> {
    const session = this.sessions.getOrCreate(ic);
    session.seq += 1;
    let committedText = "";
    let replaced = false;

    await this.pluginHost.executeAction(pluginId, {
      ic: session.ic,
      actionId,
      payload,
      commit: (text: string) => {
        committedText = text;
        session.appendCommittedContext(text);
        session.clearCompose();
      },
      replaceInput: (newInput: string) => {
        replaced = true;
        session.rawInput = newInput;
        if (newInput.length === 0) {
          session.clearCompose();
        } else {
          this.runPipelineForSession(session);
        }
      },
      copyImageToClipboard: copyImageToWaylandClipboard,
    });

    if (committedText) {
      this.onExternalCommit?.(session.ic, committedText);
    } else if (!replaced && session.rawInput.startsWith("/schema")) {
      session.clearCompose();
    }

    const rs = this.broadcastSessionRender(session);
    this.onAsyncStateUpdate?.(this.buildStateUpdate(session), rs);
  }

  handleAsyncProcessorTrigger(ic: string): void {
    const session = this.sessions.getOrCreate(ic);
    if (session.rawInput.length === 0) return;
    session.seq += 1;
    this.runPipelineForSession(session);
    const rs = this.broadcastSessionRender(session);
    this.onAsyncStateUpdate?.(this.buildStateUpdate(session), rs);
  }

  /**
   * Used by /api/simulate for /playground interactive testing (supports either single key or full input string).
   */
  simulateInput(params: {
    ic?: string;
    key?: string;
    sym?: number;
    states?: number;
    isRelease?: boolean;
    input?: string;
    ctx?: string;
    schemaId?: string;
  }): RenderState {
    const ic = params.ic || "playground";
    const session = this.sessions.getOrCreate(ic);
    if (params.schemaId && hasSchema(params.schemaId)) {
      session.schemaId = params.schemaId;
    }
    if (typeof params.ctx === "string") {
      session.effectiveContext(params.ctx);
    }

    if (typeof params.input === "string") {
      session.seq += 1;
      session.rawInput = params.input;
      if (session.rawInput.length === 0) {
        session.clearCompose();
      } else {
        this.runPipelineForSession(session);
      }
      return this.broadcastSessionRender(session);
    }

    const key = params.key || "";
    const bare = stripKeyModifiers(key);
    const sym =
      params.sym ??
      (bare.length === 1
        ? bare.charCodeAt(0)
        : bare === "BackSpace"
          ? SYM_BACKSPACE
          : bare === "Return"
            ? SYM_RETURN
            : bare === "KP_Enter"
              ? SYM_KP_ENTER
              : bare === "Escape"
                ? SYM_ESCAPE
                : bare === "space"
                  ? SYM_SPACE
                  : bare === "ISO_Left_Tab"
                    ? SYM_ISO_LEFT_TAB
                    : bare === "Tab"
                      ? SYM_TAB
                      : bare === "Up"
                        ? SYM_UP
                        : bare === "Down"
                          ? SYM_DOWN
                          : bare === "Left"
                            ? SYM_LEFT
                            : bare === "Right"
                              ? SYM_RIGHT
                              : bare === "Home"
                                ? SYM_HOME
                                : bare === "End"
                                  ? SYM_END
                                  : bare === "Delete"
                                    ? SYM_DELETE
                                    : bare === "Page_Up"
                                      ? SYM_PAGE_UP
                                      : bare === "Page_Down"
                                        ? SYM_PAGE_DOWN
                                        : bare === "F4"
                                          ? SYM_F4
                                          : bare === "Shift_L"
                                            ? SYM_SHIFT_L
                                            : bare === "Shift_R"
                                              ? SYM_SHIFT_R
                                              : 0);

    this.handleKeyEvent({
      ic,
      program: "playground",
      seq: session.seq + 1,
      sym,
      key,
      states: params.states ?? 0,
      isRelease: params.isRelease ?? false,
      ctx: params.ctx ?? (session.hasSurrounding ? session.lastSurroundingCtx : ""),
      cursor: session.lastCursor,
    });
    return this.broadcastSessionRender(session);
  }

  private commitRawInput(session: Session): string {
    const raw = session.rawInput;
    session.appendCommittedContext(raw);
    session.clearCompose();
    return raw;
  }

  private tryApplyProgressivePartialCommit(
    session: Session,
    cand: RichCandidate,
    commitText: string
  ): boolean {
    const seg = session.segments[0];
    if (!seg || (seg.tag !== "pinyin" && seg.tag !== "shuangpin")) {
      return false;
    }
    const totalSyls = seg.syllables?.length ?? 0;
    const consumed = cand.consumedSyllables;
    const spans = seg.spans;
    if (
      typeof consumed !== "number" ||
      !Number.isInteger(consumed) ||
      consumed <= 0 ||
      consumed >= totalSyls ||
      !Array.isArray(spans) ||
      consumed >= spans.length
    ) {
      return false;
    }

    const nextSpan = spans[consumed];
    if (
      !nextSpan ||
      typeof nextSpan.rawStart !== "number" ||
      !Number.isInteger(nextSpan.rawStart) ||
      nextSpan.rawStart <= 0 ||
      nextSpan.rawStart >= session.rawInput.length
    ) {
      return false;
    }

    const consumedSyls = (seg.syllables ?? []).slice(0, consumed);
    const remainingRaw = session.rawInput.slice(nextSpan.rawStart).replace(/^'+/, "");
    if (
      !remainingRaw ||
      remainingRaw.startsWith("[") ||
      remainingRaw.startsWith("`") ||
      remainingRaw === ";"
    ) {
      return false;
    }

    session.partialPrefixText += commitText;
    session.partialSyllables.push(...consumedSyls);
    session.appendCommittedContext(commitText);
    session.rawInput = remainingRaw;
    this.runPipelineForSession(session);
    return true;
  }

  private executeCandidateSelectionSync(session: Session, globalIndex: number): string {
    const cand = session.allCandidates[globalIndex] ?? session.allCandidates[0];
    if (!cand) {
      return this.commitRawInput(session);
    }

    const action = cand.action;
    if (action?.type === "replace_input") {
      session.rawInput = action.newInput ?? "";
      if (session.rawInput.length === 0) {
        session.clearCompose();
      } else {
        this.runPipelineForSession(session);
      }
      return "";
    }

    if (action?.type === "copy_image") {
      if (action.imagePath) {
        void copyImageToWaylandClipboard(action.imagePath);
      }
      const fallbackCommit = action.commitText ?? "";
      if (fallbackCommit) {
        session.appendCommittedContext(fallbackCommit);
      }
      session.clearCompose();
      return fallbackCommit;
    }

    if (action?.type === "plugin_action" && action.pluginId) {
      let syncCommit = "";
      let syncReplaced = false;
      let returnedSync = false;
      void this.pluginHost.executeAction(action.pluginId, {
        ic: session.ic,
        actionId: action.actionId || "default",
        payload: action.payload,
        commit: (text: string) => {
          session.appendCommittedContext(text);
          if (!returnedSync) {
            syncCommit = text;
          } else {
            session.clearCompose();
            session.seq += 1;
            if (text) {
              this.onExternalCommit?.(session.ic, text);
            }
            const rs = this.broadcastSessionRender(session);
            this.onAsyncStateUpdate?.(this.buildStateUpdate(session), rs);
          }
        },
        replaceInput: (newInput: string) => {
          syncReplaced = true;
          session.rawInput = newInput;
          if (newInput.length > 0) {
            this.runPipelineForSession(session);
          } else {
            session.clearCompose();
          }
          if (returnedSync) {
            session.seq += 1;
            const rs = this.broadcastSessionRender(session);
            this.onAsyncStateUpdate?.(this.buildStateUpdate(session), rs);
          }
        },
        copyImageToClipboard: copyImageToWaylandClipboard,
      });
      returnedSync = true;
      if (!syncReplaced) {
        session.clearCompose();
      }
      return syncCommit;
    }

    if (action?.type === "noop") {
      session.clearCompose();
      return "";
    }

    const commitText = action?.commitText ?? cand.text;
    if (this.tryApplyProgressivePartialCommit(session, cand, commitText)) {
      return commitText;
    }

    this.learnIfPhonetic(session, cand, commitText);
    session.appendCommittedContext(commitText);
    session.clearCompose();
    return commitText;
  }

  private async executeCandidateSelectionAsync(
    session: Session,
    globalIndex: number
  ): Promise<string> {
    const cand = session.allCandidates[globalIndex] ?? session.allCandidates[0];
    if (!cand) return "";

    const action = cand.action;
    if (action?.type === "replace_input") {
      session.rawInput = action.newInput ?? "";
      if (session.rawInput.length === 0) {
        session.clearCompose();
      } else {
        this.runPipelineForSession(session);
      }
      return "";
    }

    if (action?.type === "copy_image") {
      if (action.imagePath) {
        await copyImageToWaylandClipboard(action.imagePath);
      }
      const fallbackCommit = action.commitText ?? "";
      if (fallbackCommit) {
        session.appendCommittedContext(fallbackCommit);
      }
      session.clearCompose();
      return fallbackCommit;
    }

    if (action?.type === "plugin_action" && action.pluginId) {
      let committed = "";
      let replaced = false;
      await this.pluginHost.executeAction(action.pluginId, {
        ic: session.ic,
        actionId: action.actionId || "default",
        payload: action.payload,
        commit: (text: string) => {
          committed = text;
          session.appendCommittedContext(text);
        },
        replaceInput: (newInput: string) => {
          replaced = true;
          session.rawInput = newInput;
          if (newInput.length > 0) {
            this.runPipelineForSession(session);
          } else {
            session.clearCompose();
          }
        },
        copyImageToClipboard: copyImageToWaylandClipboard,
      });
      if (!replaced) {
        session.clearCompose();
      }
      return committed;
    }

    if (action?.type === "noop") {
      session.clearCompose();
      return "";
    }

    const commitText = action?.commitText ?? cand.text;
    if (this.tryApplyProgressivePartialCommit(session, cand, commitText)) {
      return commitText;
    }

    this.learnIfPhonetic(session, cand, commitText);
    session.appendCommittedContext(commitText);
    session.clearCompose();
    return commitText;
  }

  private learnIfPhonetic(
    session: Session,
    cand: RichCandidate,
    commitText: string
  ): void {
    if (!PHONETIC_LEARNABLE_SOURCES.has(cand.source)) return;
    const seg = session.segments[0];
    if (!seg || (seg.tag !== "pinyin" && seg.tag !== "shuangpin")) return;
    if (seg.auxFilter && seg.auxFilter.length > 0) {
      // Aux filter still represents valid phonetic syllables in mainInput
    }
    const isShuangpin = seg.tag === "shuangpin";
    const expanded = expandInputBySchema(session.rawInput, session.schemaId);
    const curSyls =
      seg.syllables && seg.syllables.length > 0 ? seg.syllables : expanded.syllables;

    const targetWord =
      session.partialPrefixText && session.partialSyllables.length > 0
        ? session.partialPrefixText + commitText
        : commitText;
    const targetSyls =
      session.partialPrefixText && session.partialSyllables.length > 0
        ? [...session.partialSyllables, ...curSyls]
        : curSyls;

    if (targetSyls.length === 0) return;
    const allCompleteValid = targetSyls.every(
      (s) =>
        VALID_SYLLABLES.has(s) &&
        !(isShuangpin && s.length === 1 && s !== "a" && s !== "e" && s !== "o")
    );
    if (!allCompleteValid) return;
    if (Array.from(targetWord).length !== targetSyls.length) return;

    const cleanKey = targetSyls.join("").toLowerCase();
    this.userDict.recordCommit(targetSyls, cleanKey, targetWord);
  }

  private segmentInput(session: Session): Segment[] {
    for (const seg of this.pluginHost.getSegmentors()) {
      try {
        const res = seg.segment(session.rawInput, session);
        if (res && res.length > 0) return res;
      } catch (err) {
        console.error(`[Pipeline] Segmentor ${seg.name} error:`, err);
      }
    }

    const raw = session.rawInput;
    if (raw.startsWith("=")) {
      return [
        {
          tag: "command",
          raw,
          expandedPinyin: "",
          displayPreedit: raw,
          commandName: "calc",
          commandArgs: raw.slice(1).trim(),
        },
      ];
    }

    if (raw.startsWith("/")) {
      const withoutSlash = raw.slice(1);
      const spIdx = withoutSlash.indexOf(" ");
      const cmdName = (spIdx === -1 ? withoutSlash : withoutSlash.slice(0, spIdx)).toLowerCase();
      const cmdArgs = spIdx === -1 ? "" : withoutSlash.slice(spIdx + 1);
      return [
        {
          tag: "command",
          raw,
          expandedPinyin: "",
          displayPreedit: raw,
          commandName: cmdName,
          commandArgs: cmdArgs,
        },
      ];
    }

    const schema = getSchema(session.schemaId);
    const expanded = expandInputBySchema(raw, session.schemaId);
    const spans =
      (
        expanded as ExpandedInput & {
          spans?: Array<{ syllable: string; rawStart: number; rawEnd: number }>;
        }
      ).spans ?? computeFallbackSpans(raw, schema.type, expanded.syllables);

    return [
      {
        tag: schema.type === "shuangpin" ? "shuangpin" : "pinyin",
        raw,
        expandedPinyin: expanded.expandedPinyin,
        displayPreedit: expanded.displayPreedit || raw,
        inlinePreedit: expanded.inlinePreedit || raw,
        syllables: expanded.syllables,
        spans,
        auxFilter: expanded.auxFilter,
      },
    ];
  }

  private candidateMatchesAux(word: string, aux: string, schemaId: string): boolean {
    if (!aux) return true;
    const getCodes = this.lexicon.getCharAuxCodes?.bind(this.lexicon);
    if (!getCodes) return false;

    const chars = Array.from(word);
    if (chars.length === 0) return false;
    if (chars.length === 1) {
      return getCodes(chars[0], schemaId).some((code) => code.startsWith(aux));
    }

    const codesPerPos = chars.map((ch) => getCodes(ch, schemaId));
    if (aux.length >= 2) {
      let ptr = 0;
      for (let p = 0; p < chars.length && ptr < aux.length; p++) {
        if (codesPerPos[p].some((code) => code.startsWith(aux[ptr]))) {
          ptr++;
        }
      }
      if (ptr === aux.length) return true;
    }

    return codesPerPos.some((codes) => codes.some((code) => code.startsWith(aux)));
  }

  private deduplicateAndRank(
    candidates: RichCandidate[],
    ctx: TranslationContext
  ): RichCandidate[] {
    const seg = ctx.segments[0];
    const isPhonetic = Boolean(seg && (seg.tag === "pinyin" || seg.tag === "shuangpin"));
    const pyKey = isPhonetic
      ? seg!.expandedPinyin.replace(/'/g, "").toLowerCase()
      : "";
    const totalSyls = seg?.syllables?.length ?? 0;
    const aux = seg?.auxFilter?.trim().toLowerCase() ?? "";

    const byKey = new Map<string, RichCandidate>();
    const demotedFallback: RichCandidate[] = [];

    for (const c of candidates) {
      const isUserDictSource =
        c.source === "user_dict" || c.source === "user_dict_prefix";

      if (aux.length > 0 && isUserDictSource) {
        if (totalSyls === 1 && Array.from(c.text).length !== 1) {
          continue;
        }
        if (!this.candidateMatchesAux(c.text, aux, ctx.schemaId)) {
          demotedFallback.push({ ...c, score: Math.min(c.score, 25) });
          continue;
        }
      }

      // Grid tiles (stickers/images) each have distinct visual IDs
      const dedupKey = c.rich?.placement === "grid-tile" ? `grid:${c.id}` : `txt:${c.text}`;
      let freqBoost = 0;
      const isFullSpan = !c.consumedSyllables || c.consumedSyllables >= totalSyls;
      if (
        pyKey &&
        !isUserDictSource &&
        isFullSpan &&
        (!aux || this.candidateMatchesAux(c.text, aux, ctx.schemaId))
      ) {
        const userFreq = this.userDict.getWordFreq(pyKey, c.text);
        if (userFreq > 0) {
          freqBoost = 18 + Math.min(36, Math.max(0, (userFreq - 1) * 6));
        }
      }

      const adjustedScore = c.score + freqBoost;
      const prev = byKey.get(dedupKey);
      if (!prev) {
        byKey.set(dedupKey, {
          ...c,
          score: adjustedScore,
          source: freqBoost > 0 ? "user_dict" : c.source,
        });
      } else {
        const primary = adjustedScore > prev.score ? c : prev;
        const secondary = adjustedScore > prev.score ? prev : c;
        let mergedSource = primary.source;
        if (
          freqBoost > 0 ||
          primary.source === "user_dict" ||
          secondary.source === "user_dict"
        ) {
          mergedSource = "user_dict";
        } else if (
          primary.source === "lexicon_acg" ||
          secondary.source === "lexicon_acg"
        ) {
          mergedSource = "lexicon_acg";
        }
        const primaryConsumed = isPhonetic
          ? (primary.consumedSyllables ?? (totalSyls > 0 ? totalSyls : undefined))
          : (primary.consumedSyllables ?? secondary.consumedSyllables);
        byKey.set(dedupKey, {
          ...primary,
          score: Math.max(adjustedScore, prev.score),
          source: mergedSource,
          comment: primary.comment || secondary.comment,
          badges: undefined,
          consumedSyllables: primaryConsumed,
          rich: primary.rich ?? secondary.rich,
          action: primary.action ?? secondary.action,
        });
      }
    }

    if (byKey.size === 0 && demotedFallback.length > 0) {
      for (const fb of demotedFallback) {
        byKey.set(`txt:${fb.text}`, fb);
      }
    }

    const ranked = Array.from(byKey.values()).sort((a, b) => b.score - a.score);
    if (isPhonetic) {
      for (const item of ranked) {
        if (item.rich || item.source === "raw_fallback") continue;
        const charCount = Array.from(item.text).length;
        if (charCount >= 2) {
          item.comment = "";
        } else if (charCount === 1 && !item.comment) {
          const hint = this.lexicon.getPrimaryAuxHint?.(item.text, ctx.schemaId);
          if (hint) {
            item.comment = hint;
          }
        }
      }
    }

    return ranked;
  }

  private commandPaletteFallback(seg: Segment): RichCandidate[] {
    if (seg.tag !== "command" || !seg.raw.startsWith("/")) return [];
    if (seg.raw.includes(" ")) return [];
    const prefix = seg.raw.toLowerCase();
    const matches = BUILTIN_COMMAND_PALETTE.filter((item) => item.cmd.startsWith(prefix));
    return matches.map((m, idx) => ({
      id: `cmd_palette_${m.cmd}`,
      text: m.replace,
      displayText: m.title,
      comment: m.desc,
      score: 40 - idx,
      source: "command_palette",
      action:
        m.replace.endsWith(" ") || m.replace !== m.cmd
          ? { type: "replace_input", newInput: m.replace }
          : { type: "replace_input", newInput: m.cmd },
    }));
  }

  private applySessionLayoutAndAux(
    session: Session,
    ctx: TranslationContext,
    candidates: RichCandidate[],
    isAsyncDone: boolean,
    aiMs?: number
  ): void {
    const seg = ctx.segments[0];
    const schema = getSchema(session.schemaId);
    const hasGridTiles = candidates.some((c) => c.rich?.placement === "grid-tile");

    session.layout = hasGridTiles ? "grid" : "horizontal";
    session.pageSize = hasGridTiles ? 8 : 6;
    session.page = 0;
    session.cursorInPage = 0;
    session.allCandidates = candidates;
    session.widgets = this.pluginHost.collectWidgets(ctx, candidates);
    session.phase = isAsyncDone ? "async_done" : "sync";
    session.latencyMs = aiMs;
    session.preedit = seg?.inlinePreedit || seg?.displayPreedit || session.rawInput;

    if (seg?.tag === "command") {
      const cmdLabel = seg.commandName ? `/${seg.commandName}` : "命令模式";
      session.auxUp = `${session.rawInput} [${cmdLabel}]`;
    } else {
      const expandedFlat = seg?.expandedPinyin.replace(/'/g, "") || session.rawInput;
      const head = schema.type === "shuangpin" ? `${session.rawInput} → ${expandedFlat}` : expandedFlat;
      if (isAsyncDone && aiMs !== undefined) {
        session.auxUp = `${head} [${schema.shortName}·AI·${aiMs}ms]`;
      } else {
        session.auxUp = `${head} [${schema.shortName}]`;
      }
    }
    session.clampCursor();
  }

  private runPipelineForSession(session: Session): void {
    // Cancel any in-flight Phase 1 request for this IC immediately
    session.cancelAsync();
    session.composeGen += 1;
    const abortController = new AbortController();
    session.abortController = abortController;
    const capturedGen = session.composeGen;
    const capturedRaw = session.rawInput;

    const segments = this.segmentInput(session);
    session.segments = segments;

    const ctx: TranslationContext = {
      ic: session.ic,
      program: session.program,
      surroundingCtx: session.effectiveContext(),
      rawInput: session.rawInput,
      segments,
      schemaId: session.schemaId,
      typoTolerant: session.typoTolerant,
      signal: abortController.signal,
    };

    // ===================== PHASE 0: SYNC (< 2ms) =====================
    const phase0Raw: RichCandidate[] = [];
    const seg0 = segments[0];
    if (seg0?.tag === "pinyin" || seg0?.tag === "shuangpin") {
      phase0Raw.push(...this.userDict.translate(ctx));
      phase0Raw.push(...this.lexicon.translate(ctx));
    }
    phase0Raw.push(...this.pluginHost.runSyncTranslators(ctx));

    if (seg0?.tag === "command" && phase0Raw.length === 0) {
      phase0Raw.push(...this.commandPaletteFallback(seg0));
    } else if (seg0?.tag === "command" && seg0.raw === "/") {
      phase0Raw.push(...this.commandPaletteFallback(seg0));
    }

    // Fallback raw candidate so user never sees a blank compose bar
    if (phase0Raw.length === 0 && session.rawInput.length > 0) {
      phase0Raw.push({
        id: `raw_${session.rawInput}`,
        text: session.rawInput,
        comment: "",
        score: 1,
        source: "raw_fallback",
      });
    }

    const dedupedSync = this.deduplicateAndRank(phase0Raw, ctx);
    const filteredSync = this.pluginHost.runSyncFilters(dedupedSync, ctx);
    this.applySessionLayoutAndAux(session, ctx, filteredSync, false, undefined);

    // ===================== PHASE 1: ASYNC STREAM =====================
    void this.runPhase1Async(session, ctx, phase0Raw, capturedGen, capturedRaw);
  }

  private async runPhase1Async(
    session: Session,
    ctx: TranslationContext,
    phase0Base: RichCandidate[],
    capturedGen: number,
    capturedRaw: string
  ): Promise<void> {
    const seg0 = ctx.segments[0];
    const needQwen = seg0?.tag === "pinyin" || seg0?.tag === "shuangpin";
    const hasAsyncPlugins =
      this.pluginHost.getAsyncTranslators().length > 0 ||
      this.pluginHost.getFilters().length > 0;

    if (!needQwen && !hasAsyncPlugins) {
      return;
    }

    const [qwenCands, asyncPluginCands, anchor] = await Promise.all([
      needQwen ? this.qwenDaemon.translate(ctx) : Promise.resolve([] as RichCandidate[]),
      this.pluginHost.runAsyncTranslators(ctx),
      this.hyprland.resolveAsync(session.lastCursor),
    ]);

    if (
      ctx.signal.aborted ||
      session.composeGen !== capturedGen ||
      session.rawInput !== capturedRaw
    ) {
      return;
    }

    // Combine Phase 0 + Phase 1 (dropping raw_fallback if real async candidates arrived)
    const combinedBase =
      qwenCands.length > 0 || asyncPluginCands.length > 0
        ? [...phase0Base.filter((c) => c.source !== "raw_fallback"), ...qwenCands, ...asyncPluginCands]
        : [...phase0Base];

    const deduped = this.deduplicateAndRank(combinedBase, ctx);
    const filtered = await this.pluginHost.runAllFiltersAsync(deduped, ctx);

    if (
      ctx.signal.aborted ||
      session.composeGen !== capturedGen ||
      session.rawInput !== capturedRaw
    ) {
      return;
    }

    const qwenLatencyMs = needQwen ? this.qwenDaemon.getLatencyForContext(ctx) : undefined;

    // Preserve user's page/cursor if they haven't moved, else clamp
    const prevPage = session.page;
    const prevCursor = session.cursorInPage;
    this.applySessionLayoutAndAux(
      session,
      ctx,
      filtered,
      true,
      qwenLatencyMs
    );
    session.page = prevPage;
    session.cursorInPage = prevCursor;
    session.clampCursor();

    const renderState = session.toRenderState(anchor);
    const stateUpdate = this.buildStateUpdate(session);
    this.onRenderBroadcast?.(renderState);
    this.onAsyncStateUpdate?.(stateUpdate, renderState);
  }
}
