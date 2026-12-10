import type { RenderState, RichCandidate } from "@nexime/sdk";
import { copyImageToWaylandClipboard, type PluginHost } from "../plugin_host";
import { expandInputBySchema, VALID_SYLLABLES } from "../schemas";
import type { Session } from "../session";
import type { UserDictTranslator } from "../translators/user_dict";
import { SYM_BACKSPACE, SYM_KP_SPACE, SYM_SPACE } from "./key_utils";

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
  asyncCandidates: KeyReplyPayload["candidates"];
  asyncCursor: number;
  reserveAsyncRow: boolean;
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
  asyncCandidates: KeyReplyPayload["candidates"];
  asyncCursor: number;
  reserveAsyncRow: boolean;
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

export function summarizeForBridge(session: Session): Array<{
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

function summarizeAsync(session: Session, visible: boolean) {
  return {
    asyncCursor: visible ? session.asyncCursor : -1,
    reserveAsyncRow: session.shouldReserveAsyncRow(),
    asyncCandidates: visible ? session.asyncCandidates.map((candidate, index) => ({
      id: candidate.id, text: candidate.text, comment: candidate.comment ?? "", globalIndex: index,
    })) : [],
  };
}

export function buildKeyReplyPayload(
  session: Session,
  useOverlay: boolean,
  handled: boolean,
  commit = ""
): KeyReplyPayload {
  const visible =
    !session.englishMode && (session.rawInput.length > 0 || session.isShowingPostCommit());
  return {
    type: "key_reply",
    ic: session.ic,
    seq: session.seq,
    handled,
    commit,
    preedit: visible ? session.preedit : "",
    auxUp: visible ? session.auxUp : "",
    subMode: session.englishMode ? "En" : "中",
    useOverlay,
    pageSize: session.pageSize,
    page: visible ? session.page : 0,
    cursorInPage: visible ? session.cursorInPage : 0,
    candidates: visible ? summarizeForBridge(session) : [],
    ...summarizeAsync(session, visible),
  };
}

export function buildStateUpdatePayload(
  session: Session,
  useOverlay: boolean
): StateUpdatePayload {
  const visible =
    !session.englishMode && (session.rawInput.length > 0 || session.isShowingPostCommit());
  return {
    type: "state_update",
    ic: session.ic,
    seq: session.seq,
    preedit: visible ? session.preedit : "",
    auxUp: visible ? session.auxUp : "",
    subMode: session.englishMode ? "En" : "中",
    useOverlay,
    pageSize: session.pageSize,
    page: visible ? session.page : 0,
    cursorInPage: visible ? session.cursorInPage : 0,
    candidates: visible ? summarizeForBridge(session) : [],
    ...summarizeAsync(session, visible),
  };
}

export function trackIdlePassthroughContext(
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

export function deleteHighlightedUserWordFromDict(
  session: Session,
  userDict: UserDictTranslator
): void {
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
    userDict.deleteWord?.(candPyKey, cand.text);
  }
}

export function commitRawSessionInput(session: Session): string {
  const raw = session.rawInput;
  session.appendCommittedContext(raw);
  session.clearCompose();
  return raw;
}

export function tryApplyProgressivePartialCommit(
  session: Session,
  cand: RichCandidate,
  commitText: string,
  runPipeline: (session: Session) => void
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
  runPipeline(session);
  return true;
}

export function learnIfPhoneticCommit(
  session: Session,
  cand: RichCandidate,
  commitText: string,
  userDict: UserDictTranslator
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
  userDict.recordCommit(targetSyls, cleanKey, targetWord);
}

export interface SelectionEnv {
  pluginHost: PluginHost;
  userDict: UserDictTranslator;
  runPipeline: (session: Session) => void;
  broadcastRender: (session: Session) => RenderState;
  buildStateUpdate: (session: Session) => StateUpdatePayload;
  schedulePostCommit: (session: Session) => void;
  onExternalCommit?: (ic: string, text: string) => void;
  onAsyncStateUpdate?: (stateUpdate: StateUpdatePayload, renderState: RenderState) => void;
}

export function executeCandidateSelectionSyncHelper(
  session: Session,
  globalIndex: number,
  env: SelectionEnv
): string {
  const cand = session.allCandidates[globalIndex] ?? session.allCandidates[0];
  return executeCandidateSync(session, cand, env);
}

export function executeCandidateSync(session: Session, cand: RichCandidate | undefined, env: SelectionEnv): string {
  if (!cand) {
    return commitRawSessionInput(session);
  }

  const action = cand.action;
  if (action?.type === "replace_input") {
    session.rawInput = action.newInput ?? "";
    if (session.rawInput.length === 0) {
      session.clearCompose();
    } else {
      env.runPipeline(session);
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
    void env.pluginHost.executeAction(action.pluginId, {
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
            env.onExternalCommit?.(session.ic, text);
          }
          const rs = env.broadcastRender(session);
          env.onAsyncStateUpdate?.(env.buildStateUpdate(session), rs);
        }
      },
      replaceInput: (newInput: string) => {
        syncReplaced = true;
        session.rawInput = newInput;
        if (newInput.length > 0) {
          env.runPipeline(session);
        } else {
          session.clearCompose();
        }
        if (returnedSync) {
          session.seq += 1;
          const rs = env.broadcastRender(session);
          env.onAsyncStateUpdate?.(env.buildStateUpdate(session), rs);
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
  if (tryApplyProgressivePartialCommit(session, cand, commitText, env.runPipeline)) {
    return commitText;
  }

  learnIfPhoneticCommit(session, cand, commitText, env.userDict);
  session.appendCommittedContext(commitText);
  session.clearCompose();
  if (commitText.length > 0 && session.rawInput.length === 0) {
    env.schedulePostCommit(session);
  }
  return commitText;
}

export async function executeCandidateSelectionAsyncHelper(
  session: Session,
  globalIndex: number,
  env: SelectionEnv
): Promise<string> {
  const cand = session.allCandidates[globalIndex] ?? session.allCandidates[0];
  if (!cand) return "";

  const action = cand.action;
  if (action?.type === "replace_input") {
    session.rawInput = action.newInput ?? "";
    if (session.rawInput.length === 0) {
      session.clearCompose();
    } else {
      env.runPipeline(session);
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
    await env.pluginHost.executeAction(action.pluginId, {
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
          env.runPipeline(session);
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
  if (tryApplyProgressivePartialCommit(session, cand, commitText, env.runPipeline)) {
    return commitText;
  }

  learnIfPhoneticCommit(session, cand, commitText, env.userDict);
  session.appendCommittedContext(commitText);
  session.clearCompose();
  if (commitText.length > 0 && session.rawInput.length === 0) {
    env.schedulePostCommit(session);
  }
  return commitText;
}
