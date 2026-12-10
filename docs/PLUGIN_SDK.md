# NexIME Plugin SDK (`@nexime/sdk`) Developer Guide

> [!NOTE]
> **Work in Progress (开发中)**: NexIME (`千韵`) is in active early development. `@nexime/sdk` interfaces, declarative `PluginSettingField` schemas, and the portable `.nexplugin.js` bundle format are actively evolving alongside the Linux, Windows, and Android hosts.

NexIME (`千韵`) features a write-once, hot-reloading TypeScript Plugin SDK (`@nexime/sdk`) inspired by Rime's classic **Processor → Segmentor → Translator → Filter** architecture—reimagined for sub-millisecond synchronous composition, non-blocking `AbortSignal`-aware async streaming, declarative cross-platform plugin settings (`desktop/panel-ui/dist/settings.html`), and portable `.nexplugin.js` execution across Linux (Bun), Windows (`NeximeEngine`), and Android (QuickJS / WebView).

---

## 1. Quick Start & Hot-Reload Workflow

User plugins live in `~/.config/nexime/plugins/` (configurable via `NEXIME_USER_PLUGINS_DIR`).

1. **Zero-Build TypeScript**: Drop any `.ts` file exporting `definePlugin({ ... })` as its default export into `~/.config/nexime/plugins/`.
2. **Automatic SDK Linking**: On startup, `PluginHost` registers a Bun module resolver for `@nexime/sdk` and creates `~/.config/nexime/plugins/node_modules/@nexime/sdk` automatically so your IDE/LSP gets full autocomplete and strict typechecking out of the box.
3. **100ms Live Hot-Reload**: `PluginHost` watches `~/.config/nexime/plugins/` via `fs.watch` (`100ms` debounce). Saving a `.ts` file gracefully invokes the previous module's `onUnload()`, imports the fresh module, invokes `onLoad()`, increments `reloadCount`, and immediately re-renders any active composition in `nexime-overlay` and `/playground`—with **zero daemon restart**.

Try the bundled examples right away:
```bash
mkdir -p ~/.config/nexime/plugins
cp examples/plugins/github_shortcode.ts ~/.config/nexime/plugins/
cp examples/plugins/translate_async.ts ~/.config/nexime/plugins/
```

Inspect active plugins, configure plugin settings, and check reload counts via:
- Opening the shared Cross-Platform Settings & Plugin Center at `http://127.0.0.1:18990/settings` (`bun run cli settings`)
- Typing `/plugins` directly in any input box
- Opening the live browser workbench at `http://127.0.0.1:18990/playground`
- Listing or bundling portable `.nexplugin.js` artifacts via CLI:
  ```bash
  bun run cli plugin list
  bun run cli plugin bundle examples/plugins/github_shortcode.ts -o dist/github_shortcode.nexplugin.js
  ```

---

## 2. Two-Phase Pipeline Execution Model

Every keystroke flows through a Rime-style 4-stage pipeline split into **Phase 0 (Synchronous)** and **Phase 1 (Asynchronous Stream)** so keystrokes never block on network, disk, or LLM work:

```mermaid
sequenceDiagram
    participant App as Wayland / X11 App
    participant Bridge as fcitx5-bridge
    participant Core as Nexime Core (Pipeline + PluginHost)
    participant Sync as Sync Plugins & SQLite DAG
    participant Async as Async Plugins & Qwen3 Daemon
    participant UI as nexime-overlay / WebView

    App->>Bridge: Key Press
    Bridge->>Core: key_event (seq, raw key, 96-char ctx, cursor)
    Note over Core: Cancel prior AbortSignal & increment composeGen
    Core->>Sync: 1. Processors -> 2. Segmentors -> 3. Sync Translators -> 4. Sync Filters
    Sync-->>Core: RichCandidate[] (< 1ms)
    Core-->>Bridge: key_reply (Phase 0 preedit & candidates)
    Core-->>UI: WS render (phase: "sync")
    par Phase 1 Background Stream
        Core->>Async: translate(ctx) with AbortSignal & timeoutMs
        Async-->>Core: Resolved RichCandidate[]
    end
    Note over Core: Verify !signal.aborted && composeGen === capturedGen
    Core->>Async: Run Sync + Async Filters & collectWidgets()
    Core-->>UI: WS render (phase: "async_done")
    Core-->>Bridge: state_update (unsolicited Connection B push)
```

### Key Execution Rules
- **Priority Ordering**: Hooks in `processors`, `segmentors`, `translators`, and `filters` are sorted in **descending `priority` order** (default `priority: 50`; higher runs first).
- **Phase 0 Budget (`< 2ms` total)**: `processors`, `segmentors`, `mode: "sync"` translators, synchronous `filters`, and `widgets()` run synchronously on the hot keystroke path. Never perform blocking I/O in `sync` hooks.
- **Phase 1 Timeouts & Cancellation**: `mode: "async"` translators run concurrently via `Promise.all`, bounded by `timeoutMs` (default `350ms`; configurable per translator, e.g. `1200ms` for HTTP/LLM). Always pass `ctx.signal` (`AbortSignal`) to `fetch()`, timers, or child tasks and bail out early when `ctx.signal.aborted` is `true`.

