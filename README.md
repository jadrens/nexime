<div align="center">
  <!-- Logo placeholder: <img src="assets/logo.svg" alt="NexIME (千韵) Logo" width="108" height="108" /> -->

  <h1>NexIME (<code>千韵</code>)</h1>

  <p>
    <strong>Next-Generation Cross-Platform Async Neural &amp; Rich-UI Input Method Engine</strong><br/>
    <em>Sub-millisecond Viterbi/DAG lexical composition · Pause-triggered local Qwen3-0.6B v3 context &amp; typo prediction · Write-once TypeScript Plugin SDK · Shared Multi-Platform Settings UI</em>
  </p>

  <p>
    <img src="https://img.shields.io/badge/Status-Work%20in%20Progress%20%2F%20Alpha%20(%E5%BC%80%E5%8F%91%E4%B8%AD)-f59e0b?style=flat-square" alt="Status: Work in Progress / Alpha" />
    <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPLv3-3b82f6?style=flat-square" alt="License: GPL-3.0" /></a>
    <img src="https://img.shields.io/badge/Platforms-Linux%20Wayland%20%C2%B7%20Windows%20TSF%20%C2%B7%20Android-4f46e5?style=flat-square" alt="Platforms: Linux Wayland · Windows TSF · Android" />
    <img src="https://img.shields.io/badge/Engine-C%2B%2B20%20llama.cpp%20%2B%20Qwen3--0.6B-06b6d4?style=flat-square" alt="Engine: C++20 llama.cpp + Qwen3-0.6B" />
    <a href="https://huggingface.co/jadrens/nexime-qwen3-0.6b-pinyin"><img src="https://img.shields.io/badge/Hugging%20Face-GGUF%20models-ffd21e?style=flat-square" alt="Hugging Face: GGUF models" /></a>
  </p>

  <p>
    <strong>English</strong> · <a href="README.zh-CN.md">简体中文</a> · <a href="docs/PLUGIN_SDK.md">Plugin SDK</a> · <a href="windows/README.md">Windows TSF</a> · <a href="docs/ANDROID_ARCHITECTURE.md">Android Architecture</a> · <a href="PROTOCOL.md">Wire Protocol</a> · <a href="CONTRIBUTING.md">Contributing</a>
  </p>
</div>

> [!IMPORTANT]
> **Active Early Development Notice (Work in Progress / Early Preview · 项目正在活跃开发中)**
>
> **NexIME (`千韵`)** is currently under active early-stage development (**Alpha / Early Preview**). Core engine APIs, cross-platform plugin schemas (`.nexplugin.js`), local `Qwen3-0.6B` v3 model weights, and configuration file formats are evolving rapidly and may introduce breaking changes or rough edges. Testing, bug reports, issues, and pull requests are warmly welcome!

---

## Overview & Key Highlights

**NexIME (`千韵`)** is an extensible, privacy-first, Rime-inspired **two-phase asynchronous input method engine** engineered across **Linux Wayland**, **Windows 10/11**, and **Android**:

- **Zero-Jank Two-Phase Composition**: Phase 0 delivers `< 1 ms` K-Best Viterbi / DAG lexical candidates synchronously on every keystroke with **zero GPU load** during rapid typing. When you pause for `220 ms`, Phase 1 streams context-conditioned sentence predictions and typo corrections from a local fine-tuned **`Qwen3-0.6B`** engine—or cancels instantaneously via `AbortSignal` / `cancel_epoch` + `composeGen` if you keep typing.
- **5% Desktop vs. 20% Mobile Typo-Tolerant `Qwen3-0.6B` v3 Models + Experimental `chiboard` Mode**:
  - Dedicated v3 model variants calibrated specifically for physical desktop keyboards (**5% adjacency typo tolerance**, `Q4_K_M` / `Q8_0`) and mobile touch keyboards (**20% fat-finger typo tolerance**, `Q4_K_M` / `Q5_K_M`).
  - Supports **6 classic phonetic schemas** (`microsoft`, `xiaohe`, `moqi`, `ziranma`, `sogou`, `quanpin`) plus an experimental **`chiboard` (`全拼整句`)** whole-sentence continuous Pinyin-to-Hanzi decoding track.
