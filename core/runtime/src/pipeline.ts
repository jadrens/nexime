import type {
  KeyInputEvent,
  RenderState,
  RichCandidate,
  TranslationContext,
} from "@nexime/sdk";
import { convertChineseScript } from "./chinese_script";
import { CloudPinyin, normalizeCloudPinyin, type CloudPinyinConfig } from "./cloud_pinyin";
import { parseFcitxSettings } from "./fcitx_settings";
import { HyprlandCursorResolver } from "./hyprland";
import { LlmNextWordSuggester, type LlmSuggestConfig } from "./llm_next_suggest";
import {
  collectDaemonHintCandidates,
  deduplicateAndRankCandidates,
  mergeBadges,
} from "./pipeline/candidate_ranking";
import {
  buildKeyReplyPayload,
  buildStateUpdatePayload,
  commitRawSessionInput,
  executeCandidateSync,
  executeCandidateSelectionAsyncHelper,
  executeCandidateSelectionSyncHelper,
  trackIdlePassthroughContext,
  type KeyReplyPayload,
  type SelectionEnv,
  type StateUpdatePayload,
} from "./pipeline/commit_and_context";
import {
  tryHandleComposingChordKey,
  tryHandleAsyncRowKey,
  tryHandleNormalComposingKey,
  type ComposingKeyOps,
} from "./pipeline/composing_keys";
import {
  extractPrintableChar,
  isShiftSym,
  mapChinesePunct,
  MOD_ALT,
  MOD_CTRL,
  MOD_SHIFT,
  MOD_SUPER,
  resolveSimulatedKeySym,
  SHIFT_TAP_TIMEOUT_MS,
  stripKeyModifiers,
  SYM_SHIFT_L,
  SYM_SHIFT_R,
  SYM_ESCAPE,
  SYM_F4,
  SYM_GRAVE,
} from "./pipeline/key_utils";
import {
  commandPaletteFallback,
  handleCommandModeKeyEvent,
  segmentSessionInput,
} from "./pipeline/slash_and_calc_modes";
import { copyImageToWaylandClipboard, PluginHost } from "./plugin_host";
import { getSchema, hasSchema } from "./schemas";
import { Session, SessionManager } from "./session";
import { QwenDaemonTranslator } from "./translators/qwen_daemon";
import { SqliteLexiconTranslator } from "./translators/sqlite_lexicon";
import { UserDictTranslator } from "./translators/user_dict";

export { mergeBadges, type KeyReplyPayload, type StateUpdatePayload };

export class NeximePipeline {
  readonly sessions: SessionManager;
  readonly pluginHost: PluginHost;
  readonly userDict: UserDictTranslator;
  readonly lexicon: SqliteLexiconTranslator;
  readonly qwenDaemon: QwenDaemonTranslator;
  readonly hyprland: HyprlandCursorResolver;
  readonly llmNextSuggester: LlmNextWordSuggester;
  private readonly cloudPinyin: CloudPinyin;
  private fcitxSettings?: ReturnType<typeof parseFcitxSettings>;
  private postCommitDebounceMs: number;

