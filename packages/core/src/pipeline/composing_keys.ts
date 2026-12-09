import { shouldConsumeSemicolonAsShuangpin } from "../schemas";
import type { Session } from "../session";
import type { UserDictTranslator } from "../translators/user_dict";
import {
  commitRawSessionInput,
  deleteHighlightedUserWordFromDict,
  type KeyReplyPayload,
} from "./commit_and_context";
import {
  deletePreviousSyllable,
  extractCtrlLetter,
  isDeleteKey,
  isDownKey,
  isHomeOrEndKey,
  isLeftKey,
  isPageDownKey,
  isPageUpKey,
  isRightKey,
  isShiftTabKey,
  isTabKey,
  isUpKey,
  MOD_ALT,
  MOD_CTRL,
  MOD_SHIFT,
  MOD_SUPER,
  popLastCodePoint,
  SYM_BACKSPACE,
  SYM_ESCAPE,
  SYM_KP_ENTER,
  SYM_KP_SPACE,
  SYM_RETURN,
  SYM_SPACE,
} from "./key_utils";

export interface ComposingKeyOps {
  asyncRowAbove: (session: Session) => boolean;
  userDict: UserDictTranslator;
  runPipeline: (session: Session) => void;
  broadcastRender: (session: Session) => void;
  executeCandidateSelectionSync: (session: Session, globalIndex: number) => string;
  executeAsyncSelection: (session: Session, index: number) => string;
  commitEntireCompositionSync: (session: Session) => string;
  buildKeyReply: (session: Session, handled: boolean, commit?: string) => KeyReplyPayload;
}

export function tryHandleComposingChordKey(
  session: Session,
  sym: number,
  key: string,
  bareKey: string,
  states: number,
  ops: ComposingKeyOps
): KeyReplyPayload | null {
  if (session.englishMode || session.rawInput.length === 0) {
    return null;
  }

  const pureCtrl =
    (states & MOD_CTRL) !== 0 && (states & (MOD_ALT | MOD_SUPER)) === 0;
  const shiftDelete =
    (states & MOD_SHIFT) !== 0 &&
    (states & (MOD_CTRL | MOD_ALT | MOD_SUPER)) === 0 &&
    isDeleteKey(sym, key);

  if (shiftDelete) {
    if (session.asyncCursor >= 0) return ops.buildKeyReply(session, true);
    deleteHighlightedUserWordFromDict(session, ops.userDict);
    ops.runPipeline(session);
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true);
  }

  if (!pureCtrl) {
    return null;
  }

  const ctrlCh = extractCtrlLetter(sym, key);
  const inCmd = session.rawInput.startsWith("/") || session.rawInput.startsWith("=");

  if (sym === SYM_BACKSPACE || bareKey === "BackSpace" || ctrlCh === "w") {
    session.rawInput = deletePreviousSyllable(session.rawInput, session.schemaId);
    if (session.rawInput.length === 0) {
      session.clearCompose();
    } else {
      ops.runPipeline(session);
    }
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true);
  }

  if (ctrlCh === "u" || ctrlCh === "g") {
    session.clearCompose();
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true);
  }

  if (ctrlCh === "h") {
    session.rawInput = popLastCodePoint(session.rawInput);
    if (session.rawInput.length === 0) {
      session.clearCompose();
    } else {
      ops.runPipeline(session);
    }
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true);
  }

  if (ctrlCh === "m") {
    const commit = inCmd
      ? ops.executeCandidateSelectionSync(session, session.globalCursor)
      : commitRawSessionInput(session);
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true, commit);
  }

  if (ctrlCh === "n" || ctrlCh === "j") {
    session.moveCursor(1);
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true);
  }

  if (ctrlCh === "p") {
    session.moveCursor(-1);
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true);
  }

  if (ctrlCh === "k") {
    if (session.asyncCursor >= 0) return ops.buildKeyReply(session, true);
    deleteHighlightedUserWordFromDict(session, ops.userDict);
    ops.runPipeline(session);
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true);
  }

  return null;
}

export function tryHandleAsyncRowKey(
  session: Session,
  sym: number,
  key: string,
  bareKey: string,
  ch: string | null,
  states: number,
  ops: ComposingKeyOps
): KeyReplyPayload | null {
  const { asyncCursor: cursor, asyncCandidates: { length: count } } = session;
  if (count === 0) return null;
  const above = ops.asyncRowAbove(session);
  let commit = "";
  if (session.rawInput.length > 0 && !session.privateMode && (states & MOD_SHIFT) === 0 && isTabKey(sym, key)) {
    session.asyncCursor = cursor < 0 ? 0 : -1;
  } else if ((above ? isUpKey : isDownKey)(sym, key)) {
    if (cursor < 0) session.asyncCursor = 0;
  } else if (cursor >= 0 && (above ? isDownKey : isUpKey)(sym, key)) {
    session.asyncCursor = -1;
  } else if (cursor >= 0 && (isLeftKey(sym, key) || isRightKey(sym, key))) {
    session.asyncCursor = (cursor + (isLeftKey(sym, key) ? count - 1 : 1)) % count;
  } else if (cursor >= 0 && (states & MOD_SHIFT) === 0 &&
    (sym === SYM_SPACE || sym === SYM_KP_SPACE || ch === " " ||
     sym === SYM_RETURN || sym === SYM_KP_ENTER || bareKey === "Return" || bareKey === "KP_Enter")) {
    commit = ops.executeAsyncSelection(session, cursor);
  } else if (cursor >= 0 && ch && /^[1-9]$/.test(ch) && (states & MOD_SHIFT) === 0) {
    if (Number(ch) <= count) commit = ops.executeAsyncSelection(session, Number(ch) - 1);
  } else {
    return null;
  }
  ops.broadcastRender(session);
  return ops.buildKeyReply(session, true, commit);
}