---

## 3. Complete TypeScript API Reference

All types below are exported directly from `@nexime/sdk` ([packages/sdk/src/types.ts](../packages/sdk/src/types.ts)).

### 3.1 `NeximePlugin` & `definePlugin`

```ts
import { definePlugin, type NeximePlugin } from "@nexime/sdk";

export interface NeximePlugin {
  id: string;
  name: string;
  version?: string;
  description?: string;
  processors?: NeximeProcessor[];
  segmentors?: NeximeSegmentor[];
  translators?: NeximeTranslator[];
  filters?: NeximeFilter[];
  widgets?: (ctx: TranslationContext, candidates: RichCandidate[]) => PanelWidget[];
  onAction?: (ctx: PluginActionContext) => void | Promise<void>;
  onLoad?: () => void | Promise<void>;
  onUnload?: () => void | Promise<void>;
}

export function definePlugin(plugin: NeximePlugin): NeximePlugin;
```

### 3.2 Stage 1 — `NeximeProcessor` (Key Event Interception)

Processors inspect raw key events before built-in command or Pinyin/Shuangpin handlers run.

```ts
export type ProcessResult =
  | { status: "rejected" } // Pass key to next Processor / built-in pipeline
  | { status: "accepted"; commit?: string } // Consumed by IME (optionally commits `commit`)
  | { status: "noop_passthrough" }; // Explicitly let OS / client app handle key

export interface NeximeProcessor {
  name: string;
  priority?: number;
  process(event: KeyInputEvent, session: SessionView): ProcessResult;
}
```

Supporting input & session views:
```ts
export interface KeyInputEvent {
  ic: string;
  program: string;
  seq: number;
  sym: number;
  key: string;
  states: number; // Bitmask: Shift=1, CapsLock=2, Ctrl=4, Alt=8, Super=64
  isRelease: boolean;
  ctx: string; // Up to 96 UTF-8 chars of surrounding + rolling context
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

export interface SessionView {
  readonly ic: string;
  rawInput: string;
  englishMode: boolean;
  schemaId: string;
  typoTolerant: boolean;
  globalCursor: number;
  pageSize: number;
  candidates: RichCandidate[];
  asyncCandidates?: RichCandidate[];
  asyncCursor?: number;
  setSchema(schemaId: string): void;
  setTypoTolerant(enabled: boolean): void;
}
```
> **Tip**: If a processor mutates `session.rawInput` (for example setting `session.rawInput = ":"`) and returns `{ status: "accepted" }` without a `commit` string, `NeximePipeline` automatically runs segmentation and translation on the updated `session.rawInput` (or clears the compose state if `session.rawInput` became `""`).

### 3.3 Stage 2 — `NeximeSegmentor` (Buffer Segmentation)

Segmentors parse `rawInput` into typed `Segment` spans. Return `null` (or `[]`) to defer to the next segmentor or Nexime's built-in `/command`, `=math`, and Shuangpin/Quanpin segmentor.

```ts
export interface Segment {
  tag: "pinyin" | "shuangpin" | "command" | "raw" | "punct";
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

export interface NeximeSegmentor {
  name: string;
  priority?: number;
  segment(rawInput: string, session: SessionView): Segment[] | null;
}
```

### 3.4 Stage 3 — `NeximeTranslator` (Sync & Async Candidate Generation)

```ts
export interface TranslationContext {
  ic: string;
  program: string;
  surroundingCtx: string;
  rawInput: string;
  segments: Segment[];
  schemaId: string;
  typoTolerant: boolean;
  signal: AbortSignal;
}

export interface NeximeTranslator {
  name: string;
  /**
   * "sync" runs in Phase 0 (< 2ms budget, returned immediately inside `keyEvent`).
   * "async" runs in Phase 1 (streamed via `state_update` & WebSocket when resolved).
   */
  mode: "sync" | "async";
  priority?: number;
  timeoutMs?: number; // Default: 350ms for async translators
  translate(ctx: TranslationContext): RichCandidate[] | Promise<RichCandidate[]>;
}
```

### 3.5 Stage 4 — `NeximeFilter` (Post-Ranking Candidate Transformation)

Filters inspect, re-rank, annotate, or deduplicate merged candidates. Filters returning a synchronous `RichCandidate[]` array run in both Phase 0 and Phase 1; filters returning a `Promise<RichCandidate[]>` run in Phase 1 (`350ms` timeout).

```ts
export interface NeximeFilter {
  name: string;
  priority?: number;
  filter(
    candidates: RichCandidate[],
    ctx: TranslationContext
  ): RichCandidate[] | Promise<RichCandidate[]>;
}
```

### 3.6 Candidates, Rich Attachments, Actions, & Panel Widgets

