# Nexime Wire Protocols & Integration Contracts

All Nexime (`千韵`) tiers communicate over deterministic, low-latency local IPC contracts. Every component MUST adhere strictly to the schemas and lifecycle invariants documented below.

---

## 1. Runtime Endpoints & Standard Paths

| Resource | Default Path / Endpoint | Override Env Var | Notes |
| :--- | :--- | :--- | :--- |
| **Core Unix Socket** | `$XDG_RUNTIME_DIR/nexime.sock` | `NEXIME_SOCK` | Fallback `/tmp/nexime-<uid>.sock`, mode `0600` |
| **Core HTTP + WS UI Server** | `http://127.0.0.1:18990` | `NEXIME_HOST`, `NEXIME_PORT` | Loopback-only rich panel, `/playground`, and REST API |
| **Neural Daemon Socket** | `$XDG_RUNTIME_DIR/qwen-pinyin.sock` | `QWEN_PINYIN_SOCK` | Fallback `/tmp/qwen-pinyin-<uid>.sock`, mode `0600` |
| **SQLite Lexical DB** | `~/.local/share/nexime/pinyin_lexicon.sqlite` | `NEXIME_LEXICON_DB` | Read-only WAL/mmap DB (legacy fallback: `~/.local/share/qwen-pinyin/pinyin_lexicon.sqlite`) |
| **Typo Graph & Aux Table** | `~/.local/share/nexime/typo_graph.json` | `NEXIME_TYPO_GRAPH` | Adjacency syllable graph & shape auxiliary codes |
| **User Learned Dictionary** | `~/.local/share/nexime/user_dict.sqlite` | `NEXIME_USER_DICT_DB` | Adaptive frequency, recency, and bigram/phrase SQLite DB |
| **Stickers Directory** | `~/.local/share/nexime/stickers/` | `NEXIME_STICKERS_DIR` | Served dynamically under `GET /stickers/*` |
| **User Hot-Reload Plugins** | `~/.config/nexime/plugins/` | `NEXIME_USER_PLUGINS_DIR` | Watched via `fs.watch` (`100ms` debounce) for `.ts` plugins |
| **User Preferences** | `~/.config/nexime/config.json` | `NEXIME_CONFIG_PATH` | Persists `schemaId`, `typoTolerant`, and `uiScale` |

### HTTP & WebSocket Endpoints (`127.0.0.1:18990`)
- `GET /panel` — Frameless transparent Rich Candidate Panel loaded by `nexime-overlay` (`QWebEngineView`).
- `GET /playground` (or `GET /`) — Interactive browser workbench, key simulator, and live plugin/HTML inspector.
- `GET /stickers/*` & `GET /ui/*` — Static & user-provided sticker/UI assets with path-traversal protection.
- `GET /api/status` — Engine health, active session snapshot, socket presence, and hot-reload counters.
- `GET /api/plugins` — Loaded built-in and user plugin diagnostics (`hooks`, `reloadCount`, `error`).
- `POST /api/simulate` — Headless keystroke/composition simulator (`{ ic, key, sym, states, input, ctx, schemaId, waitAsync, reset }`).
- `WS ws://127.0.0.1:18990/ws` — Bidirectional WebSocket stream for `nexime-overlay` (`?role=overlay`) and `/playground` (`?role=playground`).

### SQLite Lexicon Schema (`pinyin_lexicon.sqlite`)
- `exact_entries(py TEXT, word TEXT, boost REAL, syls TEXT, src TEXT)` — Full-pinyin phrase & character entries.
- `jianpin_entries(jp TEXT, word TEXT, boost REAL, syls TEXT, src TEXT)` — Consonant/initial abbreviation index (`jttqzh` → `今天天气真好`).
- `fuzzy_entries(fkey TEXT, word TEXT, boost REAL, syls TEXT, src TEXT)` — Canonicalized fuzzy-pinyin index (`z/zh`, `c/ch`, `s/sh`, `an/ang`, `en/eng`, `in/ing`).
- `char_pinyin(ch TEXT PRIMARY KEY, readings TEXT)` — Per-character readings and shape auxiliary code metadata (Wubi, Moqi, Flypy, Ziranma).