  public getOverlayCount: () => number = () => 0;
  public isOverlayAbove: (ic: string) => boolean = () => false;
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
    llmNextSuggester?: LlmNextWordSuggester;
    llmSuggest?: Partial<LlmSuggestConfig>;
    cloudPinyin?: Partial<CloudPinyinConfig>;
    cloudPinyinClient?: CloudPinyin;
    postCommitDebounceMs?: number;
    defaultSchemaId?: string;
    persistConfig?: boolean;
  }) {
    this.sessions = new SessionManager({
      defaultSchemaId: options?.defaultSchemaId,
      llmSuggest: options?.llmSuggest,
      cloudPinyin: options?.cloudPinyin,
      persistConfig: options?.persistConfig,
    });
    this.pluginHost =
      options?.pluginHost ?? new PluginHost({ persistConfig: options?.persistConfig });
    if (options?.persistConfig === false && !this.pluginHost.hasExplicitPersistOption) {
      this.pluginHost.setPersistConfig(false);
    }
    this.userDict = options?.userDict ?? new UserDictTranslator();
    this.lexicon = options?.lexicon ?? new SqliteLexiconTranslator();
    this.qwenDaemon = options?.qwenDaemon ?? new QwenDaemonTranslator();
    this.hyprland = options?.hyprland ?? new HyprlandCursorResolver();
    this.cloudPinyin = options?.cloudPinyinClient ?? new CloudPinyin();
    this.llmNextSuggester =
      options?.llmNextSuggester ??
      new LlmNextWordSuggester({
        config: this.sessions.llmSuggest,
      });
    this.postCommitDebounceMs =
      typeof options?.postCommitDebounceMs === "number" &&
      Number.isFinite(options.postCommitDebounceMs) &&
      options.postCommitDebounceMs >= 0
        ? Math.trunc(options.postCommitDebounceMs)
        : 220;

    const prevOnCacheRefreshed = this.hyprland.onCacheRefreshed;
    this.hyprland.onCacheRefreshed = () => {
      prevOnCacheRefreshed?.();
      const active = this.sessions.getActive();
      if (!active.englishMode && (active.rawInput.length > 0 || active.isShowingPostCommit())) {
        this.broadcastSessionRender(active);
      }
    };
  }

  updateLlmSuggestConfig(cfg: Partial<LlmSuggestConfig>): void {
    this.llmNextSuggester.updateConfig(cfg);
    this.sessions.llmSuggest = this.llmNextSuggester.getConfig();
  }

  getFcitxSettings(): ReturnType<typeof parseFcitxSettings> {
    const s = this.sessions;
    return {
      schemaId: s.defaultSchemaId,
      typoTolerant: s.defaultTypoTolerant,
      outputScript: s.defaultOutputScript,
      layout: s.defaultLayout,
      pageSize: s.defaultPageSize,
      uiScale: s.defaultUiScale,
      cloudPinyin: s.cloudPinyin,
      qwenEnabled: this.fcitxSettings?.qwenEnabled ?? true,
      qwenDevice: s.qwenDevice,
      asyncPlugins: this.fcitxSettings?.asyncPlugins ?? true,
      llmSuggest: s.llmSuggest.enabled,
    };
  }

  applyFcitxSettings(raw: unknown): void {
    const settings = parseFcitxSettings(raw);
    const { cloudPinyin, ...rest } = settings;
    if (this.fcitxSettings) {
      const { cloudPinyin: oldCloud, ...oldRest } = this.fcitxSettings;
      if (JSON.stringify(rest) === JSON.stringify(oldRest)) {
        if (cloudPinyin.enabled !== oldCloud.enabled || cloudPinyin.provider !== oldCloud.provider) {
          this.fcitxSettings = settings;
          this.updateCloudPinyinConfig(cloudPinyin);
          const active = this.sessions.peek(this.sessions.activeIc);
          if (active?.rawInput) this.scheduleCloudPinyin(active, active.composeGen, active.rawInput);
        }
        return;
      }
    }
    this.fcitxSettings = settings;
    this.sessions.fcitxManaged = true;
    this.sessions.applyDefaults(settings);
    this.sessions.cloudPinyin = settings.cloudPinyin;
    this.sessions.qwenDevice = settings.qwenDevice;
    this.updateLlmSuggestConfig({ enabled: settings.llmSuggest });
    for (const session of this.sessions.all()) {
      session.cancelAsync();
      session.clearPostCommitSuggestions();
      if (session.ic !== this.sessions.activeIc) continue;
      this.handleAsyncProcessorTrigger(session.ic);
      if (!session.rawInput) {
        const state = this.broadcastSessionRender(session);
        this.onAsyncStateUpdate?.(this.buildStateUpdate(session), state);
      }
    }
  }

  updateCloudPinyinConfig(cfg: Partial<CloudPinyinConfig>): void {
    this.sessions.cloudPinyin = normalizeCloudPinyin({ ...this.sessions.cloudPinyin, ...cfg });
    this.sessions.savePreferences();
    for (const session of this.sessions.all()) {
      const reserved = session.shouldReserveAsyncRow();
      this.refreshAsyncRowReservation(session);
      const changed = session.clearCloudCandidates();
      if ((changed || reserved !== session.shouldReserveAsyncRow()) && this.sessions.activeIc === session.ic) {
        const state = this.broadcastSessionRender(session);
        this.onAsyncStateUpdate?.(this.buildStateUpdate(session), state);
      }
    }
  }

  private computeUseOverlay(session: Session): boolean {
    return this.getOverlayCount() > 0 && !session.forceClassicUI;
  }

  private buildKeyReply(session: Session, handled: boolean, commit = ""): KeyReplyPayload {
    return buildKeyReplyPayload(session, this.computeUseOverlay(session), handled, commit);
  }

  private buildStateUpdate(session: Session): StateUpdatePayload {
    return buildStateUpdatePayload(session, this.computeUseOverlay(session));
  }

  private selectionEnv(): SelectionEnv {
    return {
      pluginHost: this.pluginHost,
      userDict: this.userDict,
      runPipeline: (s) => this.runPipelineForSession(s),
      broadcastRender: (s) => this.broadcastSessionRender(s),
      buildStateUpdate: (s) => this.buildStateUpdate(s),
      schedulePostCommit: (s) => this.schedulePostCommitSuggestions(s),
      onExternalCommit: this.onExternalCommit,
      onAsyncStateUpdate: this.onAsyncStateUpdate,
    };
  }

  private composingOps(): ComposingKeyOps {
    return {
      asyncRowAbove: (s) => s.ic !== "playground" && this.computeUseOverlay(s) && this.isOverlayAbove(s.ic),
      userDict: this.userDict,
      runPipeline: (s) => this.runPipelineForSession(s),
      broadcastRender: (s) => {
        this.broadcastSessionRender(s);
      },
      executeCandidateSelectionSync: (s, idx) => this.executeCandidateSelectionSync(s, idx),
      executeAsyncSelection: (s, idx) => this.executeAsyncSelection(s, idx),
      commitEntireCompositionSync: (s) => this.commitEntireCompositionSync(s),
      buildKeyReply: (s, handled, commit) => this.buildKeyReply(s, handled, commit),
    };
  }

  broadcastSessionRender(session: Session): RenderState {
    const anchor = this.hyprland.resolveSync(session.lastCursor);
    const rs = session.toRenderState(anchor);
    this.onRenderBroadcast?.(rs);
    return rs;
  }

  handleReset(ic: string, reason?: string, fcitxSeq?: number): { type: "ack"; commit: string } {
    const existing = this.sessions.peek(ic);
    if (typeof fcitxSeq === "number" && Number.isSafeInteger(fcitxSeq) && fcitxSeq >= 0) {
      if (existing && (fcitxSeq <= existing.fcitxResetSeq || fcitxSeq < existing.fcitxKeySeq)) {
        return { type: "ack", commit: "" };
      }
    }
    const session = this.sessions.getOrCreate(ic);
    if (typeof fcitxSeq === "number" && Number.isSafeInteger(fcitxSeq) && fcitxSeq >= 0) {
      session.fcitxResetSeq = fcitxSeq;
      session.seq = Math.max(session.seq, fcitxSeq);
    }
    session.pendingShiftSym = 0;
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

  private commitEntireCompositionSync(session: Session): string {
    let out = "";
    let guard = 0;
    while (session.rawInput.length > 0 && guard++ < 16) {
      out +=
        session.allCandidates.length > 0
          ? this.executeCandidateSelectionSync(session, session.globalCursor)
          : commitRawSessionInput(session);
    }
    return out;
  }

  private executeCandidateSelectionSync(session: Session, globalIndex: number): string {
    return executeCandidateSelectionSyncHelper(session, globalIndex, this.selectionEnv());
  }

  private executeAsyncSelection(session: Session, index: number, candidateId?: string): string {
    const candidate = session.asyncCandidates[index];
    if (!candidate || (candidateId !== undefined && candidate.id !== candidateId)) return "";
    return executeCandidateSync(session, candidate, this.selectionEnv());
  }

  private executeCandidateSelectionAsync(session: Session, globalIndex: number): Promise<string> {
    return executeCandidateSelectionAsyncHelper(session, globalIndex, this.selectionEnv());
  }

  handleKeyEvent(
    event: KeyInputEvent & { forceClassicUI?: boolean; source?: string }
  ): KeyReplyPayload {
    const ic = typeof event.ic === "string" && event.ic ? event.ic : "default";
    const existing = this.sessions.peek(ic);
    if (event.source === "fcitx5" && existing &&
        typeof event.seq === "number" && event.seq <= existing.fcitxResetSeq) {
      return this.buildKeyReply(existing, true);
    }
    const prevActiveIc = this.sessions.activeIc;
    if (prevActiveIc && prevActiveIc !== ic) {
      const prevSession = this.sessions.peek(prevActiveIc);
      if (prevSession) {
        prevSession.pendingShiftSym = 0;
        prevSession.shiftPressAt = 0;
        const hadPostCommit = prevSession.isShowingPostCommit();
        prevSession.clearPostCommitSuggestions();
        if (hadPostCommit) {
          this.broadcastSessionRender(prevSession);
        }
      }
    }
    const session = this.sessions.getOrCreate(ic);
    if (event.source === "fcitx5") session.fromFcitx = true;
    if (typeof event.program === "string" && event.program) {
      session.program = event.program;
    }
    if (typeof event.seq === "number" && Number.isFinite(event.seq) && event.seq >= 0) {
      session.seq = Math.max(session.seq, Math.trunc(event.seq));
      if (event.source === "fcitx5") {
        session.fcitxKeySeq = Math.max(session.fcitxKeySeq, Math.trunc(event.seq));
      }
    }
    if (typeof event.forceClassicUI === "boolean") {
      session.forceClassicUI = event.forceClassicUI;
    }
    if (typeof event.password === "boolean" || typeof event.privateMode === "boolean") {
      session.privateMode = Boolean(event.password || event.privateMode);
      if (session.privateMode) {
        session.clearPostCommitSuggestions();
        session.cancelAsync();
      }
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
      privateMode: session.privateMode,
      ctx: typeof event.ctx === "string" ? event.ctx : "",
      cursor: session.lastCursor,
    };
    const hasCtrlAltSuper = (states & (MOD_CTRL | MOD_ALT | MOD_SUPER)) !== 0;

    // 1. Bare Shift_L / Shift_R tap processor (<= 300ms timeout)
    if (isShiftSym(sym, key)) {
      const shiftSym = sym === SYM_SHIFT_R || bareKey === "Shift_R" ? SYM_SHIFT_R : SYM_SHIFT_L;
      if (!isRelease) {
        if (!hasCtrlAltSuper && (!session.pendingShiftSym || session.pendingShiftSym === shiftSym)) {
          if (!session.pendingShiftSym) {
            session.pendingShiftSym = shiftSym;
            session.shiftPressAt = Date.now();
          }
        } else {
          session.pendingShiftSym = 0;
          session.shiftPressAt = 0;
        }
        return this.buildKeyReply(session, false);
      } else {
        const elapsed =
          session.shiftPressAt > 0 ? Date.now() - session.shiftPressAt : SHIFT_TAP_TIMEOUT_MS + 1;
        const isValidTap =
          session.pendingShiftSym === shiftSym && !hasCtrlAltSuper && elapsed <= SHIFT_TAP_TIMEOUT_MS;
        session.pendingShiftSym = 0;
        session.shiftPressAt = 0;
        if (isValidTap) {
          if (event.source === "fcitx5") return this.buildKeyReply(session, false);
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

    session.pendingShiftSym = 0;
    session.shiftPressAt = 0;

    if (isRelease) {
      return this.buildKeyReply(session, false);
    }

    session.cancelPostCommit();
    let dismissedPostCommit = false;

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
    const chordReply = tryHandleComposingChordKey(
      session,
      sym,
      key,
      bareKey,
      states,
      this.composingOps()
    );
    if (chordReply) {
      return chordReply;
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
      if (session.isShowingPostCommit()) {
        session.clearPostCommitSuggestions();
        this.broadcastSessionRender(session);
      }
      return this.buildKeyReply(session, false);
    }

    const ch = extractPrintableChar(sym, key);

    // 4. English mode passthrough (still tracks rolling context for seamless mode switching)
    if (session.englishMode) {
      if (session.postCommitMode) {
        session.clearPostCommitSuggestions();
      }
      trackIdlePassthroughContext(session, sym, bareKey, ch);
      return this.buildKeyReply(session, false);
    }

    // 4.5. Post-commit next-word LLM suggestions (`rawInput === ""` and postCommitMode active)
    if (session.isShowingPostCommit()) {
      if (sym === SYM_ESCAPE || bareKey === "Escape") {
        session.clearPostCommitSuggestions();
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true);
      }
      const asyncReply = tryHandleAsyncRowKey(session, sym, key, bareKey, ch, states, this.composingOps());
      if (asyncReply) return asyncReply;
      if (ch && ch >= "1" && ch <= "6" && (states & MOD_SHIFT) === 0) {
        const idx = ch.charCodeAt(0) - 49;
        if (idx < session.asyncCandidates.length) {
          const commit = this.executeAsyncSelection(session, idx);
          this.broadcastSessionRender(session);
          return this.buildKeyReply(session, true, commit);
        }
      }
      session.clearPostCommitSuggestions();
      dismissedPostCommit = true;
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
      const asyncReply = tryHandleAsyncRowKey(session, sym, key, bareKey, ch, states, this.composingOps());
      if (asyncReply) return asyncReply;
      return handleCommandModeKeyEvent(session, sym, key, bareKey, states, ch, this.composingOps());
    }

    // 6. Normal Pinyin / Shuangpin / Chiboard composing navigation & selection
    if (composing) {
      const compReply = tryHandleNormalComposingKey(
        session,
        sym,
        key,
        bareKey,
        states,
        ch,
        this.composingOps()
      );
      if (compReply) {
        return compReply;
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
        if (dismissedPostCommit) {
          this.broadcastSessionRender(session);
        }
        return this.buildKeyReply(session, false);
      }
    }

    // 8. Chinese punctuation (when composing: commit highlighted candidate + punct!)
    if (ch) {
      const punct = mapChinesePunct(ch, session, composing);
      if (punct) {
        const cloud = composing && session.asyncCursor >= 0
          ? this.executeAsyncSelection(session, session.asyncCursor)
          : "";
        const prefix = cloud + (composing ? this.commitEntireCompositionSync(session) : "");
        const fullCommit = prefix + punct;
        session.appendCommittedContext(punct);
        session.clearCompose();
        this.broadcastSessionRender(session);
        return this.buildKeyReply(session, true, fullCommit);
      }
    }

    // 9. Idle passthrough tracking (BackSpace, Space, printable ASCII 33..126)
    trackIdlePassthroughContext(session, sym, bareKey, ch);
    if (dismissedPostCommit) {
      this.broadcastSessionRender(session);
    }
    return this.buildKeyReply(session, false);
  }

  handleSelectCandidateClassic(ic: string, globalIndex: number, asyncId?: string): KeyReplyPayload {
    if (asyncId !== undefined && this.sessions.activeIc !== ic) {
      return this.buildKeyReply(this.sessions.peek(ic) ?? this.sessions.getActive(), false);
    }
    const session = this.sessions.getOrCreate(ic);
    if (asyncId !== undefined) {
      if (session.asyncCandidates[globalIndex]?.id !== asyncId) return this.buildKeyReply(session, false);
      session.seq += 1;
      const commit = this.executeAsyncSelection(session, globalIndex, asyncId);
      this.broadcastSessionRender(session);
      return this.buildKeyReply(session, true, commit);
    }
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

  async handleWebSelectOnPage(ic: string, indexOnPage: number, asyncId?: string): Promise<void> {
    if (asyncId !== undefined) {
      if (this.sessions.activeIc !== ic) return;
      const session = this.sessions.getActive();
      if (session.asyncCandidates[indexOnPage]?.id !== asyncId) return;
      const reply = this.handleSelectCandidateClassic(ic, indexOnPage, asyncId);
      if (reply.commit) this.onExternalCommit?.(ic, reply.commit);
      this.onAsyncStateUpdate?.(this.buildStateUpdate(session), session.toRenderState(this.hyprland.resolveSync(session.lastCursor)));
      return;
    }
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
    const sym = resolveSimulatedKeySym(bare, params.sym);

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

  private applySessionLayoutAndAux(
    session: Session,
    ctx: TranslationContext,
    candidates: RichCandidate[],
  ): void {
    const seg = ctx.segments[0];
    const schema = getSchema(session.schemaId);
    const hasGridTiles = candidates.some((c) => c.rich?.placement === "grid-tile");

    session.layout = hasGridTiles ? "grid" : (session.preferredLayout ?? "horizontal");
    session.pageSize = hasGridTiles ? 8 : (session.preferredPageSize ?? 6);
    session.page = 0;
    session.cursorInPage = 0;
    session.allCandidates = candidates;
    session.widgets = this.pluginHost.collectWidgets(ctx, candidates);
    session.phase = "sync";
    session.latencyMs = undefined;
    session.preedit = seg?.inlinePreedit || seg?.displayPreedit || session.rawInput;

    if (seg?.tag === "command") {
      const cmdLabel = seg.commandName ? `/${seg.commandName}` : "命令模式";
      session.auxUp = `${session.rawInput} [${cmdLabel}]`;
    } else {
      const expandedFlat = seg?.expandedPinyin.replace(/'/g, "") || session.rawInput;
      const head = schema.type === "shuangpin" ? `${session.rawInput} → ${expandedFlat}` : expandedFlat;
      session.auxUp = `${head} [${schema.shortName}]`;
    }
    session.clampCursor();
  }

  private runPipelineForSession(session: Session): void {
    session.cancelAsync();
    session.cancelPostCommit();
    session.postCommitMode = false;
    session.composeGen += 1;
    const abortController = new AbortController();
    session.abortController = abortController;
    const capturedGen = session.composeGen;
    const capturedRaw = session.rawInput;

    const segments = segmentSessionInput(session, this.pluginHost);
    session.segments = segments;
    this.refreshAsyncRowReservation(session);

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

    const phase0Raw: RichCandidate[] = [];
    const seg0 = segments[0];
    if (seg0?.tag === "pinyin" || seg0?.tag === "shuangpin" || seg0?.tag === "wubi") {
      if (seg0.tag !== "wubi") {
        phase0Raw.push(...this.userDict.translate(ctx));
      }
      phase0Raw.push(...this.lexicon.translate(ctx));
    }
    phase0Raw.push(...this.pluginHost.runSyncTranslators(ctx));

    if (seg0?.tag === "command" && phase0Raw.length === 0) {
      phase0Raw.push(...commandPaletteFallback(seg0, session.fromFcitx));
    } else if (seg0?.tag === "command" && seg0.raw === "/") {
      phase0Raw.push(...commandPaletteFallback(seg0, session.fromFcitx));
    }

    if (phase0Raw.length === 0 && session.rawInput.length > 0) {
      phase0Raw.push({
        id: `raw_${session.rawInput}`,
        text: session.rawInput,
        comment: "",
        score: 1,
        source: "raw_fallback",
      });
    }

    const dedupedSync = deduplicateAndRankCandidates(
      phase0Raw,
      ctx,
      this.lexicon,
      this.userDict,
      session.outputScript
    );
    const filteredSync = this.pluginHost.runSyncFilters(dedupedSync, ctx);
    this.applySessionLayoutAndAux(session, ctx, filteredSync);

    void this.runPhase1Async(session, ctx, phase0Raw, capturedGen, capturedRaw);
    this.scheduleCloudPinyin(session, capturedGen, capturedRaw);
  }

  private asyncCandidateKeys(session: Session): Set<string> {
    return new Set([...session.allCandidates, ...session.asyncCandidates]
      .filter((candidate) => candidate.source !== "raw_fallback")
      .map((candidate) => this.asyncCandidateKey(session, candidate)));
  }

  private refreshAsyncRowReservation(session: Session): void {
    const tag = session.segments[0]?.tag;
    const phonetic = tag === "pinyin" || tag === "shuangpin";
    session.reserveAsyncRow =
      (phonetic && this.sessions.cloudPinyin.enabled) ||
      ((phonetic || tag === "chiboard") && this.fcitxSettings?.qwenEnabled !== false && this.qwenDaemon.isSocketPresent()) ||
      (this.fcitxSettings?.asyncPlugins !== false &&
        (this.pluginHost.getAsyncTranslators().length > 0 || this.pluginHost.getFilters().length > 0));
  }

  private asyncCandidateKey(session: Session, candidate: Pick<RichCandidate, "text" | "consumedSyllables">): string {
    return JSON.stringify([candidate.text, candidate.consumedSyllables ?? session.segments[0]?.syllables?.length]);
  }

  private scheduleCloudPinyin(session: Session, generation: number, raw: string): void {
    const cfg = this.sessions.cloudPinyin;
    const segment = session.segments[0];
    if (!cfg.enabled || session.privateMode || session.englishMode || !segment ||
        (segment.tag !== "pinyin" && segment.tag !== "shuangpin")) return;
    const controller = new AbortController();
    session.cloudAbortController = controller;
    const { signal } = controller;
    const valid = () => !signal.aborted && !session.privateMode &&
      this.sessions.activeIc === session.ic && session.composeGen === generation && session.rawInput === raw;
    const timer = setTimeout(async () => {
      if (!valid()) return;
      const words = await this.cloudPinyin.lookup(segment, cfg.provider, signal, (words) => {
        if (!valid()) return [];
        const seen = this.asyncCandidateKeys(session);
        return words.flatMap(({ text, consumedSyllables }) => {
          const converted = convertChineseScript(text, session.outputScript);
          const key = this.asyncCandidateKey(session, { text: converted, consumedSyllables });
          if (seen.has(key)) return [];
          seen.add(key);
          return [{ text: converted, consumedSyllables }];
        });
      });
      if (!valid() || !words.length) return;
      this.appendAsyncCandidates(session, words.map(({ text, consumedSyllables }, index) => ({
        id: `cloud_${generation}_${index}`, text, consumedSyllables,
        comment: "云", score: 5 - index, source: "cloud_pinyin",
      })));
    }, 180);
    signal.addEventListener("abort", () => clearTimeout(timer), { once: true });
  }

  private appendAsyncCandidates(session: Session, candidates: RichCandidate[]): void {
    const seen = this.asyncCandidateKeys(session);
    for (const candidate of candidates) {
      const key = this.asyncCandidateKey(session, candidate);
      if (seen.has(key)) continue;
      seen.add(key);
      session.asyncCandidates.push(candidate);
    }
    const state = this.broadcastSessionRender(session);
    this.onAsyncStateUpdate?.(this.buildStateUpdate(session), state);
  }

  private async runPhase1Async(
    session: Session,
    ctx: TranslationContext,
    phase0Base: RichCandidate[],
    capturedGen: number,
    capturedRaw: string
  ): Promise<void> {
    const valid = () => !ctx.signal.aborted && !session.privateMode &&
      this.sessions.activeIc === session.ic &&
      session.composeGen === capturedGen && session.rawInput === capturedRaw;
    if (!valid()) return;
    const seg0 = ctx.segments[0];
    const needQwen =
      this.fcitxSettings?.qwenEnabled !== false &&
      (seg0?.tag === "pinyin" || seg0?.tag === "shuangpin" || seg0?.tag === "chiboard");
    const asyncPlugins = this.fcitxSettings?.asyncPlugins !== false;
    const hasAsyncPlugins =
      asyncPlugins && (this.pluginHost.getAsyncTranslators().length > 0 ||
        this.pluginHost.getFilters().length > 0);

    if (!needQwen && !hasAsyncPlugins) {
      return;
    }

    const hintCandidates = needQwen
      ? collectDaemonHintCandidates(phase0Base, ctx)
      : [];

    const [qwenCands, asyncPluginCands] = await Promise.all([
      needQwen
        ? this.qwenDaemon.translate(
            ctx,
            { hintCandidates, device: this.sessions.qwenDevice }
          )
        : Promise.resolve([] as RichCandidate[]),
      asyncPlugins ? this.pluginHost.runAsyncTranslators(ctx) : Promise.resolve([] as RichCandidate[]),
    ]);

    if (!valid()) return;

    const deduped = deduplicateAndRankCandidates(
      [...qwenCands, ...asyncPluginCands],
      ctx,
      this.lexicon,
      this.userDict,
      session.outputScript
    );
    const local = structuredClone(session.allCandidates);
    const localKeys = new Set(local.map((candidate) => this.asyncCandidateKey(session, candidate)));
    const filtered = asyncPlugins
      ? await this.pluginHost.runAllFiltersAsync([...deduped, ...local], ctx)
      : this.pluginHost.runSyncFilters([...deduped, ...local], ctx);
    if (!valid()) return;
    if (qwenCands.length > 0) session.latencyMs = this.qwenDaemon.getLatencyForContext(ctx);
    const asyncResults = filtered.flatMap((candidate, index) => {
      if (localKeys.has(this.asyncCandidateKey(session, candidate))) return [];
      const text = convertChineseScript(candidate.text, session.outputScript);
      if (localKeys.has(this.asyncCandidateKey(session, { ...candidate, text }))) return [];
      return [{
        ...candidate, text, id: `phase1_${capturedGen}_${index}`,
        comment: candidate.comment || (candidate.source === "qwen_daemon" ? "AI" : ""),
      }];
    });
    session.phase = "async_done";
    if (session.latencyMs !== undefined) session.auxUp += ` · AI·${session.latencyMs}ms`;
    this.appendAsyncCandidates(session, asyncResults);
  }

  private schedulePostCommitSuggestions(session: Session): void {
    if (session.englishMode || session.privateMode || session.rawInput.length > 0) {
      return;
    }
    const cfg = this.llmNextSuggester.getConfig();
    if (!cfg.enabled) {
      return;
    }
    const rollingCtx = session.effectiveContext().trim();
    if (!rollingCtx) {
      return;
    }

    session.cancelPostCommit();
    const capturedPostGen = session.postCommitGen;
    const capturedComposeGen = session.composeGen;

    session.postCommitTimer = setTimeout(() => {
      session.postCommitTimer = null;
      void this.runPostCommitFetch(session, rollingCtx, capturedPostGen, capturedComposeGen);
    }, this.postCommitDebounceMs);
  }

  private async runPostCommitFetch(
    session: Session,
    rollingCtx: string,
    capturedPostGen: number,
    capturedComposeGen: number
  ): Promise<void> {
    if (
      session.postCommitGen !== capturedPostGen ||
      session.composeGen !== capturedComposeGen ||
      session.rawInput.length > 0 ||
      session.englishMode ||
      session.privateMode
    ) {
      return;
    }

    const abortController = new AbortController();
    session.postCommitAbortController = abortController;
    const startedAt = Date.now();

    let suggestions: string[] = [];
    try {
      suggestions = await this.llmNextSuggester.fetchSuggestions(
        rollingCtx,
        abortController.signal,
        6
      );
    } finally {
      if (session.postCommitAbortController === abortController) {
        session.postCommitAbortController = null;
      }
    }

    if (
      abortController.signal.aborted ||
      session.postCommitGen !== capturedPostGen ||
      session.composeGen !== capturedComposeGen ||
      session.rawInput.length > 0 ||
      session.englishMode ||
      session.privateMode ||
      suggestions.length === 0
    ) {
      return;
    }

    const anchor = await this.hyprland.resolveAsync(session.lastCursor);
    if (
      abortController.signal.aborted ||
      session.postCommitGen !== capturedPostGen ||
      session.composeGen !== capturedComposeGen ||
      session.rawInput.length > 0 ||
      session.englishMode ||
      session.privateMode
    ) {
      return;
    }

    session.seq += 1;
    session.setPostCommitSuggestions(suggestions, Math.max(1, Date.now() - startedAt));
    const renderState = session.toRenderState(anchor);
    const stateUpdate = this.buildStateUpdate(session);
    this.onRenderBroadcast?.(renderState);
    this.onAsyncStateUpdate?.(stateUpdate, renderState);
  }
}
