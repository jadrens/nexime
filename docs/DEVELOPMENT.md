# NexIME (`千韵`) 开发者文档

本文档面向参与 NexIME 跨平台端侧 AI 输入法（Linux / Windows / Android）开发的工程师，涵盖仓库结构、架构设计、构建与测试流程、输入方案内核、模型权重分发与多语言国际化规范。

> 专题文档索引：
> - Android 详细架构：[ANDROID_ARCHITECTURE.md](./ANDROID_ARCHITECTURE.md)
> - 跨平台插件 SDK 与 `.nexplugin.js` 规范：[PLUGIN_SDK.md](./PLUGIN_SDK.md)
> - 通信协议（Unix Socket / WebSocket / HTTP）：[../PROTOCOL.md](../PROTOCOL.md)
> - 模型训练逐行说明：[train_v2_line_by_line.md](../models/docs/train_v2_line_by_line.md)

---

## 1. 仓库目录结构

```text
nexime/
├── packages/
│   ├── sdk/                # @nexime/sdk：跨端插件接口、Segment/Candidate/RenderState 类型定义
│   └── core/               # @nexime/core：Rime 风格 4 阶段异步输入内核（Bun / TypeScript）
├── daemon/                 # C++ llama.cpp 推理守护进程（Qwen3-0.6B 音字重排与整句解码）
├── panel-ui/               # 共用 WebView UI（候选浮层 panel.html、Playground、设置中心 settings.html）
├── fcitx5-bridge/          # Linux Fcitx5 C++ 桥接插件
├── wayland-overlay/        # Linux Wayland Layer-Shell 候选面板渲染进程
├── windows/                # Windows TSF 输入法客户端
├── android/                # Android Jetpack Compose IME + JNI/NDK llama.cpp + 离线词库引擎
├── models/                 # 本地量化权重与评估产物（v3 4scheme / chiboard）
├── scripts/                # 词库构建、OpenCC 表生成、模型训练脚本（train_v1/v2/v3）与 CLI
└── docs/                   # 架构、插件与开发文档
```

---

## 2. 系统总体架构

```mermaid
flowchart LR
    subgraph Clients["平台前端客户端"]
        Linux["Linux: fcitx5-bridge + wayland-overlay"]
        Win["Windows: TSF Client"]
        And["Android: Compose IME + JNI"]
    end

    subgraph Core["@nexime/core 输入内核 (Bun/TS)"]
        Seg["Segmentor<br/>schemas.ts"]
        Phase0["Phase 0 同步查表 (<5ms)<br/>SqliteLexicon / UserDict / Wubi"]
        Phase1["Phase 1 异步推理<br/>QwenDaemon / CloudLLM"]
        Rank["去重重排与繁简规范化<br/>candidate_ranking + chinese_script"]
        Plugin["PluginHost<br/>.nexplugin.js 热重载"]
    end

    subgraph Native["本地推理与词库存储"]
        Daemon["daemon (C++ llama.cpp)<br/>Qwen3-0.6B GGUF"]
        SQLite["rime_base_words.sqlite<br/>base_words / wubi_words / en_words"]
    end

    Linux <--> Core
    Win <--> Core
    Core <--> Daemon
    Core --> SQLite
    And --> SQLite
    And -->|"JNI 内嵌 llama.cpp"| Daemon
```

### 两阶段流水线设计（Rime-Style Async Pipeline）

1. **Phase 0（同步路径，预算 < 5 ms）**
   - 负责音节切分（`expandInputBySchema`）、SQLite 词库与用户自学习词频查询、五笔86查表以及同步插件执行，保证按键响应零卡顿。
2. **Phase 1（异步路径，可被新按键立即 `AbortSignal` 取消）**
   - 调用本地 `Qwen3-0.6B`（`daemon` 或 Android JNI）执行上下文重排与邻键容错解码，以及可选的云端/大模型续写。
   - **纯查表方案豁免**：`wubi86` / `wubi_pinyin` 在 Phase 0 直接完成本地查表，不唤醒本地大模型，保持零延迟与低功耗。

---

## 3. 开发环境准备