---

## 2. Tier 1 (`fcitx5-bridge`) ↔ Tier 2 (`nexime-core`) Unix Socket Protocol (`nexime.sock`)

- **Transport**: `AF_UNIX`, `SOCK_STREAM`, newline-delimited UTF-8 JSON (`\n`), `TCP_NODELAY` / non-blocking framing.
- **Dual-Socket Architecture**: `fcitx5-bridge` maintains **two independent connections** to `nexime.sock` so synchronous key handling never contends with unsolicited asynchronous candidate refinements:
  1. **Connection A (Command Socket)**: Request/response (`SO_SNDTIMEO = 30ms`, `SO_RCVTIMEO = 60ms`), strictly `< 2ms` Phase 0 budget (`< 1ms` typical).
  2. **Connection B (Event Stream Socket)**: Persistent background reader thread subscribed via `{"type":"subscribe_events"}\n`.

### 2.1 Connection A: Synchronous Command Messages

The Fcitx bridge sends its native preferences on startup, settings changes and
reconnect. `{"type":"fcitx_settings","fcitxSettings":{...}}` receives
`{"type":"fcitx_settings_ack"}`. The first command on a new connection can
also include the same object, applied before the command. It contains
`schemaId`, `typoTolerant`, `outputScript`, `layout`, `pageSize`, `uiScale`,
`cloudPinyin` (`enabled` and `provider`), `qwenEnabled`, `qwenDevice`,
`asyncPlugins`, and `llmSuggest` (post-commit AI continuation). Fcitx saves
these in its own `conf/nexime.conf`; after synchronization the Core web API
does not accept changes to those engine preferences.
If the native config has no engine preference keys (including a missing file
or a legacy file containing only bridge options), the bridge first sends
`{"type":"get_fcitx_settings"}`. Core returns
`{"type":"fcitx_settings_snapshot","fcitxSettings":{...}}` with the current
preferences. The bridge saves that snapshot before sending its native
preferences. An unavailable Core leaves migration pending for the next connection.

#### A. Key Event (`key_event` → `key_reply`)
Request:
```json
{
  "type": "key_event",
  "source": "fcitx5",
  "ic": "0123456789abcdef0123456789abcdef",
  "program": "kitty",
  "seq": 101,
  "sym": 120,
  "key": "x",
  "states": 0,
  "isRelease": false,
  "ctx": "芳文社",
  "forceClassicUI": false,
  "cursor": {
    "x": 420,
    "y": 360,
    "w": 2,
    "h": 24,
    "scale": 1.0,
    "display": "wayland:",
    "frontend": "wayland_v2",
    "relativeRect": false,
    "monitorRelative": true,
    "monitor": "DP-1"
  }
}
```

**Key State Bitmask (`fcitx::KeyState`)**:
- `Shift = 1 << 0` (`1`)
- `CapsLock = 1 << 1` (`2`)
- `Ctrl = 1 << 2` (`4`)
- `Alt = 1 << 3` (`8`)
- `Super = 1 << 6` (`64`)

