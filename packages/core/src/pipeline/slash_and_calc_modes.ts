import type { RichCandidate, Segment } from "@nexime/sdk";
import type { PluginHost } from "../plugin_host";
import { expandInputBySchema, getSchema, type ExpandedInput } from "../schemas";
import type { Session } from "../session";
import type { KeyReplyPayload } from "./commit_and_context";
import {
  computeFallbackSpans,
  isDownKey,
  isLeftKey,
  isPageDownKey,
  isPageUpKey,
  isRightKey,
  isShiftTabKey,
  isTabKey,
  isUpKey,
  MOD_SHIFT,
  popLastCodePoint,
  SYM_BACKSPACE,
  SYM_ESCAPE,
  SYM_KP_ENTER,
  SYM_KP_SPACE,
  SYM_RETURN,
  SYM_SPACE,
} from "./key_utils";

export const BUILTIN_COMMAND_PALETTE: Array<{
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
  { cmd: "/schema", replace: "/schema", title: "/schema 切换输入方案", desc: "微软双拼 / 小鹤 / 自然码 / 搜狗 / 墨奇 / 全拼 / 全拼整句(驰笔)" },
  { cmd: "/settings", replace: "/settings", title: "/settings 跨平台设置与插件中心", desc: "打开共享设置窗口管理输入方案与所有跨端插件配置" },
  { cmd: "/ui", replace: "/ui", title: "/ui 界面尺寸调节", desc: "极简迷你 / 紧凑默认 / 舒适偏大" },
  { cmd: "/plugins", replace: "/plugins", title: "/plugins 插件中心与热重载", desc: "查看已启用跨平台插件、打开插件配置与热加载工作台" },
  { cmd: "/wiki", replace: "/wiki 香风智乃", title: "/wiki ACG 百科卡片", desc: "角色设定与萌娘百科富媒体预览卡" },
  { cmd: "/rmb", replace: "/rmb ", title: "/rmb 人民币大写转换", desc: "数字转中文财务大写金额与中文小写数字 (同 R1234.56)" },
  { cmd: "/u", replace: "/u ", title: "/u Unicode 码位查字", desc: "输入十六进制码位输出对应字符 (同 U4e2d → 中)" },
  { cmd: "/html", replace: "/html ", title: "/html 实时 HTML 沙盒", desc: "实时渲染自定义 HTML 富文本组件" },
];

export function isFreeformArgCommand(rawInput: string): boolean {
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

export function commandPaletteFallback(seg: Segment, fromFcitx = false): RichCandidate[] {
  if (seg.tag !== "command" || !seg.raw.startsWith("/")) return [];
  if (seg.raw.includes(" ")) return [];
  const prefix = seg.raw.toLowerCase();
  const matches = BUILTIN_COMMAND_PALETTE.filter((item) =>
    item.cmd.startsWith(prefix) && !(fromFcitx && (item.cmd === "/settings" || item.cmd === "/plugins"))
  );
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

export function segmentSessionInput(session: Session, pluginHost: PluginHost): Segment[] {
  for (const seg of pluginHost.getSegmentors()) {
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
      tag:
        schema.type === "wubi"
          ? "wubi"
          : schema.type === "japanese"
            ? "japanese"
            : schema.type === "chiboard"
              ? "chiboard"
              : schema.type === "shuangpin"
                ? "shuangpin"
                : "pinyin",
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

export interface CommandModeOps {
  runPipeline: (session: Session) => void;
  broadcastRender: (session: Session) => void;
  executeCandidateSelectionSync: (session: Session, globalIndex: number) => string;
  buildKeyReply: (session: Session, handled: boolean, commit?: string) => KeyReplyPayload;
}

export function handleCommandModeKeyEvent(
  session: Session,
  sym: number,
  key: string,
  bareKey: string,
  states: number,
  ch: string | null,
  ops: CommandModeOps
): KeyReplyPayload {
  if (sym === SYM_ESCAPE || bareKey === "Escape") {
    session.clearCompose();
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true);
  }
  if (sym === SYM_BACKSPACE || bareKey === "BackSpace") {
    session.rawInput = popLastCodePoint(session.rawInput);
    if (session.rawInput.length === 0) {
      session.clearCompose();
    } else {
      ops.runPipeline(session);
    }
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true);
  }
  if (isShiftTabKey(sym, key, states) || isUpKey(sym, key) || isLeftKey(sym, key)) {
    session.moveCursor(-1);
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true);
  }
  if (isTabKey(sym, key) || isDownKey(sym, key) || isRightKey(sym, key)) {
    session.moveCursor(1);
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true);
  }
  if (isPageUpKey(sym, key)) {
    session.movePage(-1);
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true);
  }
  if (isPageDownKey(sym, key)) {
    session.movePage(1);
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true);
  }
  if (
    sym === SYM_RETURN ||
    sym === SYM_KP_ENTER ||
    bareKey === "Return" ||
    bareKey === "KP_Enter"
  ) {
    const primary = session.allCandidates[session.globalCursor];
    const useAsync = session.asyncCandidates.length > 0 &&
      (session.asyncCursor >= 0 || !primary || primary.source === "command_palette" || primary.source === "raw_fallback");
    const commit = useAsync
      ? ops.executeAsyncSelection(session, Math.max(0, session.asyncCursor))
      : ops.executeCandidateSelectionSync(session, session.globalCursor);
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true, commit);
  }

  const freeform = isFreeformArgCommand(session.rawInput);
  if (!freeform && (states & MOD_SHIFT) === 0) {
    if (ch === "-") {
      session.movePage(-1);
      ops.broadcastRender(session);
      return ops.buildKeyReply(session, true);
    }
    if (ch === "=") {
      session.movePage(1);
      ops.broadcastRender(session);
      return ops.buildKeyReply(session, true);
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
      const commit = ops.executeCandidateSelectionSync(
        session,
        session.page * session.pageSize + idx
      );
      ops.broadcastRender(session);
      return ops.buildKeyReply(session, true, commit);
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
      lower === "/settings" ||
      lower === "/ui" ||
      lower === "/plugins" ||
      lower === "/hello";
    if (isZeroArgSelect && session.allCandidates.length > 0) {
      const commit = ops.executeCandidateSelectionSync(session, session.globalCursor);
      ops.broadcastRender(session);
      return ops.buildKeyReply(session, true, commit);
    }
    session.rawInput += " ";
    ops.runPipeline(session);
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true);
  }

  if (ch && ch.charCodeAt(0) >= 32 && ch.charCodeAt(0) <= 126) {
    session.rawInput += ch;
    ops.runPipeline(session);
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true);
  }

  return ops.buildKeyReply(session, true);
}
