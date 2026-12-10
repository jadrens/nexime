# Nexime (千韵输入法) — Windows 10/11 Client

Native Windows 10/11 Text Services Framework (TSF) IME client for **Nexime (千韵输入法)**, combining sub-millisecond Phase-0 SQLite/DAG decoding with optional local Phase-1 **Qwen3-0.6B** neural sentence refinement (`llama.cpp` AVX2), a hardware-accelerated Direct2D/DirectWrite candidate overlay, and zero third-party runtime DLL dependencies.

---

## Architecture

```text
┌─────────────────────────────────────────────────────────────────────────┐
│ Target Application Process (Win32 / UWP / AppContainer / Edge / WOW64)  │
│                                                                         │
│   NeximeTSF.dll (x64) / NeximeTSF32.dll (x86 WOW64)                     │
│   • In-process COM TSF Text Input Processor (ITfTextInputProcessorEx)   │
│   • Intercepts keys via ITfKeyEventSink, tracks caret & surrounding ctx │
│   • Edits inline composition & commits via ITfEditSession               │
│   • Static-linked UCRT only — exports only 4 standard COM entry points  │
└───────────────┬─────────────────────────────────────────▲───────────────┘
                │                                         │
   Sync RPC     │ \\.\pipe\nexime-tsf-cmd-<SessionId>     │ \\.\pipe\nexime-tsf-evt-<SessionId>
   (key/reset)  │ (NDJSON + AppContainer `AC` & `AU` DACL)│ (Async AI updates & mouse commits)
                ▼                                         │
┌─────────────────────────────────────────────────────────────────────────┐
│ NeximeServer.exe (Per-Session Background Daemon, x64)                   │
│                                                                         │
│  ┌───────────────────────────────────────────────────────────────────┐  │
│  │ NeximeEngine                                                      │  │
│  │  • Phase-0 (< 1 ms): 6-schema Shuangpin/Quanpin expander,         │  │
│  │    SQLite lexicon + DAG Viterbi decoder + UserDict learning       │  │
│  │  • Phase-1 (Async): Embedded llama.cpp Qwen3-0.6B (CPU AVX2,      │  │
│  │    220 ms debounce, 120 s idle auto-sleep)                        │  │
│  └───────────────────────────────────────────────────────────────────┘  │
│  ┌──────────────────────────────┐  ┌─────────────────────────────────┐  │
│  │ CandidateWindow              │  │ TrayIcon & Message Loop         │  │
│  │ • Direct2D / DirectWrite     │  │ • System tray badge (中 / En)   │  │
│  │ • Per-Monitor DPI Aware v2   │  │ • Schema / Theme / Scale / AI   │  │
│  │ • Horizontal / Vertical UI   │  │   controls & CLI diagnostics    │  │
│  └──────────────────────────────┘  └─────────────────────────────────┘  │
└─────────────────────────────────────────────────────────────────────────┘
```

### IPC Security & Compatibility
- **Dual Named Pipes** per Windows logon session (`ProcessIdToSessionId`):
  - Command pipe: `\\.\pipe\nexime-tsf-cmd-<SessionId>` (low-latency request/reply for key events, reset, status, quit)
  - Event pipe: `\\.\pipe\nexime-tsf-evt-<SessionId>` (server-pushed async Qwen3 refinements and mouse-click commits)
- **AppContainer DACL**: Pipe security descriptor uses SDDL `D:(A;;GRGW;;;AU)(A;;GRGW;;;AC)(A;;GA;;;SY)(A;;GA;;;BA)` so sandboxed UWP apps, Microsoft Edge, Chrome, and Windows Terminal can communicate cleanly alongside classic Win32 and 32-bit WOW64 applications.
- **Zero External Runtime Dependencies**: All three binaries (`NeximeServer.exe`, `NeximeTSF.dll`, `NeximeTSF32.dll`) statically link C++/GCC/pthreads runtimes and depend solely on built-in Windows OS DLLs and UCRT (`api-ms-win-crt-*`).

---

## Supported Features & Shortcuts

### Input Schemas (6 Built-in)
| Schema ID | Name | Type | Notes |
| --- | --- | --- | --- |
| `microsoft` *(default)* | 微软双拼 | Shuangpin | Consumes `;` for `ing` |
| `xiaohe` | 小鹤双拼 | Shuangpin | Classic Xiaohe layout |
| `moqi` | 墨奇双拼 | Shuangpin | Xiaohe-compatible + aux hints |
| `ziranma` | 自然码双拼 | Shuangpin | Ziranma layout |
| `sogou` | 搜狗双拼 | Shuangpin | Consumes `;` for `ing` |
| `quanpin` | 全拼 | Quanpin | Full Pinyin segmentation |

### Keyboard Shortcuts

#### Mode & Schema Switching
- **`Shift` (tap ≤ 300 ms)**: Toggle Chinese (`中`) / English (`En`) mode. If composing when switching to English, commits the raw ASCII preedit.
- **`F4`** or **`Ctrl + \``**: Open or dismiss the `/schema` quick-switch menu (switch among all 6 schemas or toggle fuzzy/typo tolerance).

