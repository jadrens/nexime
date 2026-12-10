# NexIME Android Architecture (`android/`)

> [!NOTE]
> **Work in Progress (开发中)**: NexIME (`千韵`) Android IME is in active early development. Module boundaries, JNI bridges, and `Qwen3-0.6B` v3 mobile weights (`20%` fat-finger typo tolerance) are under active iteration.

This document specifies the architecture, modular package structure, code-sharing matrix, native JNI lifecycle, and mobile power/thermal budget for the **NexIME Android IME (`dev.nexime.ime`)**.

NexIME is engineered so Desktop Linux (`fcitx5-bridge` + `@nexime/core` + `qwen-pinyin-daemon` + `nexime-overlay`), Windows 10/11 (`desktop/windows/`), and Android (`NeximeInputMethodService` + Jetpack Compose + NDK `libnexime_jni.so` + QuickJS/WebView) share the **same C++20 inference & SQLite lexicon core, Shuangpin spelling algebra, shared `settings.html` UI, and `@nexime/sdk` `.nexplugin.js` plugin contract**.

### Modular Kotlin Package Layout (`dev.nexime.ime`)
To maintain strict file-size modularity (`<= 1,200` lines per file), the Android Kotlin layer is organized into focused subpackages:
- `service/` — InputConnection lifecycle, key dispatch, candidate pipeline, partial commit/undo, voice & clipboard coordination
- `settings/` — Compose & shared WebView (`assets/ui/settings.html`) settings screens, live keyboard preview, and Plugin Center
- `ui/` — Jetpack Compose `keyboard/` (26-key, T9, numeric, dual-row), `candidate/` strips, `panels/` (clipboard, symbols, handwriting/stroke, LaTeX, toolbox), and `theme/`
- `engine/` — Phase-0 SQLite lexicon & sentence decoder, Wubi/stroke, U-mode radical chaizi, V-mode calculator/date, phonetic autocorrect, and next-word prediction
- `data/` — User learning dictionary, clipboard history & smart entity extraction, quick phrases, external dictionary importers, and asset installer
- `voice/` — Android SpeechRecognizer & custom streaming/HTTP ASR controllers
- `plugin/` — `PortablePluginStore` & `QuickJsEvaluatorsAndMath` for `.nexplugin.js` bundles

---

## 1. End-to-End Mobile System Architecture