export function tryHandleNormalComposingKey(
  session: Session,
  sym: number,
  key: string,
  bareKey: string,
  states: number,
  ch: string | null,
  ops: ComposingKeyOps
): KeyReplyPayload | null {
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
  const asyncReply = tryHandleAsyncRowKey(session, sym, key, bareKey, ch, states, ops);
  if (asyncReply) return asyncReply;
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
  if (isHomeOrEndKey(sym, key) || isDeleteKey(sym, key)) {
    return ops.buildKeyReply(session, true);
  }
  if (isPageUpKey(sym, key) || (ch === "-" && (states & MOD_SHIFT) === 0)) {
    session.movePage(-1);
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true);
  }
  if (isPageDownKey(sym, key) || (ch === "=" && (states & MOD_SHIFT) === 0)) {
    session.movePage(1);
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true);
  }
  if (sym === SYM_SPACE || sym === SYM_KP_SPACE || ch === " ") {
    // In Chiboard mode, Shift+Space inserts an inline clause/English separator without committing
    if (session.schemaId === "chiboard" && (states & MOD_SHIFT) !== 0) {
      if (!session.rawInput.endsWith(" ")) {
        session.rawInput += " ";
        ops.runPipeline(session);
        ops.broadcastRender(session);
      }
      return ops.buildKeyReply(session, true);
    }
    const commit =
      session.allCandidates.length > 0
        ? ops.executeCandidateSelectionSync(session, session.globalCursor)
        : commitRawSessionInput(session);
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true, commit);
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
      ops.broadcastRender(session);
      return ops.buildKeyReply(session, true, commit);
    }
    // Chiboard mode: Enter commits the converted whole-sentence AI candidate when available!
    if (
      session.schemaId === "chiboard" &&
      session.allCandidates.length > 0 &&
      session.allCandidates[session.globalCursor]?.source === "qwen_daemon"
    ) {
      const commit = ops.executeCandidateSelectionSync(session, session.globalCursor);
      ops.broadcastRender(session);
      return ops.buildKeyReply(session, true, commit);
    }
    const commit = commitRawSessionInput(session);
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true, commit);
  }

  // Chiboard mode: inline digits and sentence punctuation (`, . ? ! ; :`) stay inside the
  // continuous whole-sentence buffer so the LLM converts the entire sentence + smart punctuation!
  if (
    session.schemaId === "chiboard" &&
    ch &&
    (",.?!;:-/".includes(ch) || (ch >= "0" && ch <= "9" && (states & MOD_SHIFT) === 0))
  ) {
    session.rawInput += ch;
    ops.runPipeline(session);
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true);
  }

  // Digits while composing: 1..pageSize selects (or no-ops on short last page);
  // 0 or > pageSize (7,8,9) performs Rime ExpressEditor commit of #1 + digit!
  if (ch && ch >= "0" && ch <= "9" && (states & MOD_SHIFT) === 0) {
    const digit = ch.charCodeAt(0) - 48;
    if (digit >= 1 && digit <= session.pageSize) {
      const idx = digit - 1;
      if (idx < session.pageCandidates.length) {
        const commit = ops.executeCandidateSelectionSync(
          session,
          session.page * session.pageSize + idx
        );
        ops.broadcastRender(session);
        return ops.buildKeyReply(session, true, commit);
      }
      return ops.buildKeyReply(session, true);
    }
    const cloud = session.asyncCursor >= 0 ? ops.executeAsyncSelection(session, session.asyncCursor) : "";
    const prefix = cloud + ops.commitEntireCompositionSync(session);
    const fullCommit = prefix + ch;
    session.appendCommittedContext(ch);
    session.clearCompose();
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true, fullCommit);
  }

  if (ch === "'") {
    if (!session.rawInput.endsWith("'")) {
      session.rawInput += "'";
      ops.runPipeline(session);
      ops.broadcastRender(session);
    }
    return ops.buildKeyReply(session, true);
  }
  if (
    ch === ";" &&
    (states & MOD_SHIFT) === 0 &&
    shouldConsumeSemicolonAsShuangpin(session.rawInput, session.schemaId)
  ) {
    session.rawInput += ";";
    ops.runPipeline(session);
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true);
  }
  if (
    (ch === "[" || ch === "`") &&
    (states & MOD_SHIFT) === 0 &&
    !session.rawInput.includes("[") &&
    !session.rawInput.includes("`")
  ) {
    session.rawInput += ch;
    ops.runPipeline(session);
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true);
  }

  // Uppercase A..Z (or Shift+letter) while composing appends uppercase to rawInput
  if (ch && ((ch >= "A" && ch <= "Z") || (ch >= "a" && ch <= "z" && (states & MOD_SHIFT) !== 0))) {
    session.rawInput += ch.toUpperCase();
    ops.runPipeline(session);
    ops.broadcastRender(session);
    return ops.buildKeyReply(session, true);
  }

  return null;
}
