import type {
  KeyInputEvent,
  LayoutMode,
  PanelWidget,
  RenderState,
  RichCandidate,
  Segment,
  SessionView,
} from "@nexime/sdk";
import {
  convertChineseScript,
  normalizeOutputScript,
  type OutputScript,
} from "./chinese_script";
import { normalizeCloudPinyin, type CloudPinyinConfig } from "./cloud_pinyin";
import {
  loadUserConfig,
  normalizeLayoutMode,
  normalizePageSize,
  saveUserConfig,
  type QwenDevice,
} from "./config";
import {
  DEFAULT_LLM_SUGGEST_CONFIG,
  normalizeLlmSuggestConfig,
  type LlmSuggestConfig,
} from "./llm_next_suggest";
import { getSchema, hasSchema } from "./schemas";

const MAX_CTX_CHARS = 140;

function utf8Tail(s: string, maxChars = MAX_CTX_CHARS): string {
  const chars = Array.from(s);
  if (chars.length <= maxChars) return s;
  return chars.slice(chars.length - maxChars).join("");
}

function popCodePoint(s: string): string {
  if (!s) return "";
  const chars = Array.from(s);
  chars.pop();
  return chars.join("");
}

export class Session implements SessionView {
  readonly ic: string;
  program = "";
  fromFcitx = false;
  rawInput = "";
  englishMode = false;
  schemaId: string;
  typoTolerant: boolean;
  outputScript: OutputScript = "simplified";
  uiScale: number;

  quoteDoubleOpen = true;
  quoteSingleOpen = true;
  pendingShiftSym = 0;
  shiftPressAt = 0;
  rollingCtx = "";
  lastSurroundingCtx = "";
  hasSurrounding = false;
  partialPrefixText = "";
  partialSyllables: string[] = [];
  forceClassicUI = false;
  privateMode = false;

  segments: Segment[] = [];
  allCandidates: RichCandidate[] = [];
  asyncCandidates: RichCandidate[] = [];
  asyncCursor = -1;
  reserveAsyncRow = false;
  cloudAbortController: AbortController | null = null;
  widgets: PanelWidget[] = [];
  preferredLayout: LayoutMode = "horizontal";
  preferredPageSize = 6;
  layout: LayoutMode = "horizontal";
  pageSize = 6;
  page = 0;
  cursorInPage = 0;

  seq = 0;
  fcitxResetSeq = -1;
  fcitxKeySeq = -1;
  composeGen = 0;
  postCommitGen = 0;
  postCommitMode = false;
  phase: "idle" | "sync" | "async_done" = "idle";
  preedit = "";
  auxUp = "";
  latencyMs?: number;

  lastCursor: KeyInputEvent["cursor"] = {
    x: 420,
    y: 360,
    w: 2,
    h: 24,
    scale: 1,
    display: "wayland:",
  };

  abortController: AbortController | null = null;
  postCommitTimer: ReturnType<typeof setTimeout> | null = null;
  postCommitAbortController: AbortController | null = null;
  private onPrefsChange?: (
    schemaId: string,
    typoTolerant: boolean,
    uiScale: number,
    pageSize: number,
    layout: LayoutMode,
    outputScript: OutputScript
  ) => void;
  private getGlobalRollingCtx: () => string;
  private setGlobalRollingCtx: (val: string) => void;

  constructor(
    ic: string,
    defaultSchemaId = "microsoft",
    defaultTypoTolerant = true,
    defaultUiScale = 1.0,
    onPrefsChange?: (
      schemaId: string,
      typoTolerant: boolean,
      uiScale: number,
      pageSize: number,
      layout: LayoutMode,
      outputScript: OutputScript
    ) => void,
    getGlobalRollingCtx: () => string = () => "",
    setGlobalRollingCtx: (val: string) => void = () => {},
    defaultPageSize = 6,
    defaultLayout: LayoutMode = "horizontal",
    defaultOutputScript: OutputScript = "simplified"
  ) {
    this.ic = ic;
    this.schemaId = hasSchema(defaultSchemaId) ? defaultSchemaId : "microsoft";
    this.typoTolerant = defaultTypoTolerant;
    this.outputScript = normalizeOutputScript(defaultOutputScript, "simplified");
    this.uiScale = defaultUiScale;
    this.preferredPageSize = normalizePageSize(defaultPageSize, 6);
    this.preferredLayout = normalizeLayoutMode(defaultLayout, "horizontal");
    this.pageSize = this.preferredPageSize;
    this.layout = this.preferredLayout;
    this.onPrefsChange = onPrefsChange;
    this.getGlobalRollingCtx = getGlobalRollingCtx;
    this.setGlobalRollingCtx = setGlobalRollingCtx;
  }