```ts
export type LayoutMode = "horizontal" | "vertical" | "grid";
export type BadgeTone = "accent" | "ai" | "success" | "warn" | "muted";

export interface CandidateBadge {
  text: string;
  tone?: BadgeTone;
}

export interface RichAttachment {
  kind: "html" | "image" | "card" | "color";
  /**
   * - "inline": compact thumbnail / color swatch rendered inside the candidate row
   * - "preview": side/bottom card displayed when highlighted (or always if `pinned: true`)
   * - "grid-tile": switches panel layout to 8-per-page visual sticker/image gallery mode
   */
  placement?: "inline" | "preview" | "grid-tile";
  /** Custom HTML fragment (supports `[data-nexime-commit]` and `[data-nexime-plugin]`) */
  html?: string;
  /** Optional scoped CSS injected into the candidate panel `<style>` element */
  css?: string;
  /** Asset URL (`/stickers/...`, `/assets/...`, `data:image/...`, or `https://...`) */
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
  commitText?: string;
  newInput?: string;
  imagePath?: string; // Copied to Wayland clipboard via `wl-copy`
  pluginId?: string;
  actionId?: string;
  payload?: Record<string, unknown>;
}

export interface RichCandidate {
  id: string;
  text: string;
  displayText?: string;
  comment?: string;
  badges?: CandidateBadge[];
  score: number; // ~200+ top priority, ~100-195 normal lexical/AI, ~40 fallback palette
  source: string;
  /** Syllables consumed if < total syllables (enables progressive partial selection / 分步选词) */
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

export interface PluginActionContext {
  ic: string;
  actionId: string;
  payload?: Record<string, unknown>;
  commit(text: string): void;
  replaceInput(newInput: string): void;
  copyImageToClipboard(imagePathOrDataUrl: string): Promise<boolean>;
}
```

### 3.7 `RenderState` (Full WebSocket UI Snapshot)

```ts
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
  cursorInPage: number;
  globalCursor: number;
  candidates: RichCandidate[];
  totalCandidates: number;
  widgets?: PanelWidget[];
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
```

---

## 4. Interactive HTML Cards & Custom Actions

Inside `RichAttachment.html` or `PanelWidget.html`, `panel-ui` intercepts pointer presses (`mousedown` with `preventDefault()`, preserving active window focus under Wayland `LayerShellQt`) on two declarative `data-*` attributes:

1. **Instant Text Commit (`data-nexime-commit`)**:
   ```html
   <button data-nexime-commit="🚀">Commit Emoji</button>
   ```
   Clicking immediately commits `"🚀"` to the focused client application and closes the panel.

2. **Plugin Callback (`data-nexime-plugin`)**:
   ```html
   <button
     data-nexime-plugin="my_plugin"
     data-nexime-action="insert_snippet"
     data-nexime-payload='{"lang":"ts"}'
   >
     Insert Snippet
   </button>
   ```
   *(Alternatively, any extra `data-*` attributes such as `data-prefix="feat: "` are forwarded automatically as `ctx.payload.prefix` when `data-nexime-payload` is omitted.)*
   This invokes `onAction(ctx: PluginActionContext)` in your plugin (`1000ms` timeout), where you can call `ctx.commit(...)`, `ctx.replaceInput(...)`, or `await ctx.copyImageToClipboard(...)`.

> **Security Best Practice**: Always HTML-escape untrusted strings (`rawInput`, `surroundingCtx`, remote API responses) before interpolating into `rich.html` or `data-*` attributes.

---

## 5. Reference Plugin Walkthroughs

Nexime ships two complete, strict-typed reference plugins in `examples/plugins/`:

1. **[examples/plugins/github_shortcode.ts](../examples/plugins/github_shortcode.ts)** — *Synchronous Multi-Stage Plugin*
   - Uses a `NeximeProcessor` to capture `:shortcode` inline triggers (while letting numeric colons like `12:30` pass through and mapping `::` to `：`).
   - Uses a `NeximeSegmentor` to normalize `:rocket` into `{ tag: "command", commandName: "gh", commandArgs: "rocket" }` so both `:rocket` and `/gh rocket` share one translator.
   - Uses a `mode: "sync"` `NeximeTranslator` + `RichAttachment` (`kind: "card"`) + `onAction` to surface GitHub emojis and Conventional Commit prefixes (`feat: ✨ `, `fix: 🐛 `).

2. **[examples/plugins/translate_async.ts](../examples/plugins/translate_async.ts)** — *Asynchronous `AbortSignal`-Aware Plugin*
   - Pairs a `mode: "sync"` translator (serving `< 0.1ms` LRU cache hits and instant command-palette hints) with a `mode: "async"` translator (`timeoutMs: 1200`).
   - Implements a `180ms` `AbortSignal`-aware pause debounce and forwards `ctx.signal` to `fetch()` so fast keystrokes never trigger redundant HTTP/LLM calls.
   - Translates `/tr <text>` or—when `/tr` is typed with no arguments—automatically translates the trailing sentence from `ctx.surroundingCtx`.

---

## 6. Headless Simulation & Automated Testing

You can test plugins programmatically without touching your live desktop IME session by posting to `POST /api/simulate` (using `ic: "playground"`):

```bash
curl -s http://127.0.0.1:18990/api/simulate \
  -H "Content-Type: application/json" \
  -d '{"ic":"playground","input":"/tr 你好世界","waitAsync":true}' | jq '.state.candidates'
```
