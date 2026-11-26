# Nexime (`千韵`)

<p align="center">
  <strong>Next-Generation Rime-Inspired 4-Tier Async Neural & Rich-UI Input Method Engine</strong><br/>
  <em>Sub-millisecond Viterbi/DAG lexical composition · Pause-triggered local Qwen3-0.6B context & typo prediction · Hot-reloading TypeScript Plugin SDK · Native Wayland Layer-Shell WebView Overlay · Android NDK/Kotlin</em>
</p>

<p align="center">
  <strong>English</strong> · <a href="README.zh-CN.md">简体中文</a> · <a href="docs/PLUGIN_SDK.md">Plugin SDK</a> · <a href="PROTOCOL.md">Wire Protocol</a> · <a href="CONTRIBUTING.md">Contributing</a>
</p>

---

## Overview

**Nexime (`千韵`)** is an extensible, privacy-first, Rime-inspired **4-tier asynchronous input method engine** built for modern Linux Wayland desktops (Fcitx5) and Android devices:

- **Zero-Jank Two-Phase Composition**: Phase 0 delivers `< 1ms` K-Best Viterbi / DAG lexical sentence candidates synchronously on every keystroke with **zero GPU load** during rapid typing. When you pause for `220ms`, Phase 1 streams context-conditioned predictions and typo corrections from a local fine-tuned **`Qwen3-0.6B` (`Q4_K_M`)** worker—or cancels instantaneously via `AbortSignal` + `composeGen` if you keep typing.
- **Auto-Hibernating Local Neural Worker (`0 MB` Idle VRAM)**: Powered by C++ `llama.cpp` (Vulkan iGPU/dGPU offload + CPU SIMD fallback), the Tier 3 daemon proactively wakes on multi-syllable `warmup` hints and automatically unloads VRAM/GTT buffers down to **`0–2 MB`** after `120s` of inactivity.
- **Hot-Reloading TypeScript Plugin SDK (`@nexime/sdk`)**: Drop `.ts` files into `~/.config/nexime/plugins/` to add custom `Processors`, `Segmentors`, sync/async `Translators`, `Filters`, interactive HTML cards, and sticker galleries—reloaded live in `100ms` via `fs.watch` without restarting your IME.
- **Focus-Preserving Wayland Rich Overlay**: Combines a native Qt6 `LayerShellQt` (`wlr-layer-shell`, `KeyboardInteractivityNone`) transparent WebView host with a sub-millisecond `zwp_input_popup_surface_v2` (`wayland_v2`) cursor probe in `fcitx5-bridge`, plus automatic graceful fallback to Fcitx5 ClassicUI.
- **Cross-Platform Core (`android/`)**: Includes an Android NDK / Kotlin `InputMethodService` submodule sharing the C++ `llama.cpp` + SQLite lexical engine on mobile hardware.

---

## 4-Tier System Architecture

```mermaid
flowchart TB
    subgraph Client["Desktop & Mobile Frontends"]
        App["Wayland / XWayland Client Apps"]
        AndroidApp["android/ — Kotlin IME + JNI/NDK Engine"]
    end

    subgraph Tier1["Tier 1: fcitx5-bridge (C++20 Thin Addon)"]
        Bridge["Dual AF_UNIX Client (Cmd <2ms + Event Push)"]
        Probe["wayland_v2 Cursor Probe (zwp_input_popup_surface_v2)"]
        CtxFuse["96-Char Surrounding + Rolling Context Fusion"]
    end

    subgraph Tier2["Tier 2: packages/core (Bun / TypeScript Engine)"]
        Pipe["4-Stage Async Pipeline (composeGen + AbortSignal)"]
        Lex["SQLite Lexicon K-Best Viterbi / DAG + UserDict"]
        SDK["PluginHost (@nexime/sdk 100ms fs.watch Hot-Reload)"]
        Cloud["Optional Alt+Return Cloud LLM Escalation"]
    end

    subgraph Tier3["Tier 3: daemon (C++ llama.cpp Worker)"]
        Qwen["Qwen3-0.6B (Q4_K_M) Vulkan / CPU Predictor"]
        Hibernate["220ms Pause Trigger · Proactive warmup · 120s Idle Auto-Sleep (0 MB VRAM)"]
    end

    subgraph Tier4["Tier 4: wayland-overlay + panel-ui"]
        Overlay["Qt6 LayerShellQt Frameless WebView (KeyboardInteractivityNone)"]
        Playground["/playground Live Browser Workbench & Inspector"]
    end

    App <-->|"KeyEvents / Preedit / Commit"| Bridge
    Probe --> Bridge
    CtxFuse --> Bridge
    Bridge <-->|"nexime.sock (Sync Phase 0 & Async Phase 1)"| Pipe
    Pipe <--> Lex
    Pipe <--> SDK
    Pipe -.->|"Opt-in Alt+Return"| Cloud
    Pipe <-->|"qwen-pinyin.sock (predict / warmup / sleep)"| Qwen
    Qwen --- Hibernate
    Pipe <-->|"ws://127.0.0.1:18990/ws (RenderState)"| Overlay
    Pipe <-->|"HTTP + WS"| Playground
    AndroidApp -.->|"Shared C++ Lexicon & GGUF Core"| Qwen
```

