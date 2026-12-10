# Contributing to NexIME (`千韵`)

Thank you for your interest in contributing to **NexIME (`千韵`)**! Whether you are tuning Shuangpin/shape schemas, building cross-platform `@nexime/sdk` plugins, optimizing `llama.cpp` Vulkan/KleidiAI kernels, or improving the Linux Wayland, Windows TSF, and Android frontends, this guide covers how to build, test, and submit clean changes.

> [!IMPORTANT]
> **Work in Progress (开发中) Contribution Expectations**
>
> NexIME (`千韵`) is currently in **active early-stage development (Alpha / Early Preview)**. Internal IPC schemas, `.nexplugin.js` capabilities, `Qwen3-0.6B` v3 model artifacts, and UI layouts are evolving rapidly:
> - For bug fixes, schema/dictionary improvements, documentation, or standalone plugins, feel free to open a Pull Request directly.
> - Before starting a large cross-platform architectural change or wire-protocol redesign, please open an Issue first so maintainers can align on design and avoid merge conflicts.

---

## 1. Repository Layout

```text
nexime/
├── fcitx5-bridge/       # Linux Tier 1: C++20 Fcitx5 thin addon + Wayland v2 popup cursor probe
├── packages/
│   ├── sdk/             # @nexime/sdk — Zero-dependency TypeScript interfaces, settings & test vectors
│   └── core/            # Linux Tier 2: Bun/TS async pipeline, SQLite DAG, PluginHost, HTTP/WS server
├── daemon/              # Shared C++20 Core: llama.cpp Qwen3-0.6B worker, lexicon DB & auto-hibernate
├── wayland-overlay/     # Linux Tier 4: Qt6 LayerShellQt + QWebEngineView frameless Wayland overlay
├── panel-ui/            # Shared UI: TypeScript + CSS bundle for /panel, /playground & settings.html
├── windows/             # Windows 10/11: TSF DLLs (tsf/), Named Pipe server & D2D UI (server/), engine/
├── android/             # Android IME: Jetpack Compose + NDK KleidiAI JNI (service/, settings/, ui/,
│                        #              engine/, data/, voice/, plugin/)
├── examples/plugins/    # Reference hot-reloadable & portable @nexime/sdk plugins
├── docs/                # Plugin SDK, Android architecture & training pipeline documentation
├── scripts/             # nexime-cli, dictionary builders, systemd installers & training scripts
└── PROTOCOL.md          # Authoritative IPC & wire-protocol specification
```

---

## 2. Development Prerequisites

