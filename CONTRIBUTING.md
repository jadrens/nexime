# Contributing to Nexime (`千韵`)

Thank you for your interest in contributing to **Nexime (`千韵`)**! Whether you are tuning Shuangpin/shape schemas, building `@nexime/sdk` plugins, optimizing `llama.cpp` Vulkan kernels, or improving Wayland/Android frontends, this guide covers everything you need to build, test, and submit clean changes.

---

## 1. Repository Layout

```text
nexime/
├── fcitx5-bridge/       # Tier 1: C++20 Fcitx5 thin addon + Wayland v2 popup cursor probe
├── packages/
│   ├── sdk/             # @nexime/sdk — Zero-dependency TypeScript interfaces & definePlugin()
│   └── core/            # Tier 2: Bun/TS 4-stage async pipeline, SQLite DAG, PluginHost, HTTP/WS server
├── daemon/              # Tier 3: C++17 llama.cpp Qwen3-0.6B Vulkan/CPU worker with auto-hibernate
├── wayland-overlay/     # Tier 4: C++17 Qt6 LayerShellQt + QWebEngineView frameless Wayland overlay
├── panel-ui/            # Tier 4: TypeScript + CSS bundle for /panel and /playground workbench
├── android/             # Mobile: Kotlin InputMethodService + Android NDK C++ engine submodule
├── examples/plugins/    # Reference hot-reloadable @nexime/sdk plugins
├── docs/                # Architecture & Plugin SDK documentation
├── scripts/             # Build, dictionary compilation, & systemd user service installers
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

---

## 3. Fast Local Development Loop

You do **not** need to overwrite `/usr/lib/fcitx5/libnexime.so` or restart Fcitx5 on every edit:

1. **Install Workspace Dependencies**:
   ```bash
   bun install
   ```
2. **Run Core + Interactive Browser Workbench**:
   ```bash
   bun run start
   # Open http://127.0.0.1:18990/playground
   ```
   `/playground` connects over WebSocket (`?role=playground`) using an isolated `"playground"` InputContext, letting you inspect Phase 0 / Phase 1 latency, `RenderState` JSON, Shuangpin spans, and Rich HTML cards live in your browser.
3. **Develop Plugins with Instant Hot-Reload**:
   Place `.ts` plugins in `~/.config/nexime/plugins/` (or point `NEXIME_USER_PLUGINS_DIR` to a scratch folder). Every file save triggers a `100ms` debounced hot-reload and live re-render.

---

## 4. Verification & Test Suites

Before opening a pull request, verify all layers you touched:

### TypeScript Core & SDK (`packages/core`, `packages/sdk`)
```bash
bun test packages/core
```

### Fcitx5 Thin Bridge (`fcitx5-bridge`)
```bash
cmake -B fcitx5-bridge/build -S fcitx5-bridge -DCMAKE_BUILD_TYPE=Release
cmake --build fcitx5-bridge/build -j"$(nproc)"
python3 fcitx5-bridge/test_mock_bridge.py
```

### Wayland Layer-Shell Overlay (`wayland-overlay`)
```bash
cmake -B wayland-overlay/build -S wayland-overlay -DCMAKE_BUILD_TYPE=Release
cmake --build wayland-overlay/build -j"$(nproc)"
./wayland-overlay/build/nexime-overlay --self-test
```

### Neural Worker Daemon (`daemon`)
```bash
cmake -B daemon/build -S daemon -DCMAKE_BUILD_TYPE=Release
cmake --build daemon/build -j"$(nproc)"
ctest --test-dir daemon/build --output-on-failure
```

---

## 5. Core Architectural Invariants

Please preserve these invariants across all contributions:

1. **Strict `< 2ms` Phase 0 Budget**:
   `handleKeyEvent` on Connection A (`nexime.sock`) MUST return synchronously in `< 2ms` (`< 1ms` typical). Never perform network calls, unindexed SQLite scans, subprocess spawns, or LLM queries in Phase 0.
2. **Cancellation & `composeGen` Discipline**:
   Every async translator or filter MUST respect `ctx.signal` (`AbortSignal`). Never mutate session state after an `await` without verifying `!ctx.signal.aborted` and matching `session.composeGen`.
3. **Zero Focus Stealing on Wayland**:
   `wayland-overlay` MUST retain `LayerShellQt::Window::KeyboardInteractivityNone` and `Qt::WindowDoesNotAcceptFocus`. Interactive elements in `panel-ui` must handle pointer selection without stealing keyboard focus from the client window.
4. **Idle Resource Discipline**:
   Fast typing (`< 220ms` between keys) must trigger zero GPU dispatches, and `daemon` must remain capable of unloading VRAM/GTT buffers to `0–2 MB` when idle (`sleep` / `--idle-sleep-sec`).
5. **Portable Paths & Privacy**:
   - Never commit hardcoded personal home directories or machine-specific paths; always resolve via `$XDG_RUNTIME_DIR`, `$XDG_CONFIG_HOME`, `$XDG_DATA_HOME`, or `$HOME` fallbacks.
   - All core composition and neural prediction run **100% locally** by default; optional cloud LLM escalation (`Alt+Return`) or remote plugin endpoints must always be explicitly opt-in.
6. **Wire Contract Sync**:
   If you add or modify any socket/WebSocket/SDK field, update [PROTOCOL.md](PROTOCOL.md) and [docs/PLUGIN_SDK.md](docs/PLUGIN_SDK.md) in the same commit.

---

## 6. Pull Request Style & Conventions

- Use **Conventional Commits** (`feat(core): ...`, `fix(bridge): ...`, `perf(daemon): ...`, `docs: ...`).
- Keep TypeScript `strict: true` clean—avoid `any`; prefer explicit types from `@nexime/sdk`.
- Include unit or headless simulation tests (`packages/core/test/` or C++ harnesses) for every bug fix, Shuangpin table adjustment, or protocol change.