```
┌──────────────────────────────────────────────────────────────────────────────┐
│                        Target Android App (EditText)                         │
│   getTextBeforeCursor(96, 0) ◄─── InputConnection ───► setComposingText()    │
│                                                        ("ni hk" / "bz j;")   │
└──────────────────────────────────────▲───────────────────────────────────────┘
                                       │
┌──────────────────────────────────────┴───────────────────────────────────────┐
│                 NeximeInputMethodService (Kotlin + Compose)                  │
│                                                                              │
│  ┌──────────────────────────────┐   ┌─────────────────────────────────────┐  │
│  │ Jetpack Compose Touch UI     │   │ ShuangpinDecoder.kt                 │  │
│  │ • #202226 Single-Row Pill Bar│   │ • microsoft / sogou / xiaohe / moqi │  │
│  │ • #2f65f5 Active #1 Pill     │   │   / ziranma / quanpin               │  │
│  │ • Source Tint (Indigo/Green) │   │ • `;` ing disambiguation            │  │
│  │ • 26-Key + `;` Dual-Legend   │   │ • `[` / `` ` `` aux filter & spans  │  │
│  └──────────────▲───────────────┘   └──────────────────┬──────────────────┘  │
│                 │                                      │                     │
│  ┌──────────────┴───────────────┐   ┌──────────────────▼──────────────────┐  │
│  │ QuickJsPluginBridge.kt       │   │ 2-Phase Hybrid Translation Pipeline │  │
│  │ • QuickJS JNI / WebView      │   │ • Phase 0 (<2ms): SQLite + Builtins │  │
│  │ • Runs @nexime/sdk .js/.ts   │   │ • Phase 1 (220ms debounce):         │  │
│  │ • /calc /time /color /schema │   │   NativeEngineBridge (Coroutines)   │  │
│  │ • FileProvider Sticker Clip  │   │ • Progressive Partial Commit        │  │
│  └──────────────────────────────┘   └──────────────────┬──────────────────┘  │
└────────────────────────────────────────────────────────┼─────────────────────┘
                                                         │ JNI (libnexime_jni.so)
┌────────────────────────────────────────────────────────▼─────────────────────┐
│             Shared C++20 Inference Core (`core/native/` via NDK)              │
│                                                                              │
│  • nexime_jni.cpp (UTF-16 <-> UTF-8, atomic cancel_epoch, JNI lifecycle)     │
│  • llama_engine.cpp (`qwen_pinyin::LlamaPinyinEngine`, KV prefix reuse)      │
│  • lexicon_db.cpp (`rime_base_words.sqlite`, `typo_graph.json` DP recall)    │
│  • pinyin_segment.cpp (UTF-8 96-char context tail, fuzzy canonicalizer)      │
│  • llama.cpp (ARM64 `armv8.2-a+dotprod+fp16` + KleidiAI + optional Vulkan)   │
└──────────────────────────────────────────────────────────────────────────────┘
```

---

## 2. Cross-Platform Code & Asset Sharing Matrix

| Subsystem | Desktop Linux (`x86_64` / Wayland) | Android (`arm64-v8a` / `x86_64`) | Reuse Ratio & Parity Mechanism |
| :--- | :--- | :--- | :--- |
| **C++ Neural & Lexicon Core** | `core/native/{llama_engine,lexicon_db,pinyin_segment}.cpp` | Linked directly in `android/app/src/main/cpp/CMakeLists.txt` | **100% shared C++20 source** (`android_bionic_compat.h` maps `malloc_trim(0)` to Bionic `mallopt(M_PURGE, 0)` with zero diffs to `core/native`). |
| **Qwen3-0.6B Model Weights** | `qwen3_pinyin_0.6b_q4_k_m.gguf` / `iq4_xs.gguf` | Identical GGUF file (`noCompress += "gguf"` for zero-copy `mmap`) | **100% binary identical** (~380 MB `Q4_K_M` or ~310 MB `IQ4_XS`). |
| **Lexicon & Typo Graph** | `rime_base_words.sqlite` + `single_chars.json` + `typo_graph.json` | Identical SQLite & JSON files under `filesDir/models/` | **100% binary identical**; queried in Phase 0 (`AndroidPhaseZeroLexicon`) and Phase 1 (`qwen_pinyin::LexiconDB`). |
| **Shuangpin Algebra & `spans`** | `packages/core/src/schemas.ts` | `ShuangpinDecoder.kt` | **100% behavioral parity**, verified in CI against 44+12 golden vectors in `packages/sdk/test-vectors/shuangpin_vectors.json`. |
| **`@nexime/sdk` Plugins** | Bun native TypeScript loader (`PluginHost`) | `QuickJsPluginBridge.kt` (QuickJS JNI + headless `WebView` fallback) | **Shared `.ts` -> `.js` ESM/IIFE bundles** (`bun build --target=browser`), plus `ClipboardManager` + `FileProvider` sticker copying. |
| **Frontend IME Integration** | `fcitx5-bridge` (`libnexime.so`) + `nexime-overlay` (Layer-Shell) | `NeximeInputMethodService` + Jetpack Compose Candidate Bar & 26-Key Touch UI | Platform-native UI following identical design tokens (`#202226` pill bar, `#2f65f5` active pill, source background tints, `ni hk` inline preedit, 96-char context). |

---

## 3. Core Android Subsystem Details

### 3.1 Shuangpin Decoding & Golden Vector Parity (`ShuangpinDecoder.kt`)
`ShuangpinDecoder.kt` mirrors `packages/core/src/schemas.ts` across all 6 built-in schemas (`microsoft`, `xiaohe`, `moqi`, `ziranma`, `sogou`, `quanpin`):
- **Semicolon `ing` Disambiguation (`shouldConsumeSemicolonAsShuangpin`)**: In Microsoft and Sogou Shuangpin, `;` is consumed as the `ing` final (`bzj;` -> `bei'jing`, `yij;xplmwjle` -> `yi'jing'xun'lian'wan'le`) **only** when the current syllable tail has odd length and ends in a Mandarin initial capable of taking `-ing` (`b, p, m, d, t, n, l, j, q, x, y`). Otherwise (even syllable boundary or empty buffer), `;` commits Chinese punctuation `；`.
- **Schema-Specific `ü` / `ve` Rules**:
  - `microsoft`: `jy/qy/xy/yy` -> `ju/qu/xu/yu`; `jv` -> `jue` (`v = [ui, ve, ue]`); `ly` -> `lv`; `lt` / `lv` -> `lve`.
  - `sogou`: Both `jy` and `jv` -> `ju`; `jt` -> `jue` (`v = [ui]`); `ly` -> `lv`; `lt` -> `lve`.
  - `xiaohe` / `moqi` / `ziranma`: `jv` -> `ju`; `jt` -> `jue`; `lv` -> `lv`; `lt` -> `lve`.
- **Syllable Span Tracking (`SyllableSpan`) & Progressive Partial Commit**: Every decoded syllable records exact `[rawStart, rawEnd)` offsets in `rawInput` (including apostrophes and `[` / `` ` `` Wubi/Moqi auxiliary suffixes). When a user taps a prefix candidate (`cand.consumedSyllables < spans.size`, e.g., selecting `"已经"` while typing `yij;xplmwjle`), `NeximeInputMethodService` commits `"已经"` via `InputConnection.commitText`, appends it to `partialPrefixText` (for 96-char neural context continuity), slices `rawInput` at `spans[consumed].rawStart`, and immediately re-runs translation on `xplmwjle`.

### 3.2 Two-Phase Hybrid Latency & 220ms Pause-Debounce (`NativeEngineBridge.kt`)
Mobile touch typing bursts reach 6–10 keys/sec. Running a 0.6B Transformer on every keydown would saturate big cores, drain battery, and stall UI frames. Nexime solves this identically on Desktop and Android:
1. **Phase 0 (< 2ms Synchronous)**: On every keystroke, `NeximeInputMethodService` updates inline underlined preedit (`ic.setComposingText(expanded.inlinePreedit, 1)`) and queries `AndroidPhaseZeroLexicon` (`rime_base_words.sqlite`) on the UI thread in under 1.5ms.
2. **220ms Pause-Debounce + Cooperative Beam Cancellation**:
   - `NativeEngineBridge.schedulePrediction()` cancels the previous Kotlin Coroutine `Job` (`Dispatchers.Default`) and increments an atomic `cancel_epoch` in `nexime_jni.cpp` (`nativeCancelCurrent`).
   - If a C++ `LlamaPinyinEngine::predict()` call is already in flight, `PredictOptions::should_cancel` observes the bumped `cancel_epoch` between beam steps and aborts within `< 5ms`.
   - Only after the user pauses for `220ms` (and only when `syllables.size >= 2` in Shuangpin mode and no `[` / `` ` `` auxiliary code is active) does `nativePredict` run Qwen3-0.6B beam search + batched lexicon reranking.
   - Because `LlamaPinyinEngine::eval_prompt_with_kv_reuse()` caches the KV prefix of the 96-character `surroundingCtx` (`<ctx>...<py>`), incremental predictions only evaluate the newly typed `<py:...>` syllable tokens (~6–12 tokens), completing in **35–75ms** on modern Snapdragon 8 Gen 2/3 or Dimensity 9300/9400 ARM64 cores!

### 3.3 NDK Compilation: ARM64 KleidiAI, NEON DotProd & Optional Vulkan
`android/app/src/main/cpp/CMakeLists.txt` configures `llama.cpp` specifically for mobile silicon:
- **CPU Microkernels (Default — Zero Driver Overhead)**:
  - Compiles `arm64-v8a` with `-march=armv8.2-a+dotprod+fp16` and `GGML_CPU_KLEIDIAI=ON`, unlocking ARM KleidiAI `sdot` / `i8mm` quantized matmul kernels for `Q4_K_M` and `IQ4_XS` GGUF tensors.
  - Forces `GGML_OPENMP=OFF` so `ggml` uses its lightweight POSIX threadpool (`n_threads = 3` pinned to prime/performance cores) instead of OpenMP busy-wait spinlocks that cause thermal throttling on Android big.LITTLE schedulers.
- **Optional Vulkan GPU Offload (`-DNEXIME_ENABLE_VULKAN=ON`)**:
  - Links Android's `libvulkan.so` (`minSdk 28` guarantees Vulkan 1.1+) for Adreno / Mali GPU acceleration when users opt into high-throughput sentence prediction in `SettingsActivity`.

### 3.4 Mobile Battery, RAM & Thermal Lifecycle
An Android IME process stays resident for hours, so holding ~350 MB of resident GGUF/KV pages while hidden would cause Android's `lmkd` (Low Memory Killer Daemon) to kill foreground apps or the IME itself. Nexime enforces a strict 3-tier memory lifecycle:
1. **Cold Boot (`lazy_load = true`)**: When `NeximeInputMethodService.onCreate()` runs at boot or input switch, `LlamaPinyinEngine::init()` loads only lightweight metadata (`sleeping_ = true`, `< 8 MB` RSS). Phase-0 SQLite candidates are immediately available in `< 2ms`.
2. **Pre-Warm on Multi-Syllable Composition**: When the user starts typing a multi-syllable phrase (`expectedChars >= 2`), `triggerWarmupIfNeeded()` asynchronously wakes `LlamaPinyinEngine::wakeup()`, `mmap`-loading the uncompressed GGUF weights from disk/APK page cache.
3. **Immediate Hibernation on Keyboard Hide & Memory Trim**:
   - `NeximeInputMethodService.onFinishInputView()` immediately calls `engineBridge.hibernate("onFinishInputView")`.
   - `NeximeInputMethodService.onTrimMemory(level)` calls `engineBridge.hibernate()` on `TRIM_MEMORY_UI_HIDDEN`, `TRIM_MEMORY_RUNNING_LOW`, and `TRIM_MEMORY_BACKGROUND`.
   - Inside C++, `LlamaPinyinEngine::sleep_now()` frees `llama_context` KV buffers, releases `llama_model`, drops SQLite page caches, and invokes `mallopt(M_PURGE, 0)` (via `android_bionic_compat.h`) so Scudo returns dirty heap pages to the Linux kernel immediately.
   - As a backup safety net, `idle_sleep_sec = 90` hibernates the model automatically even if an app holds the soft keyboard open while the user reads.

### 3.5 `@nexime/sdk` Plugin Portability (`QuickJsPluginBridge.kt`)
Desktop plugins in `packages/core/src/plugins/*.ts` (`calc.ts`, `stickers.ts`, `widgets.ts`, `schema_cmd.ts`, `kaomoji.ts`) target the pure TypeScript `@nexime/sdk` interface (`definePlugin`). On Android:
- Build-time bundling (`bun build packages/core/src/plugins/*.ts --outdir android/app/src/main/assets/plugins --target=browser`) strips TypeScript types into zero-dependency `.js` bundles.
- `QuickJsPluginBridge` loads `assets/plugins/*.js` into an embedded QuickJS runtime (`QuickJsReflectiveEvaluator`, `< 1.5 MB` RAM) or falls back cleanly to a sandboxed offscreen `WebView` (`HeadlessWebViewJsEvaluator` with network/file access disabled).
- Rich attachments (`RichAttachment` color swatches, cards, and `/bqb` stickers) map directly to Compose pills/drawers, and `CandidateActionType.COPY_IMAGE` exports sticker URIs to Android's `ClipboardManager` via `androidx.core.content.FileProvider` (`res/xml/file_paths.xml`).

---

## 4. Building & Running Verification

### 4.1 Cross-Platform Golden Shuangpin Vector Suite
Run the Android JVM JUnit suite to verify 100% keystroke decoding parity against `packages/sdk/test-vectors/shuangpin_vectors.json`:

```bash
cd android
systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% \
  ./gradlew testDebugUnitTest --no-daemon --max-workers=12
```

### 4.2 Provisioning Shared Qwen3 & SQLite Assets onto an Android Device
Download the [four-scheme Q4_K_M GGUF](https://huggingface.co/jadrens/nexime-qwen3-0.6b-pinyin/resolve/main/qwen3-0.6b-v3-4scheme-10pct-q4_k_m.gguf) from [Hugging Face](https://huggingface.co/jadrens/nexime-qwen3-0.6b-pinyin) for manual provisioning. Save it as `qwen3_pinyin_0.6b_q4_k_m.gguf` at the path used below, then push it and the lexicon assets to the app's sandboxed `files/models/` directory:

```bash
adb shell run-as dev.nexime.ime mkdir -p files/models
adb push ~/.local/share/qwen-pinyin/qwen3_pinyin_0.6b_q4_k_m.gguf /data/local/tmp/
adb push ~/.local/share/qwen-pinyin/rime_base_words.sqlite /data/local/tmp/
adb push ~/.local/share/qwen-pinyin/typo_graph.json /data/local/tmp/
adb shell run-as dev.nexime.ime cp /data/local/tmp/qwen3_pinyin_0.6b_q4_k_m.gguf files/models/
adb shell run-as dev.nexime.ime cp /data/local/tmp/rime_base_words.sqlite files/models/
adb shell run-as dev.nexime.ime cp /data/local/tmp/typo_graph.json files/models/
```