- **Auto-Hibernating On-Device Neural Engine (`0 MB` Idle VRAM)**: Powered by C++20 `llama.cpp` (Vulkan / AVX2 on Desktop, ARM64 `armv8.2-a+dotprod+fp16` + KleidiAI on Android), the inference worker proactively wakes on multi-syllable `warmup` hints and automatically unloads weights & KV cache down to **`0–2 MB`** VRAM on idle or keyboard hide.
- **Native Multi-Platform Frontends**:
  - **Linux Wayland (`fcitx5-bridge` + `packages/core` + `wayland-overlay` + `daemon`)**: Sub-millisecond `zwp_input_popup_surface_v2` (`wayland_v2`) cursor probe paired with a focus-preserving Qt6 `LayerShellQt` frameless WebView overlay and automatic Fcitx5 ClassicUI fallback.
  - **Windows 10/11 (`windows/`)**: Zero-dependency static-UCRT TSF Text Input Processor (`NeximeTSF.dll` x64 + `NeximeTSF32.dll` WOW64), AppContainer-aware dual Named Pipe server (`NeximeServer.exe`), Direct2D/DirectWrite candidate window, and embedded settings server.
  - **Android (`android/`)**: Modular Jetpack Compose keyboard + JNI/NDK `libnexime_jni.so` sharing the exact same C++20 `daemon/src/` inference & SQLite lexicon core (`service/`, `settings/`, `ui/`, `engine/`, `data/`, `voice/`, `plugin/`).
- **Write-Once Cross-Platform Plugin SDK (`@nexime/sdk`) & Shared Settings Window**:
  - Author plugins in TypeScript (`definePlugin`) with `100 ms` live hot-reload on Linux, or bundle into zero-import portable **`.nexplugin.js`** artifacts (`bun run cli plugin bundle`) running identically across Linux (Bun), Windows (`NeximeEngine`), and Android (QuickJS JNI / WebView).
  - Unified multi-platform Settings & Plugin Center (`panel-ui/dist/settings.html`) shared across Linux `/settings`, Windows local settings HTTP host, and Android WebView settings bindings.

---

## Multi-Platform System Architecture

```mermaid
flowchart TB
    subgraph Clients["Native Platform Frontends"]
        LinuxApp["Linux Wayland / XWayland Apps (Fcitx5)"]
        WinApp["Windows 10/11 Win32 / UWP / WOW64 Apps (TSF)"]
        AndroidApp["Android Apps (Jetpack Compose IME)"]
    end

    subgraph LinuxStack["Linux Desktop 4-Tier Stack"]
        Bridge["fcitx5-bridge (C++20 Socket Addon + wayland_v2 Probe)"]
        Core["packages/core (Bun/TS Pipeline + SQLite DAG + PluginHost)"]
        Overlay["wayland-overlay + panel-ui (LayerShellQt + /playground + /settings)"]
    end

    subgraph WinStack["Windows 10/11 Stack (windows/)"]
        TSF["NeximeTSF.dll / NeximeTSF32.dll (COM TSF TIP)"]
        WinSrv["NeximeServer.exe (Named Pipes + Direct2D UI + Settings Host)"]
    end

    subgraph AndroidStack["Android Stack (android/)"]
        ComposeIME["NeximeInputMethodService (service/ · ui/ · settings/ · voice/)"]
        QuickJS["PortablePluginStore + QuickJsPluginBridge (.nexplugin.js)"]
    end

    subgraph SharedCore["Shared C++20 Neural & Lexicon Core (daemon/src/)"]
        LexDB["SQLite Lexicon + Shape Aux + Typo Graph (< 1ms Phase 0)"]
        Qwen["llama.cpp Qwen3-0.6B v3 (5% Desktop / 20% Mobile + Auto-Sleep)"]
    end

    LinuxApp <--> Bridge
    Bridge <-->|"nexime.sock"| Core
    Core <-->|"WS RenderState"| Overlay
    Core <-->|"qwen-pinyin.sock"| Qwen
    Core <--> LexDB

    WinApp <--> TSF
    TSF <-->|"Named Pipes (cmd + evt)"| WinSrv
    WinSrv <--> Qwen
    WinSrv <--> LexDB

    AndroidApp <--> ComposeIME
    ComposeIME <--> QuickJS
    ComposeIME <-->|"JNI libnexime_jni.so (KleidiAI)"| Qwen
    ComposeIME <--> LexDB
```