  get globalCursor(): number {
    const ps = Math.max(1, this.pageSize);
    return this.page * ps + this.cursorInPage;
  }

  get candidates(): RichCandidate[] {
    return this.allCandidates;
  }

  get totalPages(): number {
    if (this.allCandidates.length === 0) return 0;
    return Math.ceil(this.allCandidates.length / Math.max(1, this.pageSize));
  }

  get pageCandidates(): RichCandidate[] {
    const ps = Math.max(1, this.pageSize);
    const start = Math.max(0, this.page) * ps;
    return this.allCandidates.slice(start, start + ps);
  }

  get highlightedCandidate(): RichCandidate | undefined {
    return this.allCandidates[this.globalCursor] ?? this.allCandidates[0];
  }

  private notifyPrefs(): void {
    this.onPrefsChange?.(
      this.schemaId,
      this.typoTolerant,
      this.uiScale,
      this.preferredPageSize,
      this.preferredLayout,
      this.outputScript
    );
  }

  setSchema(schemaId: string): void {
    if (hasSchema(schemaId)) {
      this.schemaId = schemaId;
      this.notifyPrefs();
    }
  }

  setTypoTolerant(enabled: boolean): void {
    this.typoTolerant = enabled;
    this.notifyPrefs();
  }

  setOutputScript(script: OutputScript): void {
    this.outputScript = normalizeOutputScript(script, "simplified");
    this.notifyPrefs();
  }

  setUiScale(scale: number): void {
    if (Number.isFinite(scale) && scale >= 0.75 && scale <= 1.5) {
      this.uiScale = Number(scale.toFixed(2));
      this.notifyPrefs();
    }
  }

  setPageSize(size: number): void {
    const next = normalizePageSize(size, this.preferredPageSize);
    this.preferredPageSize = next;
    this.pageSize = next;
    this.clampCursor();
    this.notifyPrefs();
  }

  setLayout(layout: LayoutMode): void {
    const next = normalizeLayoutMode(layout, this.preferredLayout);
    this.preferredLayout = next;
    this.layout = next;
    this.notifyPrefs();
  }

  cancelAsync(): void {
    this.clearAsyncCandidates();
    if (this.abortController) {
      this.abortController.abort();
      this.abortController = null;
    }
  }

  clearAsyncCandidates(): void {
    this.cloudAbortController?.abort();
    this.cloudAbortController = null;
    this.asyncCandidates = [];
    this.asyncCursor = -1;
  }

  clearCloudCandidates(): boolean {
    this.cloudAbortController?.abort();
    this.cloudAbortController = null;
    const focused = this.asyncCandidates[this.asyncCursor];
    const remaining = this.asyncCandidates.filter((candidate) => candidate.source !== "cloud_pinyin");
    if (remaining.length === this.asyncCandidates.length) return false;
    this.asyncCandidates = remaining;
    this.asyncCursor = focused ? remaining.indexOf(focused) : -1;
    return true;
  }

  cancelPostCommit(): void {
    if (this.postCommitTimer !== null) {
      clearTimeout(this.postCommitTimer);
      this.postCommitTimer = null;
    }
    if (this.postCommitAbortController) {
      this.postCommitAbortController.abort();
      this.postCommitAbortController = null;
    }
    this.postCommitGen += 1;
  }

  isShowingPostCommit(): boolean {
    return (
      !this.englishMode &&
      !this.privateMode &&
      this.rawInput.length === 0 &&
      this.postCommitMode &&
      this.asyncCandidates.length > 0
    );
  }