---

## Supported Schemas & Rime Parity

Nexime provides out-of-the-box parity with Rime power-user workflows across **6 phonetic schemas**—switchable live via **`F4`**, **`Ctrl+` `**, or typing **`/schema`**:

| Schema ID | Name | Key Layout & Special Rules | Shape Auxiliary Codes (`[` or `` ` ``) |
| :--- | :--- | :--- | :--- |
| `microsoft` | **Microsoft Shuangpin** (`微软双拼`) | Default schema; `; = ing` (smartly distinguishes Shuangpin final vs `；` punctuation), `y = ü/uai`, `o`-led zero initials | Wubi 86 (`五笔`) + Moqi / Flypy fallback |
| `xiaohe` | **Xiaohe Shuangpin** (`小鹤双拼`) | Double-letter zero initials (`aa`, `ah`, `ai`, `an`, `ao`, `ee`, `ei`, `en`, `er`, `oo`, `ou`), `v = ü/ui` | Flypy (`鹤形`) |
| `moqi` | **Moqi Shuangpin** (`墨奇双拼`) | Flypy phonetic layout paired with Moqi radical/stroke auxiliary disambiguation | Moqi (`墨奇音形`) |
| `ziranma` | **Ziranma Shuangpin** (`自然码`) | Classic Ziranma finals (`y = ing/uai`, `v = ü/ui`, `o`/double-letter zero initials) | Ziranma (`自然码辅码`) |
| `sogou` | **Sogou Shuangpin** (`搜狗双拼`) | `; = ing`, `y = ü/uai`, `v = ui`, `o`-led zero initials | Wubi / Flypy |
| `quanpin` | **Standard Quanpin** (`全拼`) | Dynamic programming syllable segmentation, Jianpin (`jttqzh` → `今天天气真好`), fuzzy pinyin (`z/zh`, `an/ang`), adjacency typo graph | Wubi / Flypy |