#### Composing & Navigation
- **`Space`**: Commit highlighted candidate.
- **`1`–`6`** *(up to `page_size`)*: Select candidate on current page.
- **`0`** or **digits `> page_size`** *(ExpressEditor)*: Auto-commit the entire current composition and append the pressed digit immediately.
- **`Enter`**: Commit raw Latin input as-is; **`Shift + Enter`** commits space-separated preedit syllables.
- **`Tab` / `Shift + Tab`** or **Arrow Keys**: Move candidate highlight forward / backward.
- **`PageUp` / `PageDown`** or **`-` / `=`**: Previous / next candidate page.
- **`[` or `` ` ``** *(while composing)*: Enter auxiliary code (辅助码) filter mode to narrow single-character candidates.
- **`'`**: Insert manual syllable separator.
- **`Backspace` / `Ctrl + H`**: Delete last character; **`Ctrl + Backspace` / `Ctrl + W`**: Delete previous syllable.
- **`Esc` / `Ctrl + U` / `Ctrl + G`**: Cancel composition.
- **`Shift + Delete` / `Ctrl + K`**: Delete the currently highlighted word from the personal user dictionary (`user_dict.sqlite`).

#### ExpressEditor, Punctuation & Progressive Partial Selection
- **Progressive Partial Selection**: Selecting a candidate that covers only a prefix of the typed syllables commits that prefix immediately, keeps the remaining syllables active for continuation, and learns the complete assembled phrase into `user_dict.sqlite` once finished.
- **Stateful Chinese Punctuation**: Automatically pairs curly quotes (`“”`, `‘’`) and maps Chinese punctuation (committing any active composition first).
- **Smart Numeric Passthrough**: Typing `.` or `:` immediately after digits (`0`–`9`) when idle passes through ASCII `.` / `:` (e.g., `3.14`, `12:30`).

#### Slash & Quick-Math Commands
Type `/` or `=` while idle in Chinese mode:
- **`=<expr>`** or **`/calc <expr>`**: Scientific calculator supporting `+ - * / ^ % ()`, `sqrt`, `sin`, `cos`, `tan`, `log`, `ln`, `abs`, `pi`, `e`, outputting clean decimal, full equation, hexadecimal (`0x...`), and binary (`0b...`).
- **`/time`** / **`/date`**: Insert local datetime, time (`HH:MM:SS`), Chinese date with weekday, ISO-8601 UTC, or Unix timestamp.
- **`/sys`**: Display live Windows RAM usage, CPU logical thread count, and active IME schema.
- **`/ui`**: Switch UI scale (`88%` / `100%` / `112%`), theme (`auto` / `light` / `dark`), and layout (`horizontal` / `vertical`).
- **`/ai`**: Inspect Qwen3-0.6B engine state (ready / sleeping / unavailable), toggle local AI refinement, or trigger immediate memory-releasing sleep.
- **`/schema`**: Open the schema and typo-tolerance selector.
- **`/help`** or bare **`/`**: Interactive command palette.

#### CLI Diagnostics (`NeximeServer.exe`)
```powershell
NeximeServer.exe --status
NeximeServer.exe --quit
NeximeServer.exe --simulate "bzj;{space}" --schema microsoft
NeximeServer.exe --simulate "=2^10+sqrt(144){enter}" --local
```

---

## Cross-Compilation on Linux

### Prerequisites
- `x86_64-w64-mingw32-gcc` / `g++` / `objdump` (MinGW-w64 UCRT 64-bit toolchain)
- `i686-w64-mingw32-gcc` / `g++` / `objdump` (MinGW-w64 UCRT 32-bit toolchain for WOW64 `NeximeTSF32.dll`)
- `cmake`, `ninja`, and `systemd-run` (for mandatory cgroup v2 build resource caps)

### Build Windows Binaries
Run the helper script from the repository root:

```bash
./desktop/windows/scripts/build-windows.sh
```

`build-windows.sh` automatically:
1. Enforces **cgroup v2** resource limits via `systemd-run --user --scope` (`CPUQuota = nproc × 80%`, `-j floor(nproc × 0.8)`, `MemoryHigh=75%`, `MemoryMax=80%`).
2. Cross-compiles `NeximeServer.exe` (x64, with embedded `llama.cpp` AVX2) and `NeximeTSF.dll` (x64) in `desktop/windows/build-win64`, plus `NeximeTSF32.dll` (x86 WOW64) in `desktop/windows/build-win32`.
3. Inspects every PE binary with `objdump -p` to guarantee zero forbidden runtime DLLs (`libstdc++`, `libgcc`, `libwinpthread`, `vcruntime`, `msvcp`) and exact COM exports (`DllCanUnloadNow`, `DllGetClassObject`, `DllRegisterServer`, `DllUnregisterServer`).
4. Stages all binaries and PowerShell scripts into `dist/windows/`.