  clearPostCommitSuggestions(): void {
    this.cancelPostCommit();
    if (this.postCommitMode) {
      this.postCommitMode = false;
      if (this.rawInput.length === 0) {
        this.clearAsyncCandidates();
        this.allCandidates = [];
        this.widgets = [];
        this.page = 0;
        this.cursorInPage = 0;
        this.phase = "idle";
        this.preedit = "";
        this.auxUp = "";
        this.latencyMs = undefined;
      }
    }
  }

  setPostCommitSuggestions(suggestions: string[], latencyMs?: number): void {
    if (this.rawInput.length > 0 || this.englishMode || this.privateMode) return;
    if (suggestions.length === 0) return;

    const normalized: string[] = [];
    const seen = new Set<string>();
    for (const raw of suggestions) {
      const conv = convertChineseScript(raw, this.outputScript).trim();
      if (conv && !seen.has(conv)) {
        seen.add(conv);
        normalized.push(conv);
        if (normalized.length >= 6) break;
      }
    }
    if (normalized.length === 0) return;

    this.postCommitMode = true;
    this.layout = "horizontal";
    this.pageSize = 6;
    this.page = 0;
    this.cursorInPage = 0;
    this.widgets = [];
    this.segments = [];
    this.phase = "async_done";
    this.preedit = "";
    this.auxUp = "AI 续写";
    this.latencyMs = latencyMs;
    this.asyncCandidates = normalized.map((text, idx) => ({
      id: `llm_next_${this.postCommitGen}_${idx}`,
      text,
      comment: "AI 续写",
      badges: [{ text: "AI", tone: "ai" as const }],
      score: 100 - idx,
      source: "llm_next",
    }));
    this.clampCursor();
  }

  clearCompose(): void {
    this.cancelAsync();
    this.cancelPostCommit();
    this.postCommitMode = false;
    this.composeGen += 1;
    this.rawInput = "";
    this.partialPrefixText = "";
    this.partialSyllables = [];
    this.segments = [];
    this.allCandidates = [];
    this.widgets = [];
    this.layout = this.preferredLayout;
    this.pageSize = this.preferredPageSize;
    this.page = 0;
    this.cursorInPage = 0;
    this.phase = "idle";
    this.preedit = "";
    this.auxUp = "";
    this.latencyMs = undefined;
  }

  appendCommittedContext(text: string): void {
    if (!text) return;
    this.rollingCtx = utf8Tail(this.rollingCtx + text, MAX_CTX_CHARS);
    this.setGlobalRollingCtx(utf8Tail(this.getGlobalRollingCtx() + text, MAX_CTX_CHARS));
    if (this.hasSurrounding && this.lastSurroundingCtx.length > 0) {
      this.lastSurroundingCtx = utf8Tail(this.lastSurroundingCtx + text, MAX_CTX_CHARS);
    }
  }

  popCommittedContext(): void {
    this.rollingCtx = popCodePoint(this.rollingCtx);
    this.setGlobalRollingCtx(popCodePoint(this.getGlobalRollingCtx()));
    if (this.hasSurrounding && this.lastSurroundingCtx.length > 0) {
      this.lastSurroundingCtx = popCodePoint(this.lastSurroundingCtx);
    }
  }

  updateSurroundingContext(eventCtx?: string): void {
    if (typeof eventCtx === "string") {
      if (eventCtx.length > 0) {
        const trimmedEv = utf8Tail(eventCtx, MAX_CTX_CHARS);
        const baseRolling = this.rollingCtx || this.getGlobalRollingCtx();
        const normBase = baseRolling.replace(/\s+/g, "");
        const normEv = trimmedEv.replace(/\s+/g, "");
        if (
          baseRolling.length > trimmedEv.length &&
          normEv.length > 0 &&
          normBase.endsWith(normEv)
        ) {
          this.lastSurroundingCtx = utf8Tail(baseRolling, MAX_CTX_CHARS);
        } else {
          this.lastSurroundingCtx = trimmedEv;
          this.rollingCtx = trimmedEv;
        }
        this.hasSurrounding = true;
      } else {
        this.lastSurroundingCtx = "";
      }
    }
  }