---

## Repository Directory Map

```text
nexime/
├── fcitx5-bridge/       # Linux Tier 1: C++20 Fcitx5 addon + Wayland v2 cursor probe
├── packages/
│   ├── sdk/             # @nexime/sdk — Cross-platform plugin interfaces, settings schema & golden vectors
│   └── core/            # Linux Tier 2: Bun/TS async pipeline, SQLite lexicon, PluginHost & HTTP/WS server
├── daemon/              # Shared C++20 Core: llama.cpp Qwen3-0.6B predictor, lexicon DB & auto-hibernate daemon
├── wayland-overlay/     # Linux Tier 4: Qt6 LayerShellQt frameless non-focus-stealing WebView overlay
├── panel-ui/            # Shared Frontend: Candidate panel, /playground workbench & shared settings.html
├── windows/             # Windows 10/11: TSF DLLs (tsf/), Named Pipe daemon & D2D UI (server/), C++ engine (engine/)
├── android/             # Android IME: Jetpack Compose + NDK KleidiAI JNI (modular service/, settings/, ui/,
│                        #              engine/, data/, voice/, plugin/)
├── examples/plugins/    # Reference @nexime/sdk TypeScript plugins
├── scripts/             # nexime-cli (status/doctor/plugin bundler), dict builders & Qwen3 v1–v3 training scripts
├── docs/                # Plugin SDK guide, Android architecture & training pipeline deep-dives
└── PROTOCOL.md          # Authoritative IPC, socket & WebSocket wire-protocol specification
```

---

## Supported Schemas & Rime Parity

NexIME provides out-of-the-box parity with Rime power-user workflows across **6 phonetic schemas** plus **experimental `chiboard` whole-sentence mode**—switchable live via **`F4`**, **`Ctrl+` `**, **`/schema`**, or the shared **`/settings`** window:

| Schema ID | Name | Key Layout & Special Rules | Shape Auxiliary Codes (`[` or `` ` ``) |
| :--- | :--- | :--- | :--- |
| `microsoft` | **Microsoft Shuangpin** (`微软双拼`) | Default schema; `; = ing` (smartly distinguishes Shuangpin final vs `；` punctuation), `y = ü/uai`, `o`-led zero initials | Wubi 86 (`五笔`) + Moqi / Flypy fallback |
| `xiaohe` | **Xiaohe Shuangpin** (`小鹤双拼`) | Double-letter zero initials (`aa`, `ah`, `ai`, `an`, `ao`, `ee`, `ei`, `en`, `er`, `oo`, `ou`), `v = ü/ui` | Flypy (`鹤形`) |
| `moqi` | **Moqi Shuangpin** (`墨奇双拼`) | Flypy phonetic layout paired with Moqi radical/stroke auxiliary disambiguation | Moqi (`墨奇音形`) |
| `ziranma` | **Ziranma Shuangpin** (`自然码`) | Classic Ziranma finals (`y = ing/uai`, `v = ü/ui`, `o`/double-letter zero initials) | Ziranma (`自然码辅码`) |
| `sogou` | **Sogou Shuangpin** (`搜狗双拼`) | `; = ing`, `y = ü/uai`, `v = ui`, `o`-led zero initials | Wubi / Flypy |
| `quanpin` | **Standard Quanpin** (`全拼`) | Dynamic programming syllable segmentation, Jianpin (`jttqzh` → `今天天气真好`), fuzzy pinyin (`z/zh`, `an/ang`), adjacency typo graph | Wubi / Flypy |
| `chiboard` *(Experimental)* | **Chiboard Whole-Sentence** (`全拼整句`) | Continuous unsegmented full-Pinyin keystream decoded end-to-end with `Qwen3-0.6B` v3 (`chiboard_5pct` / `chiboard_20pct`) | Prefix & context-aware |

