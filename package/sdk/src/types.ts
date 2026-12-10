/**
 * @nexime/sdk — Rime-Benchmark Async Plugin & Rich UI Protocol Definitions
 */

export type LayoutMode = "horizontal" | "vertical" | "grid";

export type BadgeTone = "accent" | "ai" | "success" | "warn" | "muted";

export interface CandidateBadge {
  text: string;
  tone?: BadgeTone;
}

/**
 * Rich visual attachment rendered inside the HTML/WebView Candidate Panel.
 */
export interface RichAttachment {
  kind: "html" | "image" | "card" | "color";
  /**
   * Placement hint:
   * - "inline": compact thumbnail / swatch / mini-HTML rendered inside the candidate item
   * - "preview": rich side/bottom card displayed when this candidate is highlighted (or always if pinned)
   * - "grid-tile": rendered as a visual card/sticker in grid gallery mode
   */
  placement?: "inline" | "preview" | "grid-tile";
  /** Custom HTML fragment (can include `[data-nexime-commit="..."]` interactive buttons) */
  html?: string;
  /** Optional scoped CSS rules injected for this widget */
  css?: string;
  /** Image URL (`/stickers/...`, `/assets/...`, `data:image/...`, or `https://...`) */
  imageUrl?: string;
  imageAlt?: string;
  width?: number;
  height?: number;
  title?: string;
  subtitle?: string;
  footer?: string;
  colorHex?: string;
  pinned?: boolean;
}

export interface CandidateAction {
  type: "commit" | "replace_input" | "copy_image" | "plugin_action" | "noop";
  /** Text committed when `type === "commit"` (defaults to `candidate.text`) */
  commitText?: string;
  /** New raw input buffer when `type === "replace_input"` (for interactive menus like `/schema `) */
  newInput?: string;
  /** Local file path or data URL when `type === "copy_image"` (copied to Wayland clipboard via wl-copy) */
  imagePath?: string;
  /** Plugin ID & payload when `type === "plugin_action"` */
  pluginId?: string;
  actionId?: string;
  payload?: Record<string, unknown>;
}

export interface RichCandidate {
  id: string;
  /** Plain text committed to client (also used by ClassicUI fallback) */
  text: string;
  /** Optional display string if different from `text` */
  displayText?: string;
  /** Secondary comment (phonetic hint, typo note, shortcut hint, result preview) */
  comment?: string;
  badges?: CandidateBadge[];
  score: number;
  source: string;
  /** Number of syllables consumed if < full input (for Rime-style progressive partial selection) */
  consumedSyllables?: number;
  rich?: RichAttachment;
  action?: CandidateAction;
}

export interface PanelWidget {
  id: string;
  slot: "header" | "aside" | "footer";
  html: string;
  css?: string;
}

/**
 * Complete UI state broadcast over WebSocket to `nexime-overlay` & `/playground`,
 * and summarized over Unix socket to `fcitx5-bridge`.
 */
export interface RenderState {
  ic: string;
  seq: number;
  visible: boolean;
  phase: "idle" | "sync" | "async_done";
  subMode: "中" | "En";
  schemaId: string;
  schemaName: string;
  schemaShortName?: string;
  uiScale?: number;
  rawInput: string;
  preedit: string;
  auxUp: string;
  latencyMs?: number;
  layout: LayoutMode;
  pageSize: number;
  page: number;
  totalPages: number;
  /** Cursor index within the CURRENT page (0 .. pageCandidates.length - 1) */
  cursorInPage: number;
  /** Global cursor index across `allCandidates` */
  globalCursor: number;
  /** Candidates on the current page */
  candidates: RichCandidate[];
  /** Independent async candidate area; never changes primary pagination. */
  asyncCandidates?: RichCandidate[];
  /** Keep a non-selectable async row visible during composition even when empty. */
  reserveAsyncRow?: boolean;
  /** Index in asyncCandidates, or -1 when the primary area has focus. */
  asyncCursor?: number;
  /** Total candidate count across all pages */
  totalCandidates: number;
  widgets?: PanelWidget[];
  /** Screen logical coordinates (top-left anchor for Wayland Layer-Shell overlay) */
  anchor: {
    x: number;
    y: number;
    cursorH: number;
    screenW: number;
    screenH: number;
    scale: number;
    monitorName?: string;
  };
}

// ============================================================================
// Rime-Style 4-Stage Async Pipeline Interfaces
// ============================================================================

export type ProcessResult =
  | { status: "rejected" } // Pass to next Processor
  | { status: "accepted"; commit?: string } // Handled & swallowed by IME
  | { status: "noop_passthrough" }; // Explicitly let OS/app handle key