  effectiveContext(eventCtx?: string): string {
    if (eventCtx !== undefined) {
      this.updateSurroundingContext(eventCtx);
    }
    let base =
      this.hasSurrounding && this.lastSurroundingCtx.length > 0
        ? this.lastSurroundingCtx
        : this.rollingCtx || this.getGlobalRollingCtx();

    if (this.partialPrefixText) {
      let toAppend = this.partialPrefixText;
      for (let len = this.partialPrefixText.length; len >= 1; len--) {
        const prefix = this.partialPrefixText.slice(0, len);
        if (base.endsWith(prefix)) {
          toAppend = this.partialPrefixText.slice(len);
          break;
        }
      }
      base += toAppend;
    }

    return utf8Tail(base, MAX_CTX_CHARS);
  }

  clampCursor(): void {
    if (this.allCandidates.length === 0) {
      this.page = 0;
      this.cursorInPage = 0;
      return;
    }
    const ps = Math.max(1, this.pageSize);
    const maxPage = Math.max(0, Math.ceil(this.allCandidates.length / ps) - 1);
    if (!Number.isFinite(this.page) || this.page < 0) this.page = 0;
    if (this.page > maxPage) this.page = maxPage;
    const pcLen = this.pageCandidates.length;
    if (!Number.isFinite(this.cursorInPage) || this.cursorInPage < 0) this.cursorInPage = 0;
    if (this.cursorInPage >= pcLen) this.cursorInPage = Math.max(0, pcLen - 1);
  }

  moveCursor(delta: number): void {
    const total = this.allCandidates.length;
    if (total === 0 || !Number.isFinite(delta)) return;
    const step = Math.trunc(delta);
    const ps = Math.max(1, this.pageSize);
    const nextGlobal = (((this.globalCursor + step) % total) + total) % total;
    this.page = Math.floor(nextGlobal / ps);
    this.cursorInPage = nextGlobal % ps;
  }

  movePage(delta: number): void {
    const tp = this.totalPages;
    if (tp <= 1 || !Number.isFinite(delta)) return;
    const step = Math.trunc(delta);
    const nextPage = Math.max(0, Math.min(tp - 1, this.page + step));
    if (nextPage !== this.page) {
      this.page = nextPage;
      this.cursorInPage = 0;
    }
  }

  toRenderState(anchor: RenderState["anchor"]): RenderState {
    const schema = getSchema(this.schemaId);
    const showingPostCommit = this.isShowingPostCommit();
    const visible = !this.englishMode && (this.rawInput.length > 0 || showingPostCommit);
    const pageCands = visible ? this.pageCandidates : [];
    return {
      ic: this.ic,
      seq: this.seq,
      visible,
      phase: visible ? this.phase : "idle",
      subMode: this.englishMode ? "En" : "中",
      schemaId: this.schemaId,
      schemaName: schema.name,
      schemaShortName: schema.shortName,
      uiScale: this.uiScale,
      rawInput: this.rawInput,
      preedit: visible ? this.preedit : "",
      auxUp: visible ? this.auxUp : "",
      latencyMs: this.latencyMs,
      layout: this.layout,
      pageSize: this.pageSize,
      page: this.page,
      totalPages: visible ? this.totalPages : 0,
      cursorInPage: visible ? this.cursorInPage : 0,
      globalCursor: visible ? this.globalCursor : 0,
      candidates: pageCands,
      asyncCandidates: visible ? this.asyncCandidates : [],
      reserveAsyncRow: this.shouldReserveAsyncRow(),
      asyncCursor: visible ? this.asyncCursor : -1,
      totalCandidates: visible ? this.allCandidates.length : 0,
      widgets: visible && this.widgets.length > 0 ? this.widgets : undefined,
      anchor,
    };
  }

  shouldReserveAsyncRow(): boolean {
    return !this.privateMode && !this.englishMode && this.rawInput.length > 0 && this.reserveAsyncRow;
  }
}

export class SessionManager {
  private sessions = new Map<string, Session>();
  public defaultSchemaId: string;
  public defaultTypoTolerant: boolean;
  public defaultOutputScript: OutputScript;
  public defaultUiScale: number;
  public defaultPageSize: number;
  public defaultLayout: LayoutMode;
  public llmSuggest: LlmSuggestConfig;
  public cloudPinyin: CloudPinyinConfig;
  public qwenDevice: QwenDevice;
  public fcitxManaged = false;
  public activeIc = "default";
  public globalRollingCtx = "";
  public readonly persistConfig: boolean;

