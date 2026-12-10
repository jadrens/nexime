# Agent Guidelines — Build & Resource Governance

## Mandatory cgroup v2 Resource Limits on All Builds

Whenever compiling or packaging **any** target in this repository or any sibling project (`cmake --build`, `ninja`, `make`, `cargo`, `./gradlew`, `clang++`, `glslc`, `bun build`), you **MUST** run the build inside a `cgroup v2` transient scope capping:

- **CPU utilization**: **80% of total host CPU capacity** (`CPUQuota = nproc * 80%`, e.g. `CPUQuota=1280%` and `-j 12` on a 16-thread host — never `CPUQuota=80%`, which equals 0.8 of a single core).
- **Memory usage**: **80% of total host physical RAM** (`MemoryMax=80%`, paired with `MemoryHigh=75%` for smooth page reclamation).

### Standard Build Commands (16-thread host example: `16 * 80% = 1280%`, `-j 12`)

If running on a host with a different core count `N` (check via `nproc` once), substitute `CPUQuota=<N*80>%` and `-j <floor(N*0.8)>`:

1. **Desktop C++ (`daemon`, `fcitx5-bridge`, `wayland-overlay`, `third_party/llama.cpp`)**:
   ```bash
   systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% cmake --build desktop/linux/daemon/cpp/build -j 12
   ```
2. **Android Gradle + NDK (`android/`)**:
   Always pass `--no-daemon --max-workers=12` so `GradleDaemon`, `KotlinCompileDaemon`, `R8`, and `CMake/Clang` stay inside the transient cgroup scope and release RAM immediately upon completion:
   ```bash
   systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% ./gradlew assembleRelease --no-daemon --max-workers=12
   ```
3. **Frontend / TypeScript Bundling (`panel-ui`, `@nexime/core`)**:
   ```bash
   systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% bun run build:ui
   ```

### Strict Rules
- Never invoke unconstrained `-j` /全核 builds outside a `CPUQuota` + `MemoryMax=80%` cgroup scope.
- Never launch multiple concurrent build scopes whose combined `CPUQuota` or `MemoryMax` exceeds `80%` of the host.
- If a sandboxed shell blocks `/run/user/$UID/bus` (`Failed to connect to user scope bus`), run the `systemd-run --user --scope ...` build command directly in the host user session rather than dropping the cgroup wrapper.