### Rime-Grade Editing, Disambiguation & Context Features
- **Progressive Partial Selection (`分步选词` / `consumedSyllables`)**: Select a 1- or 2-character prefix candidate mid-sentence; NexIME commits the prefix immediately, slices the remaining syllables cleanly via `Segment.spans`, feeds the committed prefix into `Qwen3-0.6B` context, and automatically learns the **complete composed phrase** into `user_dict.sqlite`.
- **Shape Auxiliary Code Filtering (`[` / `` ` ``)** & **U/V Modes**: Append `[` or `` ` `` followed by 1–2 shape strokes/radicals at any word length (e.g. `nihao[wq`) to pinpoint exact homophones without paging, or use radical component lookup (`u`-mode) and quick math/date (`v`-mode / `=`).
- **96–128 Character Context Tracking**: Fuses client `SurroundingText` / `InputConnection` with a UTF-8 rolling commit buffer so cross-clause context stays coherent even inside terminals (`kitty`, `foot`, `alacritty`, Windows Terminal) that omit surrounding text.
- **Optional Cloud LLM Escalation (`Alt+Return` / Next-Word Suggestion)**: **100% offline by default**; when explicitly configured by the user with an OpenAI-compatible endpoint, supports on-demand `Alt+Return` escalation and opt-in context continuation.

---

## Verified Performance & Memory Footprint

Benchmarked on Linux Wayland (`Hyprland`, AMD Radeon iGPU via `llama.cpp` Vulkan backend + `Qwen3-0.6B` `Q4_K_M`):

| Metric / Subsystem | Verified Measurement | Architectural Mechanism |
| :--- | :--- | :--- |
| **Phase 0 Sync Latency** | **`< 1 ms`** (`0.25–0.8 ms` p50) | In-memory span cache + SQLite `mmap` K-Best Viterbi (`K=4`) DAG; zero GPU dispatches |
| **Fast-Typing GPU Load** | **`0 %` GPU** (`< 220 ms` IKI) | `220 ms` `AbortSignal` pause-debounce cancels before hitting `qwen-pinyin.sock` |
| **Phase 1 Warm Neural Inference** | **`~35–75 ms`** (Mobile KleidiAI KV-reuse) / **`~177 ms`** (Desktop Vulkan) | `Qwen3-0.6B` (`Q4_K_M`) KV-prefix cache + lexicon-constrained hybrid decoding |
| **Hibernated Idle GPU VRAM / GTT** | **`0 – 2 MB`** | Automatic `maybe_hibernate_idle()` unload after `120 s` idle (`90 s` / hide on Android) + proactive `warmup` |
| **Hibernated Daemon System RSS** | **`~24 MB`** (`~468 MB` warm) | Weights & KV cache freed cleanly on sleep; socket listener stays instant |
| **Wayland `wayland_v2` Cursor Probe** | **`< 0.5 ms`** (cached `bottomY`) | Dedicated `wl_event_queue` + `1×1` transparent `zwp_input_popup_surface_v2` probe |
| **Plugin Hot-Reload Turnaround** | **`~100 ms`** | `fs.watch` debounce + cache-busted Bun native TypeScript ESM loader |

---

## Quick Start

> [!TIP]
> To keep desktop workstations responsive during compilation, run native C++, Gradle/NDK, and frontend builds inside a `systemd-run --user --scope` cgroup v2 cap (e.g., `CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% -j 12` on a 16-thread host; adjust proportionally to `$(nproc)`).

### Linux Wayland (Fcitx5)

```bash
# 1. Install workspace dependencies, build UI bundle (panel + playground + settings), and compile dictionaries
bun install
systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% bun run build:ui
bun run build:dicts

# 2. Build Native C++ tiers (daemon, fcitx5-bridge, wayland-overlay)
cmake -B daemon/build -S daemon -DCMAKE_BUILD_TYPE=Release
systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% cmake --build daemon/build -j 12

cmake -B fcitx5-bridge/build -S fcitx5-bridge -DCMAKE_BUILD_TYPE=Release
systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% cmake --build fcitx5-bridge/build -j 12

cmake -B wayland-overlay/build -S wayland-overlay -DCMAKE_BUILD_TYPE=Release
systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% cmake --build wayland-overlay/build -j 12

# 3. Install user systemd services & register Fcitx5 addon
./scripts/install.sh

# 4. Inspect live status, open shared Settings (/settings), or launch Browser Workbench (/playground)
bun run cli status
bun run cli settings
```

### Windows 10/11 (TSF)

Cross-compile zero-dependency x64 + WOW64 TSF binaries from Linux (see [windows/README.md](windows/README.md) for PowerShell `install.ps1` steps):

```bash
./windows/scripts/build-windows.sh
```

### Android (Jetpack Compose + NDK KleidiAI)

See [docs/ANDROID_ARCHITECTURE.md](docs/ANDROID_ARCHITECTURE.md) for NDK setup and GGUF model provisioning:

```bash
cd android
systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% \
  ./gradlew assembleDebug --no-daemon --max-workers=12
```

---

### Android voice input

**We recommend adding your own speech API credentials in NexIME Settings → Clipboard & Voice.** `exapi.jadren.cn` is for testing only, with no availability or quota guarantee. Do not rely on it for routine dictation.

Choose **Bring your own service (自备服务)**, select a provider, and save its credentials. This enables it in place of the NexIME test service. The connection test sends synthetic silence, not microphone audio, and may use quota.

These quotas are estimates and may vary by account, region, or date. Check each provider’s console before use. “Streaming” describes the provider’s API. NexIME uses the Google V1 REST endpoint after release (no live results); the other eight integrations use streaming APIs. For Mandarin in Cartesia, use the default `ink-preview` model.

| Provider | Free quota | Streaming | Notes | Setup |
| --- | --- | --- | --- | --- |
| iFlytek | 500 requests/day | ✓ | Official test quota | [Official docs](https://www.xfyun.cn/doc/asr/voicedictation/API.html): App ID, API Key, API Secret |
| Cloudflare Workers AI | About 12 min/day | ✓ | Deepgram Nova-3 | [Official docs](https://developers.cloudflare.com/ai-gateway/usage/websockets-api/realtime-api/#speech-to-text-stt): account ID, AI Gateway name, API token |
| Tencent Cloud ASR | 5 hr/month | ✓ | Available in mainland China | [Official docs](https://cloud.tencent.com/document/product/1093/48982): App ID, Secret ID, Secret Key |
| Azure Speech | 5 hr/month | ✓ | Multilingual | [Official docs](https://learn.microsoft.com/azure/ai-services/speech-service/): resource key and region |
| Cartesia | Up to 111 min/month | ✓ | Check the target language | [Official docs](https://docs.cartesia.ai/api-reference/stt/websocket): API key |
| Google Cloud STT | 60 min/month | ✓ | V1 API | [Official docs](https://cloud.google.com/speech-to-text/docs/reference/rest/v1/speech/recognize): enable Speech-to-Text and create an API key |
| Deepgram | $200 initial credit | ✓ | One-time credit | [Official docs](https://developers.deepgram.com/reference/speech-to-text/listen-streaming): API key |
| AssemblyAI | $50 initial credit | ✓ | One-time credit | [Official docs](https://www.assemblyai.com/docs/api-reference/streaming-api/universal-streaming): API key |
| Speechmatics | $100 initial credit | ✓ | One-time credit | [Official docs](https://docs.speechmatics.com/api-ref/realtime-transcription-websocket): API key |

## Download Local AI Models

The [NexIME model repository on Hugging Face](https://huggingface.co/jadrens/nexime-qwen3-0.6b-pinyin) hosts seven GGUF files under CC BY-NC-SA 4.0. For manual setup, download the [four-scheme desktop Q4_K_M model](https://huggingface.co/jadrens/nexime-qwen3-0.6b-pinyin/resolve/main/qwen3-0.6b-v3-4scheme-5pct-q4_k_m.gguf) or the [Chiboard desktop Q4_K_M model](https://huggingface.co/jadrens/nexime-qwen3-0.6b-pinyin/resolve/main/qwen3-0.6b-v3-chiboard-5pct-q4_k_m.gguf). See the model card for daemon usage and other quantizations.

## Write-Once Cross-Platform Plugins (`@nexime/sdk`)

Write a plugin once in strict TypeScript using `definePlugin`, declare optional cross-platform `settings` fields (automatically rendered inside the shared Settings UI across Linux, Windows, and Android), and either drop `.ts` directly into `~/.config/nexime/plugins/` or bundle it into a zero-import `.nexplugin.js` artifact:

```ts
import { definePlugin } from "@nexime/sdk";

export default definePlugin({
  id: "hello_world",
  name: "Hello NexIME",
  version: "0.1.0",
  platforms: ["linux", "windows", "android"],
  triggers: ["/hi"],
  settings: [
    { key: "greeting", label: "Custom Greeting", type: "string", default: "你好，千韵 NexIME！✨" },
  ],
  translators: [
    {
      name: "hello_sync",
      mode: "sync",
      translate(ctx) {
        if (ctx.rawInput !== "/hi") return [];
        const text = String(ctx.pluginSettings?.greeting || "你好，千韵 NexIME！✨");
        return [{ id: "hi_1", text, comment: "Plugin", score: 220, source: "hello_world" }];
      },
    },
  ],
});
```

Bundle into a portable `.nexplugin.js` for Windows & Android (or single-file distribution):

```bash
bun run cli plugin bundle ~/.config/nexime/plugins/hello_world.ts -o dist/hello_world.nexplugin.js
```

Explore full reference plugins in [`examples/plugins/`](examples/plugins/):
- [`examples/plugins/github_shortcode.ts`](examples/plugins/github_shortcode.ts) — Inline `:rocket` / `/gh` processor, segmentor, sync translator, and Conventional Commit card.
- [`examples/plugins/translate_async.ts`](examples/plugins/translate_async.ts) — `AbortSignal`-aware async `/tr` translator with offline dictionary + LibreTranslate / OpenAI-compatible API support.

---

## Documentation Index

- **[docs/PLUGIN_SDK.md](docs/PLUGIN_SDK.md)** — `@nexime/sdk` TypeScript API, plugin settings schema, `.nexplugin.js` bundler, and HTML widget guide.
- **[windows/README.md](windows/README.md)** — Windows 10/11 TSF architecture, Named Pipe security DACL, MinGW-w64 cross-compilation, and installer usage.
- **[docs/ANDROID_ARCHITECTURE.md](docs/ANDROID_ARCHITECTURE.md)** — Android Compose + NDK KleidiAI architecture, modular package layout, and memory hibernation lifecycle.
- **[PROTOCOL.md](PROTOCOL.md)** — Wire protocols for `nexime.sock`, `qwen-pinyin.sock`, `composeGen`, `consumedSyllables`, and `wayland_v2` cursor probing.
- **[CONTRIBUTING.md](CONTRIBUTING.md)** — Modular file-size rules (`<= 1,200` lines), cgroup v2 build commands, test suites, and contribution workflow.
- **[SECURITY.md](SECURITY.md)** — Privacy guarantees and vulnerability disclosure policy.
- **[README.zh-CN.md](README.zh-CN.md)** — 完整简体中文文档。

---

## License

Released under the [GNU General Public License v3](LICENSE) (GPL-3.0-or-later).