  constructor(options?: {
    defaultSchemaId?: string;
    defaultTypoTolerant?: boolean;
    defaultOutputScript?: OutputScript;
    defaultUiScale?: number;
    defaultPageSize?: number;
    defaultLayout?: LayoutMode;
    llmSuggest?: Partial<LlmSuggestConfig>;
    cloudPinyin?: Partial<CloudPinyinConfig>;
    persistConfig?: boolean;
  }) {
    this.persistConfig = options?.persistConfig ?? true;
    const saved = this.persistConfig
      ? loadUserConfig()
      : {
          schemaId: "microsoft",
          typoTolerant: true,
          outputScript: "simplified" as OutputScript,
          uiScale: 1.0,
          pageSize: 6,
          layout: "horizontal" as LayoutMode,
          llmSuggest: { ...DEFAULT_LLM_SUGGEST_CONFIG },
          cloudPinyin: undefined,
          qwenDevice: undefined,
        };
    const candidateSchema = options?.defaultSchemaId ?? saved.schemaId;
    this.defaultSchemaId = hasSchema(candidateSchema) ? candidateSchema : "microsoft";
    this.defaultTypoTolerant = options?.defaultTypoTolerant ?? saved.typoTolerant;
    this.defaultOutputScript = normalizeOutputScript(
      options?.defaultOutputScript ?? saved.outputScript,
      "simplified"
    );
    this.defaultUiScale = options?.defaultUiScale ?? saved.uiScale;
    this.defaultPageSize = normalizePageSize(options?.defaultPageSize ?? saved.pageSize, 6);
    this.defaultLayout = normalizeLayoutMode(options?.defaultLayout ?? saved.layout, "horizontal");
    this.llmSuggest = options?.llmSuggest
      ? normalizeLlmSuggestConfig({ ...saved.llmSuggest, ...options.llmSuggest }, { applyEnvApiKey: true })
      : normalizeLlmSuggestConfig(saved.llmSuggest, { applyEnvApiKey: true });
    this.cloudPinyin = normalizeCloudPinyin({ ...saved.cloudPinyin, ...options?.cloudPinyin });
    this.qwenDevice = saved.qwenDevice ?? "cpu";
    globalSessionManager = this;
  }

  getOrCreate(ic: string): Session {
    const id = ic || "default";
    if (this.activeIc !== id) {
      const previous = this.sessions.get(this.activeIc);
      previous?.cancelAsync();
      previous?.clearPostCommitSuggestions();
    }
    this.activeIc = id;
    let s = this.sessions.get(id);
    if (s) {
      this.sessions.delete(id);
      this.sessions.set(id, s);
      return s;
    }

    s = new Session(
      id,
      this.defaultSchemaId,
      this.defaultTypoTolerant,
      this.defaultUiScale,
      (schemaId, typoTolerant, uiScale, pageSize, layout, outputScript) => {
        this.applyDefaults({ schemaId, typoTolerant, uiScale, pageSize, layout, outputScript });
        this.savePreferences();
      },
      () => this.globalRollingCtx,
      (val) => {
        this.globalRollingCtx = val;
      },
      this.defaultPageSize,
      this.defaultLayout,
      this.defaultOutputScript
    );
    this.sessions.set(id, s);

    if (this.sessions.size > 128) {
      for (const key of this.sessions.keys()) {
        if (key !== id) {
          const evicted = this.sessions.get(key);
          evicted?.cancelAsync();
          evicted?.cancelPostCommit();
          this.sessions.delete(key);
          if (this.sessions.size <= 128) break;
        }
      }
    }

    return s;
  }

  peek(ic: string): Session | undefined {
    return this.sessions.get(ic);
  }

