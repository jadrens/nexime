import type {
  KeyInputEvent,
  LayoutMode,
  PanelWidget,
  RenderState,
  RichCandidate,
  Segment,
  SessionView,
} from "@nexime/sdk";
import { loadUserConfig, saveUserConfig } from "./config";
import { getSchema, hasSchema } from "./schemas";

const MAX_CTX_CHARS = 96;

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
  rawInput = "";
  englishMode = false;
  schemaId: string;
  typoTolerant: boolean;
  uiScale: number;

  quoteDoubleOpen = true;
  quoteSingleOpen = true;
  shiftAlonePending = false;
  shiftPressAt = 0;
  rollingCtx = "";
  lastSurroundingCtx = "";
  hasSurrounding = false;
  partialPrefixText = "";
  partialSyllables: string[] = [];
  forceClassicUI = false;

  segments: Segment[] = [];
  allCandidates: RichCandidate[] = [];
  widgets: PanelWidget[] = [];
  layout: LayoutMode = "horizontal";
  pageSize = 6;
  page = 0;
  cursorInPage = 0;

  seq = 0;
  composeGen = 0;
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
  private onPrefsChange?: (schemaId: string, typoTolerant: boolean, uiScale: number) => void;
  private getGlobalRollingCtx: () => string;
  private setGlobalRollingCtx: (val: string) => void;

  constructor(
    ic: string,
    defaultSchemaId = "microsoft",
    defaultTypoTolerant = true,
    defaultUiScale = 1.0,
    onPrefsChange?: (schemaId: string, typoTolerant: boolean, uiScale: number) => void,
    getGlobalRollingCtx: () => string = () => "",
    setGlobalRollingCtx: (val: string) => void = () => {}
  ) {
    this.ic = ic;
    this.schemaId = hasSchema(defaultSchemaId) ? defaultSchemaId : "microsoft";
    this.typoTolerant = defaultTypoTolerant;
    this.uiScale = defaultUiScale;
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

  setSchema(schemaId: string): void {
    if (hasSchema(schemaId)) {
      this.schemaId = schemaId;
      this.onPrefsChange?.(this.schemaId, this.typoTolerant, this.uiScale);
    }
  }

  setTypoTolerant(enabled: boolean): void {
    this.typoTolerant = enabled;
    this.onPrefsChange?.(this.schemaId, this.typoTolerant, this.uiScale);
  }

  setUiScale(scale: number): void {
    if (Number.isFinite(scale) && scale >= 0.75 && scale <= 1.5) {
      this.uiScale = Number(scale.toFixed(2));
      this.onPrefsChange?.(this.schemaId, this.typoTolerant, this.uiScale);
    }
  }

  cancelAsync(): void {
    if (this.abortController) {
      this.abortController.abort();
      this.abortController = null;
    }
  }

  clearCompose(): void {
    this.cancelAsync();
    this.composeGen += 1;
    this.rawInput = "";
    this.partialPrefixText = "";
    this.partialSyllables = [];
    this.segments = [];
    this.allCandidates = [];
    this.widgets = [];
    this.layout = "horizontal";
    this.pageSize = 6;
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
    const visible = !this.englishMode && this.rawInput.length > 0;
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
      totalCandidates: visible ? this.allCandidates.length : 0,
      widgets: visible && this.widgets.length > 0 ? this.widgets : undefined,
      anchor,
    };
  }
}

export class SessionManager {
  private sessions = new Map<string, Session>();
  public defaultSchemaId: string;
  public defaultTypoTolerant: boolean;
  public defaultUiScale: number;
  public activeIc = "default";
  public globalRollingCtx = "";
  private persistConfig: boolean;

  constructor(options?: {
    defaultSchemaId?: string;
    defaultTypoTolerant?: boolean;
    defaultUiScale?: number;
    persistConfig?: boolean;
  }) {
    this.persistConfig = options?.persistConfig ?? true;
    const saved = this.persistConfig
      ? loadUserConfig()
      : { schemaId: "microsoft", typoTolerant: true, uiScale: 1.0 };
    const candidateSchema = options?.defaultSchemaId ?? saved.schemaId;
    this.defaultSchemaId = hasSchema(candidateSchema) ? candidateSchema : "microsoft";
    this.defaultTypoTolerant = options?.defaultTypoTolerant ?? saved.typoTolerant;
    this.defaultUiScale = options?.defaultUiScale ?? saved.uiScale;
    globalSessionManager = this;
  }

  getOrCreate(ic: string): Session {
    const id = ic || "default";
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
      (schemaId, typoTolerant, uiScale) => {
        this.defaultSchemaId = schemaId;
        this.defaultTypoTolerant = typoTolerant;
        this.defaultUiScale = uiScale;
        for (const other of this.sessions.values()) {
          other.schemaId = schemaId;
          other.typoTolerant = typoTolerant;
          other.uiScale = uiScale;
        }
        if (this.persistConfig) {
          saveUserConfig({ schemaId, typoTolerant, uiScale });
        }
      },
      () => this.globalRollingCtx,
      (val) => {
        this.globalRollingCtx = val;
      }
    );
    this.sessions.set(id, s);

    if (this.sessions.size > 128) {
      for (const key of this.sessions.keys()) {
        if (key !== id) {
          this.sessions.get(key)?.cancelAsync();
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
    uiScale?: number;
  }
): { schemaId: string; typoTolerant: boolean; uiScale: number } {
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
      uiScale: safeScale,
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
  if (typeof prefs.uiScale === "number") {
    session.setUiScale(prefs.uiScale);
  }
  return {
    schemaId: session.schemaId,
    typoTolerant: session.typoTolerant,
    uiScale: session.uiScale,
  };
}