export interface KeyInputEvent {
  ic: string;
  program: string;
  seq: number;
  sym: number;
  key: string;
  states: number;
  isRelease: boolean;
  password?: boolean;
  privateMode?: boolean;
  ctx: string;
  cursor: {
    x: number;
    y: number;
    w: number;
    h: number;
    scale: number;
    display: string;
    frontend?: string;
    relativeRect?: boolean;
    monitorRelative?: boolean;
    monitor?: string;
  };
}

export interface Segment {
  tag: "pinyin" | "shuangpin" | "chiboard" | "wubi" | "japanese" | "command" | "raw" | "punct";
  raw: string;
  /** Expanded standard quanpin (identical to `raw` in quanpin mode; expanded in shuangpin mode) */
  expandedPinyin: string;
  displayPreedit: string;
  inlinePreedit?: string;
  syllables?: string[];
  spans?: Array<{ syllable: string; rawStart: number; rawEnd: number }>;
  auxFilter?: string;
  commandName?: string;
  commandArgs?: string;
}

export type NeximePlatform = "linux" | "windows" | "android";

export type PluginSettingValue = boolean | string | number;
export type PluginSettingType =
  | "boolean"
  | "string"
  | "secret"
  | "number"
  | "select"
  | "textarea"
  | "color";

export interface PluginSettingOption {
  label: string;
  value: string;
}

export interface PluginSettingField {
  key: string;
  label: string;
  description?: string;
  group?: string;
  type: PluginSettingType;
  default: PluginSettingValue;
  options?: PluginSettingOption[];
  min?: number;
  max?: number;
  step?: number;
  placeholder?: string;
}

export interface PluginSettingsPanel {
  title?: string;
  /** Custom HTML snippet rendered inside the shared cross-platform settings window; can read/write settings via `data-setting-key` or `window.NeximePluginSettingsApi` */
  html: string;
  css?: string;
}

export interface TranslationContext {
  ic: string;
  program: string;
  surroundingCtx: string;
  rawInput: string;
  segments: Segment[];
  schemaId: string;
  typoTolerant: boolean;
  signal: AbortSignal;
  platform?: "linux" | "windows" | "android";
  pluginSettings?: Record<string, PluginSettingValue>;
}

export interface NeximeProcessor {
  name: string;
  priority?: number;
  process(event: KeyInputEvent, session: SessionView): ProcessResult;
}

export interface NeximeSegmentor {
  name: string;
  priority?: number;
  segment(rawInput: string, session: SessionView): Segment[] | null;
}

export interface NeximeTranslator {
  name: string;
  /**
   * "sync" runs in Phase 0 (< 2ms budget, returned immediately inside `keyEvent`).
   * "async" runs in Phase 1 (streamed via `state_update` & WebSocket when resolved).
   */
  mode: "sync" | "async";
  priority?: number;
  timeoutMs?: number;
  translate(ctx: TranslationContext): RichCandidate[] | Promise<RichCandidate[]>;
}

export interface NeximeFilter {
  name: string;
  priority?: number;
  filter(
    candidates: RichCandidate[],
    ctx: TranslationContext
  ): RichCandidate[] | Promise<RichCandidate[]>;
}

export interface SessionView {
  readonly ic: string;
  rawInput: string;
  englishMode: boolean;
  schemaId: string;
  typoTolerant: boolean;
  globalCursor: number;
  pageSize: number;
  candidates: RichCandidate[];
  setSchema(schemaId: string): void;
  setTypoTolerant(enabled: boolean): void;
}

export interface PluginActionContext {
  ic: string;
  actionId: string;
  payload?: Record<string, unknown>;
  platform?: "linux" | "windows" | "android";
  pluginSettings?: Record<string, PluginSettingValue>;
  commit(text: string): void;
  replaceInput(newInput: string): void;
  copyImageToClipboard(imagePathOrDataUrl: string): Promise<boolean>;
}

export interface NeximePlugin {
  id: string;
  name: string;
  version?: string;
  description?: string;
  author?: string;
  platforms?: Array<"linux" | "windows" | "android">;
  defaultEnabled?: boolean;
  triggers?: string[];
  settings?: PluginSettingField[];
  settingsPanel?: PluginSettingsPanel;
  onSettingsChange?: (settings: Record<string, PluginSettingValue>) => void | Promise<void>;
  processors?: NeximeProcessor[];
  segmentors?: NeximeSegmentor[];
  translators?: NeximeTranslator[];
  filters?: NeximeFilter[];
  widgets?: (ctx: TranslationContext, candidates: RichCandidate[]) => PanelWidget[];
  onAction?: (ctx: PluginActionContext) => void | Promise<void>;
  onLoad?: () => void | Promise<void>;
  onUnload?: () => void | Promise<void>;
}