| 模块 | 依赖工具 | 说明 |
| :--- | :--- | :--- |
| `package/sdk`, `core/runtime`, `panel-ui` | **Bun >= 1.2** | TypeScript 运行时、打包器与测试框架 |
| `daemon`, `fcitx5-bridge` | **CMake >= 3.20**, **Ninja**, **GCC/Clang (C++20)**, `sqlite3` | 本地编译 C++ 守护进程与 Fcitx5 桥接 |
| `android` | **JDK 17+**, **Android SDK (API 35)**, **Android NDK**, **Gradle 9** | 需设置 `ANDROID_HOME`（如 `/home/dragonren/Android/Sdk`） |
| 词库/训练脚本 | **Python 3.10+** | 生成 SQLite 词库与 OpenCC 繁简表 |

首次拉取后在仓库根目录安装 JS/TS 依赖：

```bash
bun install
```

---

## 4. 常用开发与构建命令

### 4.1 Core 内核与单元测试

```bash
# 运行全部核心单元测试（含双拼向量、长句重排、五笔默认支持、插件与繁简规范化）
bun test core/runtime

# 类型与打包检查
bun run typecheck

# 启动桌面核心服务
bun run dev

# 环境自检
bun run doctor
```

### 4.2 共用设置中心与面板 UI (`panel-ui`)

修改 `desktop/panel-ui/src/` 后，构建单文件 HTML 并同步到 Android `assets`：

```bash
bun run build:ui
cp desktop/panel-ui/dist/settings.html android/app/src/main/assets/ui/settings.html
```

### 4.3 Android 工程编译与测试

> **注意**：在多核构建机上建议使用 cgroup v2 资源限额（如 `systemd-run --user --scope`）并传入 `--no-daemon --max-workers=12`。

```bash
cd android
ANDROID_HOME="$HOME/Android/Sdk" ./gradlew :app:compileDebugKotlin :app:compileDebugUnitTestKotlin --no-daemon --max-workers=12

# 构建 Debug APK
ANDROID_HOME="$HOME/Android/Sdk" ./gradlew :app:assembleDebug --no-daemon --max-workers=12

# 运行 JVM 单元测试
ANDROID_HOME="$HOME/Android/Sdk" ./gradlew :app:testDebugUnitTest --no-daemon --max-workers=12
```

#### Android Phase 0 逐键回放

CI 的 **Android Keystroke Replay** 使用 Robolectric、随 APK 提交的 SQLite / 单字 / 自定义短语词库和少量手写样例，覆盖全拼、微软双拼、九键、全拼错键和不完整拼音（含简拼）。只测本地同步词库、纠错和候选排序，不加载个人词库或模型，也不发起云端请求。

- **逐键 Top-1 / Top-5**：每次击键后，比较候选与该键组对应的目标汉字前缀；例如 `ni hao → 你好` 中，`n`、`ni` 对应「你」，`nih` 起对应「你好」。键组间的空格是标注，不作为击键。
- **首候选跳变率**：每条样例内相邻两键首候选文本不同（含有候选与无候选切换）的比例，不跨样例统计。
- **p95 延迟**：预热后同步解码、查词和排序的逐键耗时，取 nearest-rank 第 95 百分位；不含词库加载、日志或 UI。

每组 Top-1 / Top-5 下降或跳变率上升超过 **5 个百分点**均失败；p95 超过 **基线的 3 倍与基线 + 50 ms 两者中的较大值**也失败，以容纳 CI 主机波动。CI 输出汇总并上传含逐键结果的测试报告。

修改样例或确认引擎变化后，可在 `android/` 重新生成基线，审核 JSON 差异，再不带该环境变量运行测试：

```bash
cpus=$(nproc)
NEXIME_REPLAY_BASELINE_OUT="$PWD/app/src/test/resources/phase-zero-replay-baseline.json" \
  systemd-run --user --scope -p "CPUQuota=$((cpus * 80))%" -p MemoryHigh=75% -p MemoryMax=80% \
  ./gradlew --no-daemon --max-workers="$((cpus * 8 / 10))" --rerun-tasks \
  testDebugUnitTest --tests dev.nexime.ime.PhaseZeroSentenceReplayTest
```