  applyDefaults(prefs: {
    schemaId: string; typoTolerant: boolean; uiScale: number; pageSize: number;
    layout: LayoutMode; outputScript: OutputScript;
  }): void {
    this.defaultSchemaId = prefs.schemaId;
    this.defaultTypoTolerant = prefs.typoTolerant;
    this.defaultOutputScript = prefs.outputScript;
    this.defaultUiScale = prefs.uiScale;
    this.defaultPageSize = prefs.pageSize;
    this.defaultLayout = prefs.layout;
    for (const session of this.sessions.values()) {
      session.schemaId = prefs.schemaId;
      session.typoTolerant = prefs.typoTolerant;
      session.outputScript = prefs.outputScript;
      session.uiScale = prefs.uiScale;
      session.preferredPageSize = prefs.pageSize;
      session.preferredLayout = prefs.layout;
      if (session.layout !== "grid" || prefs.layout === "grid") {
        session.layout = prefs.layout;
        session.pageSize = prefs.pageSize;
        session.clampCursor();
      }
    }
  }

  savePreferences(): void {
    if (!this.persistConfig || this.fcitxManaged) return;
    const envKey = process.env.NEXIME_LLM_API_KEY?.trim() || "";
    saveUserConfig({
      schemaId: this.defaultSchemaId,
      typoTolerant: this.defaultTypoTolerant,
      outputScript: this.defaultOutputScript,
      uiScale: this.defaultUiScale,
      pageSize: this.defaultPageSize,
      layout: this.defaultLayout,
      llmSuggest: {
        ...this.llmSuggest,
        apiKey: envKey && this.llmSuggest.apiKey === envKey ? "" : this.llmSuggest.apiKey,
      },
      cloudPinyin: this.cloudPinyin,
      qwenDevice: this.qwenDevice,
    });
  }

  getActive(): Session {
    return this.getOrCreate(this.activeIc);
  }

  all(): Session[] {
    return Array.from(this.sessions.values());
  }
}

let globalSessionManager: SessionManager | null = null;

export function getGlobalSessionManager(): SessionManager | null {
  return globalSessionManager;
}

export function applySessionPreference(
  ic: string,
  prefs: {
    schemaId?: string;
    toggleTypoTolerant?: boolean;
    typoTolerant?: boolean;
    outputScript?: OutputScript;
    uiScale?: number;
    pageSize?: number;
    layout?: LayoutMode;
  }
): {
  schemaId: string;
  typoTolerant: boolean;
  outputScript: OutputScript;
  uiScale: number;
  pageSize: number;
  layout: LayoutMode;
} {
  const mgr = globalSessionManager;
  if (!mgr) {
    const safeScale =
      typeof prefs.uiScale === "number" &&
      Number.isFinite(prefs.uiScale) &&
      prefs.uiScale >= 0.75 &&
      prefs.uiScale <= 1.5
        ? Number(prefs.uiScale.toFixed(2))
        : 1.0;
    return {
      schemaId: prefs.schemaId && hasSchema(prefs.schemaId) ? prefs.schemaId : "microsoft",
      typoTolerant: prefs.toggleTypoTolerant ? false : (prefs.typoTolerant ?? true),
      outputScript: normalizeOutputScript(prefs.outputScript, "simplified"),
      uiScale: safeScale,
      pageSize: normalizePageSize(prefs.pageSize, 6),
      layout: normalizeLayoutMode(prefs.layout, "horizontal"),
    };
  }
  const session = mgr.getOrCreate(ic);
  if (prefs.schemaId) {
    session.setSchema(prefs.schemaId);
  }
  if (prefs.toggleTypoTolerant) {
    session.setTypoTolerant(!session.typoTolerant);
  } else if (typeof prefs.typoTolerant === "boolean") {
    session.setTypoTolerant(prefs.typoTolerant);
  }
  if (prefs.outputScript) {
    session.setOutputScript(prefs.outputScript);
  }
  if (typeof prefs.uiScale === "number") {
    session.setUiScale(prefs.uiScale);
  }
  if (typeof prefs.pageSize === "number") {
    session.setPageSize(prefs.pageSize);
  }
  if (prefs.layout) {
    session.setLayout(prefs.layout);
  }
  return {
    schemaId: session.schemaId,
    typoTolerant: session.typoTolerant,
    outputScript: session.outputScript,
    uiScale: session.uiScale,
    pageSize: session.preferredPageSize,
    layout: session.preferredLayout,
  };
}