- **Runtime & Package Manager**: [Bun](https://bun.sh/) `>= 1.2`
- **C++ Toolchain**: CMake `>= 3.20`, Ninja or Make, GCC `>= 12` or Clang `>= 16` (C++17 / C++20)
- **Linux Desktop Headers**:
  - `fcitx5-bridge`: `Fcitx5Core`, `Fcitx5Module` (`wayland`, `waylandim`), `wayland-client`, `wayland-protocols`, `nlohmann_json`
  - `wayland-overlay`: `Qt6Widgets`, `Qt6WebEngineWidgets`, `LayerShellQt` (`layer-shell-qt`)
  - `daemon`: `Vulkan` headers & loader (`libvulkan-dev` / `vulkan-icd-loader`), `SQLite3`, `nlohmann_json`
- **Windows Cross-Compile (Optional)**: `mingw-w64` UCRT (`x86_64-w64-mingw32-g++` and `i686-w64-mingw32-g++`)
- **Android (Optional)**: JDK 17+, Android SDK (`compileSdk 35`), Android NDK (`arm64-v8a` / `x86_64`)

---

## 3. Resource-Friendly Build Discipline (`cgroup v2`)

To prevent parallel C++/Rust/Gradle/NDK builds from starving desktop compositors or triggering OOM kills, **wrap heavy compilation commands in `systemd-run --user --scope`** capped at **80% host CPU** and **80% physical RAM** (on a 16-thread host: `CPUQuota=1280%` and `-j 12`; scale `CPUQuota=<nproc*80>%` and `-j <floor(nproc*0.8)>` for your machine):

```bash
# Frontend UI Bundle (panel + playground + shared settings.html)
systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% bun run build:ui

# Desktop C++ Components
cmake -B desktop/linux/daemon/cpp/build -S desktop/linux/daemon/cpp -DCMAKE_BUILD_TYPE=Release
systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% cmake --build desktop/linux/daemon/cpp/build -j 12

# Android Gradle + NDK (always pass --no-daemon --max-workers=12 so worker JVMs release RAM immediately)
cd android && systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% \
  ./gradlew testDebugUnitTest --no-daemon --max-workers=12
```

---

## 4. Fast Local Development & Cross-Platform Plugin Workflow

You do **not** need to overwrite `/usr/lib/fcitx5/libnexime.so` or restart Fcitx5 on every edit:

1. **Install Workspace Dependencies & Build UI**:
   ```bash
   bun install
   systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% bun run build:ui
   ```
2. **Run Core + Interactive Browser Workbench & Shared Settings**:
   ```bash
   bun run start
   # Live workbench: http://127.0.0.1:18990/playground
   # Shared settings & Plugin Center: http://127.0.0.1:18990/settings
   ```
3. **Develop & Bundle Cross-Platform Plugins (`@nexime/sdk`)**:
   - **Live Linux Hot-Reload**: Drop `.ts` plugins into `~/.config/nexime/plugins/` (or set `NEXIME_USER_PLUGINS_DIR`). File saves hot-reload in `~100 ms`.
   - **Portable `.nexplugin.js` Bundling**: Bundle any TypeScript plugin into a zero-import portable IIFE artifact that runs across Linux (Bun), Windows (`NeximeEngine`), and Android (`QuickJsPluginBridge` / WebView):
     ```bash
     bun run cli plugin bundle examples/plugins/github_shortcode.ts -o dist/github_shortcode.nexplugin.js
     bun run cli plugin list
     ```

---

## 5. Verification & Test Suites

Before opening a pull request, run the verification suites for all layers you touched:

### TypeScript Core, SDK & CLI (`packages/core`, `packages/sdk`, `desktop/linux/nexime-cli.ts`)
```bash
bun run typecheck
bun test packages/core
```

### Linux Native C++ (`daemon`, `fcitx5-bridge`, `wayland-overlay`)
```bash
cmake -B desktop/linux/daemon/cpp/build -S desktop/linux/daemon/cpp -DCMAKE_BUILD_TYPE=Release
systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% cmake --build desktop/linux/daemon/cpp/build -j 12
ctest --test-dir desktop/linux/daemon/cpp/build --output-on-failure

cmake -B desktop/linux/fcitx5-bridge/build -S fcitx5-bridge -DCMAKE_BUILD_TYPE=Release
systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% cmake --build desktop/linux/fcitx5-bridge/build -j 12
python3 desktop/linux/fcitx5-bridge/test_mock_bridge.py
```

### Windows Portable Engine Unit Tests (Runs Natively on Linux)
```bash
cmake -S desktop/windows -B desktop/windows/build-linux -G Ninja \
  -DCMAKE_BUILD_TYPE=Release -DNEXIME_BUILD_SERVER=OFF -DNEXIME_BUILD_TSF=OFF \
  -DNEXIME_WITH_LLAMA=OFF -DNEXIME_BUILD_TESTS=ON
systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% cmake --build desktop/windows/build-linux -j 12
ctest --test-dir desktop/windows/build-linux --output-on-failure
```

### Android JVM Unit & Golden Parity Tests (`android/`)
```bash
cd android
systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% \
  ./gradlew testDebugUnitTest --no-daemon --max-workers=12
```

---

## 6. Code Modularity & Architectural Invariants

Please preserve these invariants across all contributions:

1. **Modular File-Size Discipline (`<= 1,200` Lines per File)**:
   - Keep individual source files (`*.ts`, `*.cpp`, `*.hpp`, `*.kt`, `*.py`) **at or below `1,200` lines**.
   - Prefer focused, cohesive modules (such as `packages/core/src/pipeline/*`, `desktop/windows/engine/*`, and `android/.../{service,settings,ui,engine,data,voice,plugin}/`) rather than monolithic god-files.
2. **Strict `< 2 ms` Phase 0 Budget**:
   `handleKeyEvent` on `nexime.sock` / Named Pipe / Android UI thread MUST return synchronously in `< 2 ms` (`< 1 ms` typical). Never perform network I/O, unindexed SQLite scans, subprocess spawns, or LLM queries in Phase 0.
3. **Cancellation & `composeGen` Discipline**:
   Every async translator or filter MUST respect `ctx.signal` (`AbortSignal` / `cancel_epoch`). Never mutate session state after an `await` without verifying `!ctx.signal.aborted` and matching `session.composeGen`.
4. **Zero Focus Stealing**:
   `wayland-overlay` MUST retain `LayerShellQt::Window::KeyboardInteractivityNone` and `Qt::WindowDoesNotAcceptFocus`, and Windows `CandidateWindow` MUST use `WS_EX_NOACTIVATE`.
5. **Idle Resource Discipline**:
   Fast typing (`< 220 ms` between keys) must trigger zero GPU dispatches, and native `Qwen3-0.6B` engines must remain capable of unloading VRAM/RSS cleanly when idle or hidden.
6. **Privacy, Portable Paths & Clean Git History**:
   - Never commit hardcoded personal usernames, home directories (`/home/<user>`), SSH hostnames, private chat IDs/titles, or API keys; resolve paths dynamically via `$XDG_*`, `%LOCALAPPDATA%`, `Context.filesDir`, or `Path(__file__).resolve()`.
   - Never commit binary model weights (`*.gguf`, `*.safetensors`, `*.pt`, `*.dat`), compiled SQLite dictionaries (`*.sqlite*`), or raw training corpora (`*.jsonl.gz`, `*.tsv.gz`, `*.parquet`).
   - All core composition and neural prediction MUST run **100% locally offline** by default; cloud LLM features must always remain strictly opt-in.
7. **Wire Contract Sync**:
   If you add or modify any socket, Named Pipe, WebSocket, or `@nexime/sdk` field, update [PROTOCOL.md](PROTOCOL.md) and [docs/PLUGIN_SDK.md](docs/PLUGIN_SDK.md) in the same pull request.

---

## 7. Pull Request Style & Conventions

- Use **Conventional Commits** (`feat(core): ...`, `fix(android): ...`, `feat(windows): ...`, `perf(daemon): ...`, `docs: ...`).
- Keep TypeScript `strict: true` clean—avoid `any`; prefer explicit types from `@nexime/sdk`.
- Include unit or headless simulation tests (`packages/core/test/`, `desktop/windows/tests/`, `core/native/test_units.cpp`, or `android/app/src/test/`) for bug fixes, Shuangpin table changes, or protocol updates.