### Rime-Grade Editing, Disambiguation, & Context Features
- **Progressive Partial Selection (`分步选词` / `consumedSyllables`)**: Select a 1- or 2-character prefix candidate mid-sentence; Nexime commits the prefix immediately, slices the remaining syllables cleanly via `Segment.spans`, feeds the committed prefix into Qwen3 context, and automatically learns the **complete composed phrase** into `user_dict.sqlite` once the final syllable is committed.
- **Shape Auxiliary Code Filtering (`[` / `` ` ``)**: Append `[` or `` ` `` followed by 1–2 shape strokes/radicals at **any** single-character or multi-syllable length (e.g. `nihao[wq`) to pinpoint exact homophones without paging. Press `Ctrl+BackSpace` or `Ctrl+W` to strip the auxiliary suffix in a single chord.
- **96-Character Context Tracking**: Fuses Wayland/Fcitx5 `SurroundingText` with a UTF-8 rolling commit & ASCII passthrough buffer (up to **96 characters**), maintaining coherent cross-clause context even inside terminals (`kitty`, `foot`, `alacritty`) and browsers that omit surrounding text.
- **Optional `Alt+Return` Cloud LLM Escalation**: 100% offline by default; when explicitly configured with an OpenAI-compatible API key, pressing `Alt+Return` while composing escalates ambiguous long-tail/polyglot inputs to a cloud LLM on demand.
- **Complete Rime Keyboard Ergonomics**:
  - **Bare `Shift` (`<= 300ms`)**: Seamless `中` / `En` toggle (commits raw ASCII buffer cleanly on toggle).
  - **`F4` / `Ctrl+\``**: Open interactive schema & typo-tolerance switcher.
  - **`Shift+Return`**: Commit formatted phonetic string with syllable spaces.
  - **`Shift+Delete` / `Ctrl+K`**: Delete highlighted learned phrase from `user_dict.sqlite`.
  - **`Ctrl+BackSpace` / `Ctrl+W`**: Delete previous syllable (or auxiliary filter) in one chord.
  - **`Ctrl+N` / `Ctrl+P` / `Ctrl+J` / `Tab` / `Shift+Tab`**: Navigate candidates; **`-` / `=` / `PageUp` / `PageDown`** flip pages.
  - **ExpressEditor Digits & Smart Punctuation**: Digits `0` or `> pageSize` (`7–9`) auto-commit `#1` + digit; `.` and `:` after digits (`3.14`, `12:30`) stay ASCII automatically; Chinese quotes (`“”` / `‘’`) auto-pair stateful open/close.

### Built-in Slash & Rich-UI Commands
Type `/` (or `=` for instant math) to invoke rich WebView tools:
- `/calc 2^10 + sqrt(144)` (or `=100 km to mi`) — Safe scientific calculator, hex/binary converter, and unit card
- `/bqb [tag]` — Visual 8-tile grid sticker gallery with one-click `wl-copy` Wayland image clipboard support
- `/color #4f46e5` — Live HEX / RGB / HSL swatch converter
- `/sys` & `/time` — Real-time Linux CPU/RAM telemetry card and Unix/ISO timestamp generator
- `/schema`, `/ui`, `/plugins` — Interactive schema switcher, UI scale (`88%` / `100%` / `112%`), and hot-reload dashboard

---

## Verified Performance & Memory Footprint

Benchmarked on Linux Wayland (`Hyprland`, AMD Radeon integrated GPU via `llama.cpp` Vulkan backend + `Qwen3-0.6B` `Q4_K_M`):

| Metric / Subsystem | Verified Measurement | Architectural Mechanism |
| :--- | :--- | :--- |
| **Phase 0 Sync Latency** | **`< 1 ms`** (`0.25–0.8 ms` p50) | In-memory span cache + SQLite `mmap` K-Best Viterbi (`K=4`) DAG; zero GPU dispatches |
| **Fast-Typing GPU Load** | **`0 %` GPU** (`< 220 ms` IKI) | `220 ms` `AbortSignal` pause-debounce cancels before hitting `qwen-pinyin.sock` |
| **Phase 1 Warm Neural Inference** | **`~177 ms`** | `Qwen3-0.6B` (`Q4_K_M`) Vulkan iGPU hybrid lexicon-constrained decoding |
| **Hibernated Idle GPU VRAM / GTT** | **`0 – 2 MB`** | Automatic `maybe_hibernate_idle()` unload after `120 s` idle (`{"op":"sleep"}`) + proactive `warmup` |
| **Hibernated Daemon System RSS** | **`~24 MB`** (`~468 MB` warm) | Weights & KV cache freed cleanly on sleep; socket listener stays instant |
| **Wayland `wayland_v2` Cursor Probe** | **`< 0.5 ms`** (cached `bottomY`) | Dedicated `wl_event_queue` + `1×1` transparent `zwp_input_popup_surface_v2` probe |
| **Plugin Hot-Reload Turnaround** | **`~100 ms`** | `fs.watch` debounce + cache-busted Bun native TypeScript ESM loader |

---

## Quick Start

### 1. Install Dependencies & Build Lexicon Dictionaries
```bash
# Install monorepo TypeScript workspace dependencies
bun install

# Compile SQLite pinyin/jianpin/fuzzy lexicon & shape auxiliary tables
bun run build:dicts
```

### 2. Build Native C++ Components (`daemon`, `fcitx5-bridge`, `wayland-overlay`)
```bash
# Tier 3: Qwen3-0.6B llama.cpp Vulkan/CPU inference daemon
cmake -B daemon/build -S daemon -DCMAKE_BUILD_TYPE=Release
cmake --build daemon/build -j"$(nproc)"

# Tier 1: Fcitx5 thin Unix-socket addon + Wayland v2 cursor probe
cmake -B fcitx5-bridge/build -S fcitx5-bridge -DCMAKE_BUILD_TYPE=Release
cmake --build fcitx5-bridge/build -j"$(nproc)"

# Tier 4: Qt6 LayerShellQt frameless WebView candidate overlay
cmake -B wayland-overlay/build -S wayland-overlay -DCMAKE_BUILD_TYPE=Release
cmake --build wayland-overlay/build -j"$(nproc)"
```

### 3. Install User Services & Register Fcitx5 Addon
```bash
./scripts/install.sh
```
`scripts/install.sh` backs up your existing Fcitx5 profile, installs and starts the `systemd --user` services (`qwen-pinyin-daemon.service`, `nexime-core.service`, `nexime-overlay.service`), installs `libnexime.so`, and registers `nexime` in Fcitx5 cleanly.

### 4. Check Engine Status & Open Live Workbench
```bash
# Inspect all 4 tiers, socket health, active schema, and VRAM hibernation state
bun run cli status

# Or query the JSON diagnostics API directly
curl -s http://127.0.0.1:18990/api/status | jq
```
Open **`http://127.0.0.1:18990/playground`** in any browser to test schemas, inspect `RenderState` JSON, and preview custom HTML plugins in real time.

---

## Extending Nexime with `@nexime/sdk`

Writing a hot-reloadable plugin takes ~20 lines of strict TypeScript:

```ts
import { definePlugin } from "@nexime/sdk";

export default definePlugin({
  id: "hello_world",
  name: "Hello Nexime",
  translators: [
    {
      name: "hello_sync",
      mode: "sync",
      translate(ctx) {
        if (ctx.rawInput !== "/hi") return [];
        return [
          {
            id: "hi_1",
            text: "你好，千韵 Nexime！✨",
            comment: "Plugin",
            badges: [{ text: "SDK", tone: "accent" }],
            score: 220,
            source: "hello_world",
          },
        ];
      },
    },
  ],
});
```

Save to `~/.config/nexime/plugins/hello_world.ts` and type `/hi` immediately!

Explore full-featured examples in [`examples/plugins/`](examples/plugins/):
- [`examples/plugins/github_shortcode.ts`](examples/plugins/github_shortcode.ts) — Inline `:rocket` / `/gh` processor, segmentor, sync translator, and interactive Conventional Commit card.
- [`examples/plugins/translate_async.ts`](examples/plugins/translate_async.ts) — `AbortSignal`-aware async bilingual `/tr` translator with offline dictionary + LibreTranslate / OpenAI-compatible API support.

---

## Documentation Index

- **[docs/PLUGIN_SDK.md](docs/PLUGIN_SDK.md)** — Complete `@nexime/sdk` TypeScript interface reference, 2-phase execution rules, and interactive HTML widget guide.
- **[PROTOCOL.md](PROTOCOL.md)** — Wire protocols for `nexime.sock`, `qwen-pinyin.sock` (`predict` / `warmup` / `sleep`), `composeGen`, `consumedSyllables`, `wayland_v2` cursor probing, and `NEXIME:` `LayerShellQt` geometry sync.
- **[CONTRIBUTING.md](CONTRIBUTING.md)** — Build instructions, headless test suites, and architectural invariants.
- **[README.zh-CN.md](README.zh-CN.md)** — 完整简体中文文档。

---

## License

Released under the MIT License.