**Common `FcitxKeySym` Values (`sym`)**:
- `a..z`: `97..122`, `A..Z`: `65..90`, `0..9`: `48..57`
- `space`: `32`, `grave` (`` ` ``): `96`, `Return`: `65293`, `KP_Enter`: `65421`, `BackSpace`: `65288`, `Tab`: `65289`, `ISO_Left_Tab`: `65056`, `Escape`: `65307`, `Delete`: `65535`
- `Home`: `65360`, `Left`: `65361`, `Up`: `65362`, `Right`: `65363`, `Down`: `65364`, `Page_Up`: `65365`, `Page_Down`: `65366`, `End`: `65367`
- `F4`: `65473`, `Shift_L`: `65505`, `Shift_R`: `65506`

**Context Fusion (`ctx`)**:
- `fcitx5-bridge` extracts up to **96 UTF-8 code points** preceding the cursor by merging `ic->surroundingText()` with a per-IC rolling commit/ASCII buffer (`mergeSurroundingAndRolling`), preserving multi-sentence history even in terminals or editors that report only the current line or lack `SurroundingText`.
- `nexime-core` maintains a matching 96-character session & global rolling context buffer (`Session.effectiveContext()`), automatically appending any uncommitted progressive partial-selection prefix (`partialPrefixText`).

**Immediate Phase 0 Response (`< 2ms`, `< 1ms` typical)**:
```json
{
  "type": "key_reply",
  "ic": "0123456789abcdef0123456789abcdef",
  "seq": 101,
  "handled": true,
  "commit": "",
  "preedit": "x",
  "auxUp": "x → x [小鹤]",
  "subMode": "中",
  "useOverlay": true,
  "pageSize": 6,
  "cursorInPage": 0,
  "candidates": [
    { "id": "c0", "text": "下", "comment": "gh" }
  ]
}
```
- If `commit` is non-empty, `fcitx5-bridge` calls `ic->commitString(commit)` and appends `commit` to its rolling context.
- If `useOverlay` is `true` (at least one `overlay` WebSocket client is connected and `forceClassicUI` is `false`), `fcitx5-bridge` keeps inline `clientPreedit` active in the client window while suppressing Fcitx5's ClassicUI popup via `panel.setCustomInputPanelCallback`, delegating visual rendering to `nexime-overlay`. If `useOverlay` is `false`, `fcitx5-bridge` seamlessly falls back to Fcitx5 `CommonCandidateList` (ClassicUI).

#### B. Wayland `wayland_v2` Cursor Probe (`zwp_input_popup_surface_v2`)
Wayland clients using `zwp_input_method_v2` (`frontend == "wayland_v2"`) do not expose global screen coordinates through `ic->cursorRect()`. To position the `LayerShellQt` overlay with pixel accuracy and sub-millisecond latency:
1. `fcitx5-bridge` creates an isolated `wl_event_queue` per Wayland connection and binds `wl_compositor`, `wl_shm`, `wp_viewporter`, `wl_output`, and `zxdg_output_manager_v1`.
2. On key press (`!isRelease && !isModifier`), it binds a `1×1` transparent (`0x00000000` `ARGB8888`) `memfd` buffer to a `wl_surface`, wraps the active `zwp_input_method_v2` proxy, and creates a `zwp_input_popup_surface_v2`.
3. Using `wp_viewporter`, it sets the logical surface destination to `4096 × 1` and performs a single `15ms`-bounded queue roundtrip:
   - `wl_surface.enter(wl_output)` identifies the exact active monitor (`monitor`, logical width/height, and scale).
   - `zwp_input_popup_surface_v2.text_input_rectangle(x, y, w, h)` yields the exact horizontal caret offset (`localCursorX = rect_x + monLogicalW - 4096`) and caret dimensions `(w, h)`.
4. On the **first keystroke of a composition** (or monitor change), `fcitx5-bridge` binary-searches the vertical flip threshold (`popH` in `2 .. monLogicalH + 1`) where the compositor flips `rect_y > 0`, recovering the exact monitor-local `bottomY` and caching it (`has_cached_bottom_y_`) so subsequent keystrokes require **only 1 Wayland roundtrip (`< 0.5ms`)**.
5. An RAII `UnmapGuard` immediately attaches `nullptr` and commits the probe surface before `probe()` returns, ensuring the probe surface is never visible and steals zero input events.
6. The resulting coordinates are sent with `"frontend": "wayland_v2"`, `"monitorRelative": true`, and `"monitor": "<output-name>"`. For XWayland / `wayland` v1 / X11 clients, `nexime-core` resolves window-relative coordinates asynchronously via Hyprland IPC (`$XDG_RUNTIME_DIR/hypr/<sig>/.socket.sock`, cached with `50ms` TTL).

#### C. Focus / Reset Lifecycle (`reset` → `ack`)
Request:
```json
{ "type": "reset", "ic": "0123456789abcdef0123456789abcdef", "reason": "focus_out" }
```
`reason` values: `"focus_out"`, `"switch_im"`, `"reset"`, `"simulate_reset"`. (When `reason === "switch_im"` and `rawInput` is non-empty, `nexime-core` returns the uncommitted `rawInput` in `commit` so switching IMs never drops typed characters.)

Response:
```json
{ "type": "ack", "commit": "" }
```

#### D. ClassicUI Mouse Candidate Selection (`select_candidate` → `key_reply`)
Used when `useOverlay == false` and the user clicks a candidate in Fcitx5 ClassicUI:
```json
{ "type": "select_candidate", "ic": "0123456789abcdef0123456789abcdef", "globalIndex": 2 }
```

Cloud pinyin is a separate selection area. Both `key_reply` and `state_update` carry
`asyncCandidates` (same item shape, with row-relative `globalIndex`) and `asyncCursor`
(-1 for primary focus). The row can contain cloud pinyin, Qwen/AI, async plugin
results, and post-commit suggestions. Results append without changing the order,
indexes, page, or cursor of primary candidates. When `reserveAsyncRow` is true,
display an empty row even before any candidates arrive; it has no selectable entries.
Unmodified Tab during composition toggles focus between the populated async and primary rows.
Without async candidates, Tab keeps its normal behavior. Shift+Tab is unchanged.
The Fcitx bridge sends `source: "fcitx5"` on key events so bare Shift taps pass through.
Other Core clients retain the Chinese/English toggle. Shift chords and long holds do not
trigger the language toggle.
For an async click, include the candidate's current `id`
as `asyncId` with that row-relative index. Stale IDs are ignored.
`key_event` may include boolean `password` and `privateMode` flags. The Fcitx bridge
sets these from the password and sensitive capabilities; cloud lookup is disabled if
either is true. Cloud requests contain only the current expanded pinyin.
Replies with a standard `key_reply` payload.

#### E. Health Check (`ping` → `pong`)
```json
{ "type": "ping" }
```
Response:
```json
{ "type": "pong", "ok": true }
```

---

### 2.2 Connection B: Unsolicited Event Push Stream

On connect, `fcitx5-bridge` sends:
```json
{ "type": "subscribe_events" }
```
`nexime-core` replies `{"type":"subscribed"}\n` and pushes newline-delimited JSON events whenever Phase 1 async translators finish or the user interacts with `nexime-overlay`:

1. **Async Candidate / Preedit Refinement (`state_update`)**:
   ```json
   {
     "type": "state_update",
     "ic": "0123456789abcdef0123456789abcdef",
     "seq": 101,
     "preedit": "xh fz vn",
     "auxUp": "xhfzvn → xiangfengzhinai [小鹤·AI·177ms]",
     "subMode": "中",
     "useOverlay": true,
     "pageSize": 6,
     "cursorInPage": 0,
     "candidates": [
       { "id": "qwen_0_香风智乃", "text": "香风智乃", "comment": "" }
     ]
   }
   ```
   `fcitx5-bridge` ignores any `state_update` whose `seq < state->last_seq_` or when the IC is no longer composing.

2. **External WebView Commit (`commit`)**:
   Triggered when the user clicks a candidate tile or `[data-nexime-commit]` button inside `nexime-overlay`:
   ```json
   {
     "type": "commit",
     "ic": "0123456789abcdef0123456789abcdef",
     "text": "香风智乃"
   }
   ```

---

## 3. Pipeline Concurrency, `composeGen`, & Progressive Partial Selection

### 3.1 `composeGen` & `AbortSignal` Stale-Result Isolation
Every `Session` maintains two monotonic counters:
- `seq`: Latest input event sequence number synchronized with `fcitx5-bridge`.
- `composeGen`: Incremented on **every** pipeline evaluation (`runPipelineForSession`) and on **every** `clearCompose()` / `reset`.

When a keystroke mutates `rawInput`:
1. `session.cancelAsync()` immediately calls `abortController.abort()` on any in-flight Phase 1 job for that IC.
2. `session.composeGen` increments (`capturedGen = session.composeGen`, `capturedRaw = session.rawInput`), and a fresh `AbortController` is attached to `TranslationContext.signal`.
3. Phase 0 runs synchronously (`userDict` + `lexicon` K-Best Viterbi/DAG + sync plugin translators + sync filters) and returns `key_reply` in `< 1ms`.
4. Phase 1 runs asynchronously in parallel (`qwenDaemon` with `220ms` `AbortSignal`-aware pause debounce + async plugin translators + async filters + Hyprland anchor refresh).
5. Before committing Phase 1 candidates to the session or broadcasting `state_update`, the pipeline verifies:
   ```ts
   if (ctx.signal.aborted || session.composeGen !== capturedGen || session.rawInput !== capturedRaw) {
     return;
   }
   ```
   This guarantees that rapid typing (`< 220ms` inter-key interval) triggers **zero LLM inference calls** and out-of-order async resolutions can **never** overwrite newer composition states.

### 3.2 Progressive Partial Selection (`consumedSyllables` / 分步选词)
Nexime implements Rime-parity progressive partial commit when a user selects a prefix word or character covering fewer syllables than the full input:
1. Segmentors populate `Segment.syllables` (`string[]`) and `Segment.spans` (`Array<{ syllable: string; rawStart: number; rawEnd: number }>`), mapping each expanded syllable back to its exact slice in `rawInput` (supporting both Quanpin variable-length syllables and Shuangpin 2-key pairs).
2. Translators tag sub-span candidates with `RichCandidate.consumedSyllables` (`1 <= consumedSyllables < totalSyllables`).
3. When the user selects such a candidate:
   - `commitText` is committed immediately to the client application (`key_reply.commit` or `commit` event).
   - `session.partialPrefixText` appends `commitText`, and `session.partialSyllables` appends the consumed syllables.
   - `session.rawInput` is sliced cleanly to `rawInput.slice(spans[consumedSyllables].rawStart)` (stripping leading apostrophes), and `runPipelineForSession(session)` immediately generates candidates for the remaining syllables—with `partialPrefixText` automatically included in `surroundingCtx` for context-aware Qwen3 prediction!
4. Once the final remaining syllable is committed, `learnIfPhonetic` records the **complete concatenated phrase** (`partialPrefixText + finalCommitText`) and full syllable sequence into `user_dict.sqlite` so the whole phrase appears as candidate `#1` next time.

---

## 4. Tier 2 (`nexime-core`) ↔ Tier 3 (`daemon`) Neural Worker Protocol (`qwen-pinyin.sock`)

- **Transport**: `AF_UNIX`, `SOCK_STREAM`, newline-delimited UTF-8 JSON (`\n`), mode `0600`.
- **Model**: Fine-tuned `Qwen3-0.6B` (`Q4_K_M` GGUF) running on `llama.cpp` (Vulkan iGPU/dGPU offload or CPU SIMD fallback) with lexicon-constrained beam/hybrid decoding and keyboard-adjacency typo graph.

### Supported Operations (`op`)

#### 1. `predict` — Context- conditioned Pinyin / Typo Decoding
Request:
```json
{
  "op": "predict",
  "ctx": "芳文社",
  "py": "xiang'feng'zhi'nai",
  "top_k": 5,
  "hybrid": true,
  "typo_tolerant": true,
  "typo_penalty": 1.0
}
```
Response:
```json
{
  "ok": true,
  "candidates": ["香风智乃", "想疯了"],
  "segments": ["xiang", "feng", "zhi", "nai"],
  "ms": 177.2
}
```
- **Server-Side Preemption**: Each `predict` increments an atomic generation counter (`g_latest_predict_gen`) and polls client socket liveness (`POLLHUP` / `MSG_PEEK`). If `nexime-core` aborts and closes the socket—or sends a newer `predict`—`llama.cpp` aborts decoding mid-step immediately.
- **Inference device**: `predict` and `warmup` accept an optional `device` of
  `"cpu"` (zero GPU layers, mmap on, mlock off) or `"gpu"` (GPU offload
  if the backend supports it, using `--ngl` if nonzero or 99 layers otherwise).
  Core sends its saved `qwenDevice` preference,
  defaulting to CPU. Changing the device reloads the addressed model on the
  next request. Omitting the field keeps the daemon's current device.

#### 2. `warmup` — Proactive Wake from Auto-Hibernation
When `QwenDaemonTranslator` sees a multi-syllable composition (`expectedChars >= 2`), it fires an asynchronous fire-and-forget `warmup` (throttled to once every `25s`) *before* waiting out the `220ms` typing pause:
```json
{ "op": "warmup" }
```
Response:
```json
{ "ok": true, "sleeping": false, "rss_mb": 468.5 }
```
If the daemon was hibernating, it reloads weights onto Vulkan/CPU immediately so the model is hot by the time the user pauses.

#### 3. `sleep` — Immediate VRAM / RAM Hibernation
Explicitly unloads `llama_model` and `llama_context` buffers (also triggered automatically by `maybe_hibernate_idle()` after `--idle-sleep-sec`, default `120s` of inactivity), dropping GPU VRAM/GTT footprint to **`0–2 MB`**:
```json
{ "op": "sleep" }
```
Response:
```json
{ "ok": true, "sleeping": true, "rss_mb": 24.1 }
```

#### 4. `status` / `ping` — Worker Health & Hibernation Telemetry
```json
{ "op": "status" }
```
Response:
```json
{ "ok": true, "sleeping": false, "rss_mb": 468.5 }
```

#### 5. `clear_cache` — Flush Prefix / Beam Caches
```json
{ "op": "clear_cache" }
```
Response:
```json
{ "ok": true }
```

---

## 5. Tier 2 (`nexime-core`) ↔ Tier 4 (`panel-ui` / `nexime-overlay`) WebSocket Protocol

Endpoint: `ws://127.0.0.1:18990/ws`

1. **Client → Server Handshake** (on WebSocket open, alongside `?role=overlay|playground`):
   - Overlay WebView: `{ "type": "hello", "role": "overlay" }`
   - Browser Workbench: `{ "type": "hello", "role": "playground" }`
   *(Note: `nexime-core` computes `useOverlay = (overlayClientCount > 0) && !session.forceClassicUI`. Playground events under `ic = "playground"` are isolated from `nexime-overlay` and `fcitx5-bridge`.)*

2. **Server → Client Render Broadcast**:
   ```json
   {
     "type": "render",
     "state": { /* Full RenderState from @nexime/sdk */ }
   }
   ```

3. **Overlay → Server Placement**:
   - `{ "type": "overlay_placement", "ic": "...", "above": true }` reports
     the current input context's measured placement. Above the caret, the async
     row is displayed first and Up enters it; Down returns to the primary row.
     The overlay sends `above: false` for normal placement or a hidden popup.

4. **Client → Server Interactive Pointer Events**:
   - Select candidate on current page (`0 .. state.candidates.length - 1`):
     `{ "type": "select_on_page", "ic": "...", "index": 0 }`
   - Select from the async row: the same message with a row-relative index and
     `"asyncId": "<candidate.id>"`. The WebSocket render state carries
     `asyncCandidates` and `asyncCursor` separately from primary candidates.
   - Flip candidate page (`delta`: `-1` or `1`):
     `{ "type": "page", "ic": "...", "delta": 1 }`
   - Direct HTML button commit (`[data-nexime-commit="..."]`):
     `{ "type": "direct_commit", "ic": "...", "text": "..." }`
   - Custom Plugin Action (`[data-nexime-plugin="..."]`):
     `{ "type": "plugin_action", "ic": "...", "pluginId": "...", "actionId": "...", "payload": {} }`

---

## 6. `panel-ui` JS ↔ `nexime-overlay` Qt6 `LayerShellQt` Bridge

Inside `QWebEngineView`, `panel-ui` synchronizes exact DOM bounding-box geometry, target monitor, and visibility to the C++ Wayland `wlr-layer-shell` host via `document.title`:

```js
document.title = "NEXIME:" + JSON.stringify({
  visible: Boolean(state.visible),
  x: Math.round(clampedX),
  y: Math.round(clampedY),
  w: Math.ceil(rect.width),
  h: Math.ceil(rect.height),
  seq: state.seq ?? 0,
  screen: state.anchor?.monitorName || ""
});
```

### Wayland Layer-Shell Invariants (`nexime-overlay`)
- **Zero Focus Stealing**: Configured on `LayerShellQt::Window::LayerOverlay` with `KeyboardInteractivityNone`, `exclusiveZone = -1`, `Qt::WindowDoesNotAcceptFocus`, and `WA_ShowWithoutActivating`. Active Wayland/XWayland client windows **never** lose keyboard focus, even when clicking interactive HTML buttons inside the overlay (`mousedown` calls `preventDefault()`).
- **Multi-Monitor Pinning**: When `screen` matches a `QScreen::name()` (e.g., `"DP-1"`, `"eDP-1"`), `nexime-overlay` binds the `LayerShellQt::Window` directly to that `QScreen` (`ScreenFromQWindow`) and applies monitor-local `(x, y)` margins with automatic bottom/right screen-edge clamping.
- **Off-Screen Frame-Callback Immunity**: When hidden, `nexime-overlay` shrinks to `1×1` with `WA_TransparentForMouseEvents` and a `(-100, -100, 1, 1)` input mask. Because Wayland compositors throttle `wl_surface.frame` (`requestAnimationFrame`) on masked surfaces, `panel-ui` pairs `queueMicrotask` + `ResizeObserver` with `requestAnimationFrame` so waking the panel measures DOM layout and emits `NEXIME:` on the exact same microtask tick.

## 7. Windows TSF Named Pipes — Cloud Pinyin

The Windows command and event pipes (`nexime-tsf-cmd-<session>` and `nexime-tsf-evt-<session>`) carry newline-delimited UTF-8 JSON.

- `key_event` accepts boolean `password` and `privateMode` (default `false`). Either suppresses cloud lookup and clears outstanding cloud candidates.
- `key_reply` and asynchronous `state_update` carry `asyncCandidates` (cloud pinyin, Qwen, and post-commit AI suggestions, in the same item format as `candidates`) and `asyncCursor` (zero-based, or `-1` for main-row focus). Missing fields are treated as an empty, unfocused row. Async arrivals do not change the main row's indexes, page, or cursor.
- `reserveAsyncRow: true` keeps the row visible while composing even when `asyncCandidates` is empty.
- To select an async item with `select_candidate`, send its zero-based row index and `asyncId` (the item's `id`). The engine verifies the ID against the current row. Without `asyncId`, the index is still a global main-list index.
- The Windows settings API reads and patches `cloudPinyin` with `enabled` (default `true`) and `provider` (`auto`, `baidu`, `bing`, or `google`). Auto tries Baidu, Bing, then Google.