参考 [CyIME 的逐键计时回放](https://github.com/Cyletix/CyIME/blob/608b73fd/tools/ime_lab/t9_replay.py)，本测试独立实现。

### 4.4 C++ 推理守护进程 (`daemon`)

```bash
cmake -S desktop/linux/daemon/cpp -B desktop/linux/daemon/cpp/build -G Ninja -DCMAKE_BUILD_TYPE=Release
cmake --build desktop/linux/daemon/cpp/build -j 12
```

### 4.5 发布 Android 版本（Cutting a release）

1. 更新 `android/app/build.gradle.kts` 中未捆绑模型的 `versionCode` 和 `versionName`，并确认 `android/app/src/main/assets/dict/` 下的词库已提交。发布 APK 不包含 GGUF 模型。
2. 在 GitHub Actions 的 **Android release** 中手动运行工作流，保留默认的 `dry_run=true`。它使用仓库配置的 Android 发布密钥签名并校验 APK，只上传 APK 和 `.sha256` 作为工作流产物，不创建 Release。
3. 预检通过后，在要发布的提交上创建并推送与版本号对应的标签，例如 `git tag v0.7.2`、`git push origin v0.7.2`。工作流会为 `v*` 标签创建或更新 GitHub Release，并附上 APK 和 `.sha256`。如需手动重跑发布，请选择已有的 `v*` 标签并设置 `dry_run=false`。

---

## 5. 内核默认输入方案（含五笔默认支持）

`@nexime/core`（[core/runtime/src/schemas.ts](../core/runtime/src/schemas.ts)）与 Android（[ShuangpinDecoder.kt](../android/app/src/main/java/dev/nexime/ime/ShuangpinDecoder.kt)）默认内置以下输入方案：

| `schemaId` | 名称 | 类型 (`type`) | 特点 |
| :--- | :--- | :--- | :--- |
| `microsoft` | 微软双拼 | `shuangpin` | `;` 为 `ing`，支持 `[` / `` ` `` 辅助码 |
| `xiaohe` | 小鹤双拼 | `shuangpin` | 双字母零声母 |
| `moqi` | 墨奇双拼 | `shuangpin` | 鹤形声韵 + 辅助码筛选 |
| `ziranma` | 自然码双拼 | `shuangpin` | 兼容双写与 `o` 零声母 |
| `sogou` | 搜狗双拼 | `shuangpin` | `;` 为 `ing` |
| `quanpin` | 全拼 | `quanpin` | 简拼、模糊音、邻键纠错 |
| `chiboard` | 全拼整句（驰笔） | `chiboard` | 连续流式整句解码 |
| `wubi86` | 五笔86（极点） | `wubi` | **内核默认内置**，直查 `wubi_words` 表（136,916 词条），支持 `z` 键拼音反查，不唤醒大模型 |
| `wubi_pinyin` | 五笔拼音混输 | `wubi` | **内核默认内置**，五笔86优先 + 全拼自动混输 |
| `t9` *(Android)* | 九宫格 | `T9` | 移动端九键拼音 |

### 五笔内核实现要点

- **数据表**：`rime_base_words.sqlite` 内置 `wubi_words(code TEXT, rank INTEGER, word TEXT, weight INTEGER)`（`WITHOUT ROWID` 主键 `(code, rank)`），桌面端（`~/.local/share/nexime/rime_base_words.sqlite`）与 Android（`assets/dict/rime_base_words.sqlite.gz`）共用同一份结构。
- **核心翻译器**：
  - Desktop/Core：[core/runtime/src/translators/sqlite_lexicon.ts](../core/runtime/src/translators/sqlite_lexicon.ts) 中的 `translateWubi()` 实现精确查表、1~3 码前缀补全、`z` 键拼音反查、`wubi_pinyin` 混输以及无库内置回退表。
  - Android：[WubiAndStrokeEngine.kt](../android/app/src/main/java/dev/nexime/ime/engine/WubiAndStrokeEngine.kt) 负责本地查表与扩展词库合并。

### 扩充 Android 默认拼音词库

在仓库根目录运行以下命令。需要已有的词库 `rime_base_words.sqlite.gz`、Python 3 和网络连接：

```bash
python3 package/dicts/enrich_places_and_hotwords.py \
  --input android/app/src/main/assets/dict/rime_base_words.sqlite.gz \
  --output android/app/src/main/assets/dict/rime_base_words.enriched.sqlite.gz
```

脚本打印新增词条数及更新前后的 `base_words` 总数。不修改原文件、桌面词库或其他数据表；只按来源权重补入缺失的「词语 + 读音」，每个拼音键最多保留原有的 34 个排序位置，原有词条不改权重或名次。确认结果后备份原词库，再将输出文件替换为 APK 使用的 `rime_base_words.sqlite.gz` 文件名并重新打包。为让已安装的 App 重新提取更新后的词库，发布时需更新 `NeximeAssetInstaller` 的词库版本标记。

新增词条来源：[Rime Pinyin Simp / `pinyin_simp.dict.yaml`](https://github.com/rime/rime-pinyin-simp/blob/0c6861ef7420ee780270ca6d993d18d4101049d0/pinyin_simp.dict.yaml)（固定提交并校验 SHA-256），源自 Android Open Source Project 的 PinyinIME（Copyright (c) 2009, The Android Open Source Project）。再分发时请保留 [Apache License 2.0](https://github.com/rime/rime-pinyin-simp/blob/0c6861ef7420ee780270ca6d993d18d4101049d0/LICENSE) 及上游 [AOSP 版权声明](https://android.googlesource.com/platform/packages/inputmethods/PinyinIME/+/refs/heads/master/NOTICE)。

---

## 6. 模型权重管理（本地导入 & CDN 在线下载）

Android 端同时支持**本地选择 `.gguf` 导入**与**在线下载安装**，核心代码位于：
- [GgufModelCatalogAndDownloader.kt](../android/app/src/main/java/dev/nexime/ime/settings/GgufModelCatalogAndDownloader.kt)
- [SettingsDictAndLlmSection.kt](../android/app/src/main/java/dev/nexime/ime/settings/SettingsDictAndLlmSection.kt)
- [SettingsHostScreenBinding.kt](../android/app/src/main/java/dev/nexime/ime/settings/SettingsHostScreenBinding.kt)

### 手动下载与本地导入

在 [Hugging Face 模型仓库](https://huggingface.co/jadrens/nexime-qwen3-0.6b-pinyin)选择量化版本。Android 可直接下载[四方案 10% Q4_K_M](https://huggingface.co/jadrens/nexime-qwen3-0.6b-pinyin/resolve/main/qwen3-0.6b-v3-4scheme-10pct-q4_k_m.gguf)后本地导入；驰笔可下载[驰笔 5% Q4_K_M](https://huggingface.co/jadrens/nexime-qwen3-0.6b-pinyin/resolve/main/qwen3-0.6b-v3-chiboard-5pct-q4_k_m.gguf)后导入到驰笔模型槽位。

### Android 应用内 CDN 预设 (`https://file.koi.ci/d/cdn/`)

| 预设 ID | 文件名 | 大小 | 写入槽位 (`filesDir/models/`) | 用途 |
| :--- | :--- | :--- | :--- | :--- |
| `4scheme_10pct_q4` | `qwen3-0.6b-v3-4scheme-10pct-q4_k_m.gguf` | 379 MB | `qwen3_pinyin_0.6b_q4_k_m.gguf` | 全拼/双拼/九宫格通用（推荐） |
| `4scheme_20pct_q4` | `qwen3-0.6b-v3-4scheme-20pct-q4_k_m.gguf` | 379 MB | `qwen3_pinyin_0.6b_q4_k_m.gguf` | 手机高频误触高容错 |
| `chiboard_20pct_q4` | `qwen3-0.6b-v3-chiboard-20pct-q4_k_m.gguf` | 379 MB | `qwen3_chiboard_0.6b_q4_k_m.gguf` | 驰笔全拼整句模式 |

### 校验与热切换机制

1. **流式魔数校验**：读取前 4 字节立即校验 `GGUF` 头，非有效模型立刻中止。
2. **完整性与原子替换**：写入 `*.downloading` / `*.importing` 临时文件，校验大小 `>= 10 MB` 且匹配 `Content-Length` 后再原子重命名替换目标权重，失败或取消时自动清理临时文件。
3. **生效通知**：成功后自增 `SharedPreferences` 中的 `PREF_MODEL_EPOCH`，IME 服务自动重载新权重，无需重启应用。

---

## 7. 多语言界面自动切换（中 / 英 / 日）

NexIME 界面自动跟随系统/浏览器语言切换，支持 **中文 (`zh*`)**、**日语 (`ja*`)** 与 **英文（默认回退）**：

| 层级 | 实现位置 | 规则 |
| :--- | :--- | :--- |
| Android XML 资源 | `res/values/strings.xml`（英）<br/>`res/values-zh/strings.xml`（中）<br/>`res/values-ja/strings.xml`（日） | Android 资源系统自动匹配 |
| Android Compose UI | [NeximeUiLocale.kt](../android/app/src/main/java/dev/nexime/ime/settings/NeximeUiLocale.kt) | 监听 `LocalConfiguration.current`，提供 `currentUiLang()` 与 `tr(zh, en, ja)` |
| 内嵌 WebView 设置页 | [desktop/panel-ui/src/settings_views.ts](../desktop/panel-ui/src/settings_views.ts) | 检测 `navigator.language`（`zh*` / `ja*` / `en`） |

**新增 UI 文案规范**：
- Compose 设置界面中所有用户可见文案统一使用 `tr(zh = "...", en = "...", ja = "...")`。
- 键盘无障碍描述与按钮文案需同步在 `values/strings.xml`、`values-zh/strings.xml` 与 `values-ja/strings.xml` 三份文件中保持键名一致。

---

## 8. UI 设计与开发规范（参考 `calibox`）

NexIME Android 设置界面遵循 `calibox`（`proxy/calibox/mihomo-android`）的克制、原生 Material 3 视觉与工程规范，避免过度装饰与信息堆砌：

1. **克制的层级与表面（无生硬描边）**
   - 卡片采用大圆角（`28.dp`）+ 轻柔层级（`shadowElevation = 1.dp` / `tonalElevation = 1.dp`）与背景形成色调区分，不在每张卡片外叠加 `1.dp` 描边。
   - 卡片标题采用 **40dp 色调图标块（`14.dp` 圆角、`primaryContainer` 底色 + `onPrimaryContainer` 图标）+ `onSurface` 粗体标题（`16.5.sp`）**，避免高饱和彩色文字标题。
2. **可折叠卡片与默认降噪**
   - `Gm3SectionCard` 默认支持点击标题行折叠/展开（`AnimatedVisibility` + 箭头旋转），高频核心项默认展开，次要/低频项（特色功能速览、九宫格左栏标点、快捷短语、跨端插件窗口等）默认折叠，减少首屏视觉压迫感。
3. **分段分类栏（Segmented Bar）**
   - 顶部分类使用单一 `22.dp` 圆角分段胶囊轨道（`surfaceVariant` 底 + `primaryContainer` 选中态，无边框），标签简短克制（如 `全部 / 输入 / 外观 / 词库 / 语音`），保证一屏容纳、无需横向滚动。
4. **极简顶栏与按需搜索**
   - 顶栏仅保留 `NexIME` 标题、预览切换与搜索图标按钮，移除版本/预览/副标题等装饰徽标；搜索框点击图标后按需展开，不常驻占用首屏高度。
5. **去营销化与去 WIP 噪音**
   - 正式界面禁止放置 "Early Preview"、"开源预览版"、"WIP" 等横幅或角标；所有用户可见文案按中/英/日三语自动切换。

---

## 9. 测试与提交流程建议

提交变更前请至少完成以下验证：

1. **Core 单元测试**：`bun test core/runtime` 全部通过。
2. **UI 打包一致性**：若修改了 `desktop/panel-ui/`，重新运行 `bun run build:ui` 并将 `desktop/panel-ui/dist/settings.html` 同步到 `android/app/src/main/assets/ui/settings.html`。
3. **Android 编译校验**：`./gradlew :app:compileDebugKotlin :app:compileDebugUnitTestKotlin --no-daemon --max-workers=12` 零错误。
4. **代码规范**：保持单文件职责聚焦；避免把大体积模型文件（`*.gguf`）或构建产物提交至 Git。