#### Build Script Options
```text
--no-llama             Build NeximeServer.exe without embedded llama.cpp Qwen3 inference
--tsf-only             Only build NeximeTSF.dll (x64) and NeximeTSF32.dll (x86)
--clean                Remove existing build-win64 / build-win32 directories before building
--stage-data <dir>     Copy dictionary assets from <dir> into dist/windows/data
--out-dir <dir>        Override staging directory (default: dist/windows)
```

### Run Native Linux Unit Tests
The platform-independent engine (`schemas`, `user_dict`, `config`, `lexicon_phase0`, `pipeline`) can be verified natively on Linux:

```bash
cmake -S desktop/windows -B desktop/windows/build-linux -G Ninja \
  -DCMAKE_BUILD_TYPE=Release \
  -DNEXIME_BUILD_SERVER=OFF -DNEXIME_BUILD_TSF=OFF \
  -DNEXIME_WITH_LLAMA=OFF -DNEXIME_BUILD_TESTS=ON

systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% \
  cmake --build desktop/windows/build-linux -j 12

ctest --test-dir desktop/windows/build-linux --output-on-failure
```

*(Adjust `CPUQuota` to `$(nproc) * 80%` and `-j` to `floor($(nproc) * 0.8)` on hosts with a different thread count.)*

---

## Installation & Uninstallation on Windows 10/11

Copy the staged `dist/windows/` directory (optionally including a `data/` subfolder with dictionary/model files) to your Windows machine and run PowerShell **as Administrator**.

### Install
```powershell
Set-ExecutionPolicy -Scope Process Bypass
.\install.ps1
```

Optional parameters:
- `-InstallDir "C:\Program Files\Nexime"` — custom install location.
- `-DataSourceDir "D:\nexime-assets"` — custom folder containing `.sqlite`, `.json`, and `.gguf` assets (defaults to `.\data` beside `install.ps1`).
- `-SkipLaunch` — install and register without starting `NeximeServer.exe` immediately.

`install.ps1` stops any existing `NeximeServer.exe`, copies binaries to `C:\Program Files\Nexime`, copies data assets to `%LOCALAPPDATA%\Nexime\`, registers both `NeximeTSF.dll` (`System32\regsvr32.exe`) and `NeximeTSF32.dll` (`SysWOW64\regsvr32.exe`), enables the `zh-Hans-CN` TSF TIP profile (`0804:{7F4A9E21-5C18-4D72-A8B3-9E1D4C6F2A01}{7F4A9E21-5C18-4D72-A8B3-9E1D4C6F2A02}`), adds `NeximeServer` to `HKCU\Software\Microsoft\Windows\CurrentVersion\Run`, and launches the daemon. Press **`Win + Space`** to switch to **千韵输入法 (Nexime)**.

### Uninstall
```powershell
Set-ExecutionPolicy -Scope Process Bypass
.\uninstall.ps1
```

- Pass `-RemoveUserData` to also delete `%LOCALAPPDATA%\Nexime` and `%APPDATA%\Nexime` (preserved by default).
- Pass `-InstallDir "<path>"` if installed to a custom directory.
- If `explorer.exe` or another running process still holds a TSF DLL mapping, `uninstall.ps1` automatically schedules deletion on the next reboot via `MoveFileExW`.

---

## Data & Configuration Paths

### Local Data Directory: `%LOCALAPPDATA%\Nexime\`
*(Override via environment variable `NEXIME_DATA_DIR` or `data_dir` in `config.json`.)*

| File / Folder | Purpose |
| --- | --- |
| `rime_base_words.sqlite` | Core Chinese word lexicon database |
| `pinyin_lexicon.sqlite` | Extended lexicon / ACG / slang database |
| `single_chars.json` | Single-character table with auxiliary codes (辅助码) |
| `custom_phrases.json` | User-defined custom static phrases |
| `typo_graph.json` | Neighbor-key / fuzzy typo tolerance graph |
| `user_dict.sqlite` | Adaptive personal learning & frequency database (auto-created) |
| `models\qwen3-0.6b-pinyin-v2-q4_k_m.gguf` | Recommended local Qwen3-0.6B GGUF model for Phase-1 AI refinement (optional) |

For manual setup, download [Pinyin v2 Q4_K_M](https://file.koi.ci/d/cdn/qwen3-0.6b-pinyin-v2-q4_k_m.gguf) and save it under the data directory's `models` folder without renaming it. [Q5_K_M](https://file.koi.ci/d/cdn/qwen3-0.6b-pinyin-v2-q5_k_m.gguf) and [Q8_0](https://file.koi.ci/d/cdn/qwen3-0.6b-pinyin-v2-q8_0.gguf) are also supported.

### User Configuration: `%APPDATA%\Nexime\config.json`
*(Override directory via environment variable `NEXIME_CONFIG_DIR`.)*

```json
{
  "schema_id": "microsoft",
  "typo_tolerant": true,
  "ui_scale": 1.0,
  "theme": "auto",
  "layout": "horizontal",
  "page_size": 6,
  "ai_enabled": true,
  "ai_debounce_ms": 220,
  "ai_idle_sleep_sec": 120,
  "ai_threads": 3,
  "ai_gpu_layers": 0,
  "model_path": "",
  "data_dir": ""
}
```
