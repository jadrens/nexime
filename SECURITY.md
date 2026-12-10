# Security & Privacy Policy

> [!NOTE]
> **NexIME (`千韵`)** is currently an **early-stage Work in Progress (Alpha)** open-source project. Security hardening is an ongoing priority across our Linux, Windows, and Android components.

## Privacy-First Architecture Guarantees

Because an Input Method Engine (IME) processes sensitive keystrokes, NexIME enforces strict local-by-default privacy boundaries:

1. **100% Offline Core Composition & Neural Inference**:
   - Phase-0 SQLite/DAG decoding and Phase-1 `Qwen3-0.6B` neural context/typo prediction execute **entirely on-device** (`llama.cpp` over local Unix domain sockets, Windows per-session Named Pipes, or in-process Android JNI).
   - Zero telemetry, analytics, keystroke logs, or user dictionary entries are transmitted over the network.
2. **Strict Opt-In Only for External Endpoints**:
   - Optional cloud LLM escalation (`Alt+Return`), cloud next-word continuation, online translation plugins (`/tr`), or custom HTTP ASR endpoints are **disabled by default** and only activate when a user explicitly configures an endpoint and API key.
   - URL validators reject embedded Basic-Auth credentials (`user:pass@...`) and enforce explicit timeouts and `AbortSignal` cancellation.
3. **Local IPC Isolation**:
   - **Linux**: `nexime.sock` and `qwen-pinyin.sock` reside inside user-owned `$XDG_RUNTIME_DIR` (`0700` user runtime directory), and the diagnostics/settings HTTP server binds strictly to loopback (`127.0.0.1`).
   - **Windows**: `NeximeServer.exe` creates per-session Named Pipes (`\\.\pipe\nexime-tsf-cmd-<SessionId>`) scoped with explicit SDDL DACLs (`SYSTEM`, `Administrators`, `Authenticated Users`, `AppContainer`) and binds its local settings server strictly to `127.0.0.1`.
   - **Android**: User dictionaries, clipboard history, and portable plugins are stored inside the app's private sandbox (`Context.filesDir`), with `android:allowBackup` rules excluding sensitive user tokens.

---

## Supported Versions

During the current **Alpha / Work in Progress** phase, security fixes are applied to the latest `main` branch:

| Version / Branch | Supported |
| :--- | :--- |
| `main` (Active WIP / Alpha) | Yes |
| Older commits / snapshots | No |

---

## Reporting a Vulnerability

Please **do not** open a public GitHub issue for exploitable security vulnerabilities (such as local privilege escalation via TSF/IPC, arbitrary code execution via crafted input/dictionary files, XSS/RCE in `wayland-overlay` or `settings.html`, or unintended network data exfiltration).

Instead, please report security issues privately via **GitHub Private Vulnerability Reporting** (`Security` tab → **Report a vulnerability** on the repository).

When reporting, please include:
- Affected component (`fcitx5-bridge`, `packages/core`, `daemon`, `wayland-overlay`, `desktop/windows/tsf`, `desktop/windows/server`, `android/`, or `panel-ui`)
- Operating system and version
- Minimal reproduction steps or proof-of-concept
- Potential impact assessment

We aim to acknowledge vulnerability reports within **72 hours** and coordinate a fix before public disclosure.
