## Summary

<!-- Briefly describe what this PR changes and why. -->

## Touched Components

- [ ] `packages/sdk` / `packages/core` (TypeScript pipeline, PluginHost, settings API)
- [ ] `panel-ui` (Candidate overlay, `/playground`, or shared `settings.html`)
- [ ] `daemon` (Shared C++20 `llama.cpp` engine & SQLite lexicon)
- [ ] `fcitx5-bridge` / `wayland-overlay` (Linux Wayland frontend)
- [ ] `desktop/windows/` (Windows 10/11 TSF & Named Pipe server)
- [ ] `android/` (Android Compose IME & NDK JNI)
- [ ] `docs/` / `PROTOCOL.md` / `scripts/`

## Checklist

- [ ] Individual modified/added source files stay `<= 1,200` lines and modular.
- [ ] Phase-0 keystroke path remains synchronous (`< 2 ms`) with zero blocking network/LLM I/O.
- [ ] No hardcoded personal paths (`/home/<user>`), server hostnames, API keys, or binary model/corpus artifacts committed.
- [ ] Relevant test suites (`bun test packages/core`, CTest, or `./gradlew testDebugUnitTest --no-daemon`) pass locally.
