<div align="center">
  <!-- Logo placeholder: <img src="assets/logo.svg" alt="NexIME (千韵) Logo" width="108" height="108" /> -->

  <h1>NexIME（<code>千韵</code>）</h1>

  <p>
    <strong>对标 Rime 的下一代跨平台双阶段异步神经网络与富媒体输入法引擎</strong><br/>
    <em>亚毫秒级 Viterbi/DAG 词图组句 · 220ms 停顿触发本地 Qwen3-0.6B v3 上下文与纠错预测 · 一次编写三端运行的 TypeScript 插件 SDK · 跨平台共享设置中心</em>
  </p>

  <p>
    <img src="https://img.shields.io/badge/Status-Work%20in%20Progress%20%2F%20Alpha%20(%E5%BC%80%E5%8F%91%E4%B8%AD)-f59e0b?style=flat-square" alt="状态：开发中 / Alpha" />
    <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPLv3-3b82f6?style=flat-square" alt="开源协议：GPL-3.0" /></a>
    <img src="https://img.shields.io/badge/Platforms-Linux%20Wayland%20%C2%B7%20Windows%20TSF%20%C2%B7%20Android-4f46e5?style=flat-square" alt="支持平台：Linux Wayland · Windows TSF · Android" />
    <img src="https://img.shields.io/badge/Engine-C%2B%2B20%20llama.cpp%20%2B%20Qwen3--0.6B-06b6d4?style=flat-square" alt="推理内核：C++20 llama.cpp + Qwen3-0.6B" />
    <a href="https://huggingface.co/jadrens/nexime-qwen3-0.6b-pinyin"><img src="https://img.shields.io/badge/Hugging%20Face-GGUF%20models-ffd21e?style=flat-square" alt="Hugging Face：GGUF 模型" /></a>
  </p>

  <p>
    <a href="README.md">English</a> · <strong>简体中文</strong> · <a href="docs/PLUGIN_SDK.md">插件开发指南 (SDK)</a> · <a href="windows/README.md">Windows TSF 客户端</a> · <a href="docs/ANDROID_ARCHITECTURE.md">Android 架构说明</a> · <a href="PROTOCOL.md">通信协议规范</a> · <a href="CONTRIBUTING.md">贡献指南</a>
  </p>
</div>

> [!IMPORTANT]
> **项目开发状态声明（Work in Progress / Early Preview · 正在活跃开发中）**
>
> **NexIME（`千韵`）目前处于活跃早期开发阶段（Work in Progress / Early Preview）**：核心引擎架构、跨平台插件协议（`.nexplugin.js`）、端侧 `Qwen3-0.6B` v3 模型权重与配置文件格式仍在快速演进中，可能存在未完善之处或破坏性变更。非常欢迎抢先体验、提交 Issue 反馈问题与参与 PR 共建！

---

## 项目简介与核心亮点

**NexIME（`千韵`）** 是一款面向 **Linux Wayland 桌面**、**Windows 10/11** 与 **Android 移动设备**打造的可扩展、隐私优先、Rime 风格的**跨平台双阶段异步输入法引擎**：

- **零卡顿双阶段（Two-Phase）异步流水线**：Phase 0 在每次击键时于 **`< 1ms`** 内同步完成 K-Best Viterbi / DAG 词图整句解码并立即上屏预览，高速连打期间 **GPU 零负载**；当手指自然停顿满 **`220ms`** 时，Phase 1 自动唤醒本地微调 **`Qwen3-0.6B`** 推理内核流式推送结合上下文与邻键纠错的候选词——一旦继续击键，立即通过 `AbortSignal` / `cancel_epoch` 与 `composeGen` 世代号毫秒级取消过期推理。
- **桌面 5% vs. 移动端 20% 容错 `Qwen3-0.6B` v3 专训模型 + 实验性 `chiboard`（`全拼整句`）模式**：
  - 针对桌面实体键盘（**5% 邻键误触率**，`Q4_K_M` / `Q8_0`）与手机触屏软键盘（**20% 触屏误触率**，`Q4_K_M` / `Q5_K_M`）分别训练专用端侧模型，兼顾精准输入与盲打容错。
  - 原生内置 **6 套主流双拼/全拼方案**（`microsoft`、`xiaohe`、`moqi`、`ziranma`、`sogou`、`quanpin`），并提供实验性 **`chiboard`（`全拼整句`）** 无切分连续按键流端到端整句转换模式。
- **自动休眠本地大模型守护进程（空闲 `0 MB` 显存）**：基于 C++20 `llama.cpp`（桌面端支持 Vulkan 核显/独显与 AVX2，Android 端支持 ARM64 `armv8.2-a+dotprod+fp16` + KleidiAI 算子加速），多音节输入时异步 `warmup` 预唤醒，空闲或收起键盘后自动卸载权重与 KV 缓存（`sleep`），将显存/GTT 占用降至 **`0–2 MB`**。
- **三端原生深度适配**：
  - **Linux Wayland（`fcitx5-bridge` + `packages/core` + `wayland-overlay` + `daemon`）**：内置 `zwp_input_popup_surface_v2`（`wayland_v2`）亚毫秒级光标探测器与零焦点抢占的 Qt6 `LayerShellQt` 透明 WebView 富媒体面板，无 Overlay 时自动无损回退 Fcitx5 ClassicUI。
  - **Windows 10/11（`windows/`）**：零第三方运行时 DLL 依赖（纯静态链接 UCRT），完整包含 64 位 `NeximeTSF.dll` 与 32 位 WOW64 `NeximeTSF32.dll`、兼容 UWP/AppContainer 沙盒的双命名管道服务进程 `NeximeServer.exe`、Direct2D/DirectWrite 高分屏候选窗以及内嵌设置服务。
  - **Android（`android/`）**：采用清晰的模块化架构（`service/`、`settings/`、`ui/`、`engine/`、`data/`、`voice/`、`plugin/`），基于 Jetpack Compose 触控键盘 + JNI/NDK `libnexime_jni.so`，直接复用 `daemon/src/` 同源 C++20 推理与词图内核。
- **一次编写、三端运行的插件系统（`@nexime/sdk`）与共享设置中心**：
  - 使用 TypeScript `definePlugin` 编写插件，在 Linux 上享受 `100ms` 保存即热重载；通过 `bun run cli plugin bundle` 一键打包为零外部依赖的 **`.nexplugin.js`** 便携插件包后，即可在 Linux（Bun）、Windows（`NeximeEngine`）与 Android（QuickJS JNI / WebView）无缝运行。
  - 统一构建跨平台设置与插件管理中心（`panel-ui/dist/settings.html`），在 Linux `/settings`、Windows 本地设置窗口与 Android 设置页提供一致的方案、外观、词库与插件配置体验。

---

## 跨平台系统架构图

```mermaid
flowchart TB
    subgraph Clients["多平台宿主应用"]
        LinuxApp["Linux Wayland / XWayland 应用 (Fcitx5)"]
        WinApp["Windows 10/11 Win32 / UWP / WOW64 应用 (TSF)"]
        AndroidApp["Android 应用 (Jetpack Compose 输入法)"]
    end

    subgraph LinuxStack["Linux Wayland 四层架构"]
        Bridge["fcitx5-bridge (C++20 极简通信桥 + wayland_v2 光标探测)"]
        Core["packages/core (Bun/TS 异步流水线 + SQLite 词图 + PluginHost)"]
        Overlay["wayland-overlay + panel-ui (LayerShellQt + /playground + /settings)"]
    end

    subgraph WinStack["Windows 10/11 架构 (windows/)"]
        TSF["NeximeTSF.dll / NeximeTSF32.dll (COM TSF 文本服务)"]
        WinSrv["NeximeServer.exe (双命名管道服务 + Direct2D 候选窗 + 设置宿主)"]
    end

    subgraph AndroidStack["Android 模块化架构 (android/)"]
        ComposeIME["NeximeInputMethodService (service/ · ui/ · settings/ · voice/)"]
        QuickJS["PortablePluginStore + QuickJsPluginBridge (.nexplugin.js)"]
    end

    subgraph SharedCore["跨平台共享 C++20 词图与端侧推理内核 (daemon/src/)"]
        LexDB["SQLite 词库 + 形码辅码 + 邻键纠错图 (< 1ms Phase 0)"]
        Qwen["llama.cpp Qwen3-0.6B v3 (桌面 5% / 移动 20% 容错 + 空闲休眠)"]
    end

    LinuxApp <--> Bridge
    Bridge <-->|"nexime.sock"| Core
    Core <-->|"WS RenderState"| Overlay
    Core <-->|"qwen-pinyin.sock"| Qwen
    Core <--> LexDB

    WinApp <--> TSF
    TSF <-->|"双命名管道 (cmd + evt)"| WinSrv
    WinSrv <--> Qwen
    WinSrv <--> LexDB

    AndroidApp <--> ComposeIME
    ComposeIME <--> QuickJS
    ComposeIME <-->|"JNI libnexime_jni.so (KleidiAI)"| Qwen
    ComposeIME <--> LexDB
```

---

## 仓库目录结构

```text
nexime/
├── fcitx5-bridge/       # Linux Tier 1: C++20 Fcitx5 通信桥插件 + Wayland v2 光标探测器
├── packages/
│   ├── sdk/             # @nexime/sdk — 跨平台插件类型定义、声明式设置 Schema 与黄金测试向量
│   └── core/            # Linux Tier 2: Bun/TS 四阶段异步流水线、SQLite 词库、PluginHost 与 HTTP/WS 服务
├── daemon/              # 共享 C++20 内核: llama.cpp Qwen3-0.6B 推理引擎、词图检索与自动休眠守护进程
├── wayland-overlay/     # Linux Tier 4: Qt6 LayerShellQt 无边框零抢焦点透明 WebView 悬浮窗
├── panel-ui/            # 跨平台前端组件: 富媒体候选面板、/playground 调试工作台与共享 settings.html
├── windows/             # Windows 10/11: TSF 组件 (tsf/)、命名管道服务与 D2D 界面 (server/)、C++ 引擎 (engine/)
├── android/             # Android 输入法: Jetpack Compose + NDK KleidiAI JNI (模块化拆分 service/、settings/、
│                        #                 ui/、engine/、data/、voice/、plugin/)
├── examples/plugins/    # @nexime/sdk 官方参考插件示例
├── scripts/             # nexime-cli (状态诊断/插件打包器)、词库构建脚本与 Qwen3 v1–v3 训练导出工具链
├── docs/                # 插件 SDK 开发文档、Android 架构设计与训练流水线逐行解析
└── PROTOCOL.md          # IPC 套接字、命名管道与 WebSocket 通信协议权威规范
```

---

## 输入方案与 Rime 级核心特性

NexIME 原生支持 **6 套主流双拼与全拼方案** 以及 **实验性 `chiboard`（`全拼整句`）模式**，随时可通过 **`F4`**、**`Ctrl+` `**、输入 **`/schema`** 或打开跨平台 **`/settings`** 设置中心实时切换：

| 方案 ID | 方案名称 | 键位布局与特色规则 | 形状辅助码筛字（`[` 或 `` ` ``） |
| :--- | :--- | :--- | :--- |
| `microsoft` | **微软双拼** | 默认方案；智能识别 `; = ing` 韵母与中文分号 `；`、`y = ü/uai`、`o` 引导零声母 | 五笔 86 辅码 + 墨奇/鹤形回退 |
| `xiaohe` | **小鹤双拼** | 双字母零声母（`aa/ah/ai/an/ao/ee/ei/en/er/oo/ou`）、`v = ü/ui` | 小鹤鹤形辅助码 |
| `moqi` | **墨奇双拼** | 小鹤声韵布局 + 墨奇音形部件拆分精准消歧 | 墨奇音形辅助码 |
| `ziranma` | **自然码双拼** | 经典自然码键位（`y = ing/uai`、`v = ü/ui`，兼容双写与 `o` 零声母） | 自然码形码辅码 |
| `sogou` | **搜狗双拼** | `; = ing`、`y = ü/uai`、`v = ui`、`o` 引导零声母 | 五笔 / 鹤形辅码 |
| `quanpin` | **标准全拼** | 动态规划音节切分、超级简拼（`jttqzh` → `今天天气真好`）、前后鼻音/平翘舌模糊音、邻键纠错图 | 五笔 / 鹤形辅码 |
| `chiboard` *(实验性)* | **全拼整句 (`Chiboard`)** | 免切分连续全拼按键流，由 `Qwen3-0.6B` v3（`chiboard_5pct` / `chiboard_20pct`）端到端整句解码 | 上下文与前缀流式感知 |

### 对标 Rime 的进阶输入体验
- **渐进式分步选词（`consumedSyllables`）**：长句输入中途选择 1 字或 2 字前缀候选时，立即将该前缀上屏，依据 `Segment.spans` 精确裁剪剩余编码继续组词，同时将已选前缀实时注入 `Qwen3-0.6B` 上下文；待整句选完后自动将**完整组合词**写入 `user_dict.sqlite` 用户词典。
- **任意长度形码辅助码筛字（`[` / `` ` ``）与 U/V 模式**：无论单字还是多字词，随时追加 `[` 或 `` ` `` 加 1–2 位五笔/墨奇/鹤形/自然码辅码（如 `nihao[wq`）秒速定位同音字，同时支持 `u` 模式部件拆字/笔画检索与 `v` / `=` 科学计算及日期快捷输入。
- **96–128 字符跨句上下文感知**：自动融合客户端 `SurroundingText` / `InputConnection` 与引擎内置 UTF-8 滚动上屏缓冲区，即使在不支持 `SurroundingText` 的终端（`kitty`、`foot`、`alacritty`、Windows Terminal）中也能保持跨句语义连贯。
- **可选云端大模型按需升级（`Alt+Return` / 智能续写）**：默认 **100% 纯本地离线运行**；当用户主动配置兼容 OpenAI 接口的云端密钥后，支持组词态 `Alt+Return` 按需云端重排与可选的下文联想。

---

## 实测性能与内存/显存占用

测试环境：Linux Wayland（`Hyprland`，AMD Radeon 核显 `llama.cpp` Vulkan 后端 + `Qwen3-0.6B` `Q4_K_M` 量化模型）：

| 指标 / 子系统 | 实测数据 | 底层技术机制 |
| :--- | :--- | :--- |
| **Phase 0 同步响应延迟** | **`< 1 ms`**（中位数 `0.25–0.8 ms`） | 内存音节片段缓存 + SQLite `mmap` K-Best Viterbi (`K=4`) 词图搜索，零 GPU 调用 |
| **高速连打期间 GPU 负载** | **`0 %` GPU**（击键间隔 `< 220 ms`） | `220 ms` `AbortSignal` 停顿防抖在请求发往 `qwen-pinyin.sock` 前直接本地取消 |
| **Phase 1 热态神经网络推理** | **`~35–75 ms`**（移动端 KleidiAI KV 复用）/ **`~177 ms`**（桌面端 Vulkan） | `Qwen3-0.6B` (`Q4_K_M`) KV 前缀缓存 + 词表约束混合解码 |
| **空闲休眠态 GPU 显存 / GTT** | **`0 – 2 MB`** | 空闲满 `120 s`（Android 收起键盘或空闲 `90 s`）自动卸载释放全部显存，配合多音节 `warmup` 预唤醒 |
| **休眠态守护进程系统内存 (RSS)** | **`~24 MB`**（热态约 `~468 MB`） | 休眠时彻底卸载模型权重与 KV 缓存，仅保留轻量级监听线程 |
| **Wayland `wayland_v2` 光标探测** | **`< 0.5 ms`**（命中行底缓存） | 独立 `wl_event_queue` + `1×1` 全透明 `zwp_input_popup_surface_v2` 表面单次往返探测 |
| **TypeScript 插件热重载耗时** | **`~100 ms`** | `fs.watch` 防抖 + Bun 原生 TypeScript 模块动态热替换 |

---

## 快速开始

> [!TIP]
> 编译原生 C++、Android Gradle/NDK 与前端包时，建议使用 `systemd-run --user --scope` 施加 cgroup v2 资源上限（例如 16 线程主机使用 `CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% -j 12`，其他核心数按 `$(nproc) * 80%` 等比调整），确保桌面流畅不卡顿。

### Linux Wayland（Fcitx5）

```bash
# 1. 安装依赖、构建前端面板与共享设置中心（panel + playground + settings），并编译词库
bun install
systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% bun run build:ui
bun run build:dicts

# 2. 编译原生 C++ 组件（daemon、fcitx5-bridge、wayland-overlay）
cmake -B daemon/build -S daemon -DCMAKE_BUILD_TYPE=Release
systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% cmake --build daemon/build -j 12

cmake -B fcitx5-bridge/build -S fcitx5-bridge -DCMAKE_BUILD_TYPE=Release
systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% cmake --build fcitx5-bridge/build -j 12

cmake -B wayland-overlay/build -S wayland-overlay -DCMAKE_BUILD_TYPE=Release
systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% cmake --build wayland-overlay/build -j 12

# 3. 部署用户态 systemd 服务并注册 Fcitx5 插件
./scripts/install.sh

# 4. 查看运行状态、打开跨平台设置中心（/settings）或浏览器沙盒（/playground）
bun run cli status
bun run cli settings
```

### Windows 10/11（TSF）

支持在 Linux 下使用 MinGW-w64 UCRT 一键交叉编译 64 位与 32 位 WOW64 零依赖安装包（Windows 端 `install.ps1` 部署详见 [windows/README.md](windows/README.md)）：

```bash
./windows/scripts/build-windows.sh
```

### Android（Jetpack Compose + NDK KleidiAI）

NDK 构建与端侧 GGUF 模型部署详见 [docs/ANDROID_ARCHITECTURE.md](docs/ANDROID_ARCHITECTURE.md)：

```bash
cd android
systemd-run --user --scope -p CPUQuota=1280% -p MemoryHigh=75% -p MemoryMax=80% \
  ./gradlew assembleDebug --no-daemon --max-workers=12
```

---

### Android 语音输入

**推荐在 NexIME 设置 → 剪贴板与语音中填写自己的语音 API 凭据。** `exapi.jadren.cn` 仅供测试，不保证可用性或额度，不建议用于日常听写。

选择「自备服务」，选中服务商后填写并保存凭据，即可替换 NexIME 测试服务。「测试连接」只发送合成静音，不录音，但可能消耗额度。

下表是各服务的参考额度，可能随地区、账户和时间变化；请以各服务商控制台为准。「真流式」指服务商提供的能力。NexIME 的 Google V1 接入使用 REST，松手后识别、不显示实时结果；其余八项采用流式接口。Cartesia 识别普通话请使用默认的 `ink-preview` 模型。

| 服务 | 免费额度 | 真流式 | 备注 | 配置入口 |
| --- | --- | --- | --- | --- |
| 科大讯飞 | 500 次/天 | ✓ | 官方标注为测试额度 | [官方文档](https://www.xfyun.cn/doc/asr/voicedictation/API.html): App ID、API Key、API Secret |
| Cloudflare Workers AI | 约 12 分钟/天 | ✓ | Deepgram Nova-3 | [官方文档](https://developers.cloudflare.com/ai-gateway/usage/websockets-api/realtime-api/#speech-to-text-stt): 账户 ID、AI Gateway 名称、API Token |
| 腾讯云 ASR | 5 小时/月 | ✓ | 国内可用 | [官方文档](https://cloud.tencent.com/document/product/1093/48982): App ID、Secret ID、Secret Key |
| Azure Speech | 5 小时/月 | ✓ | 多语言 | [官方文档](https://learn.microsoft.com/azure/ai-services/speech-service/): 资源密钥和区域 |
| Cartesia | 最多 111 分钟/月 | ✓ | 需确认目标语种 | [官方文档](https://docs.cartesia.ai/api-reference/stt/websocket): API Key |
| Google Cloud STT | 60 分钟/月 | ✓ | V1 API | [官方文档](https://cloud.google.com/speech-to-text/docs/reference/rest/v1/speech/recognize): 启用 Speech-to-Text 并创建 API Key |
| Deepgram | $200 初始额度 | ✓ | 非周期性额度 | [官方文档](https://developers.deepgram.com/reference/speech-to-text/listen-streaming): API Key |
| AssemblyAI | $50 初始额度 | ✓ | 非周期性额度 | [官方文档](https://www.assemblyai.com/docs/api-reference/streaming-api/universal-streaming): API Key |
| Speechmatics | $100 初始额度 | ✓ | 非周期性额度 | [官方文档](https://docs.speechmatics.com/api-ref/realtime-transcription-websocket): API Key |

## 下载本地 AI 模型

[NexIME 的 Hugging Face 模型仓库](https://huggingface.co/jadrens/nexime-qwen3-0.6b-pinyin)公开提供 7 个 GGUF 文件，采用 CC BY-NC-SA 4.0 许可。手动安装可直接下载[桌面四方案 Q4_K_M](https://huggingface.co/jadrens/nexime-qwen3-0.6b-pinyin/resolve/main/qwen3-0.6b-v3-4scheme-5pct-q4_k_m.gguf)或[桌面驰笔 Q4_K_M](https://huggingface.co/jadrens/nexime-qwen3-0.6b-pinyin/resolve/main/qwen3-0.6b-v3-chiboard-5pct-q4_k_m.gguf)。其他量化版本和 daemon 用法见模型卡。

## 一次编写、三端运行的插件开发（`@nexime/sdk`）

通过 `definePlugin` 编写类型安全的 TypeScript 插件，并声明跨平台 `settings` 配置项（自动渲染于 Linux、Windows、Android 共享设置中心）。在 Linux 上可直接放入 `~/.config/nexime/plugins/` 享受实时热重载，也可打包为 `.nexplugin.js` 分发至全平台：

```ts
import { definePlugin } from "@nexime/sdk";

export default definePlugin({
  id: "hello_world",
  name: "千韵问候插件",
  version: "0.1.0",
  platforms: ["linux", "windows", "android"],
  triggers: ["/hi"],
  settings: [
    { key: "greeting", label: "自定义问候语", type: "string", default: "你好，千韵 NexIME！✨" },
  ],
  translators: [
    {
      name: "hello_sync",
      mode: "sync",
      translate(ctx) {
        if (ctx.rawInput !== "/hi") return [];
        const text = String(ctx.pluginSettings?.greeting || "你好，千韵 NexIME！✨");
        return [{ id: "hi_1", text, comment: "插件", score: 220, source: "hello_world" }];
      },
    },
  ],
});
```

使用 CLI 打包为零依赖跨平台 `.nexplugin.js` 插件包：

```bash
bun run cli plugin bundle ~/.config/nexime/plugins/hello_world.ts -o dist/hello_world.nexplugin.js
```

更多进阶示例请参考 [`examples/plugins/`](examples/plugins/)：
- [`examples/plugins/github_shortcode.ts`](examples/plugins/github_shortcode.ts) — 演示行内 `:rocket` 短代码、`/gh` Git 提交规范卡片与交互动作。
- [`examples/plugins/translate_async.ts`](examples/plugins/translate_async.ts) — 演示支持 `AbortSignal` 取消防抖的异步 `/tr` 中英互译插件。

---

## 文档导航

- **[docs/PLUGIN_SDK.md](docs/PLUGIN_SDK.md)** — `@nexime/sdk` TypeScript 接口参考、声明式插件设置、`.nexplugin.js` 跨平台打包与 HTML 组件开发指南。
- **[windows/README.md](windows/README.md)** — Windows 10/11 TSF 架构、双命名管道 AppContainer 安全权限、交叉编译与安装说明。
- **[docs/ANDROID_ARCHITECTURE.md](docs/ANDROID_ARCHITECTURE.md)** — Android Compose + NDK KleidiAI 架构、模块化目录说明与内存自动休眠机制。
- **[PROTOCOL.md](PROTOCOL.md)** — `nexime.sock`、`qwen-pinyin.sock`、`composeGen`、`consumedSyllables` 与 `wayland_v2` 光标探测协议规范。
- **[CONTRIBUTING.md](CONTRIBUTING.md)** — 模块化单文件行数规范（`<= 1,200` 行）、cgroup v2 编译守则、自动化测试与贡献流程。
- **[SECURITY.md](SECURITY.md)** — 隐私保护承诺与安全漏洞报告指南。
- **[README.md](README.md)** — Primary English README.

---

## 开源许可

本项目基于 [GNU 通用公共许可证 v3](LICENSE)（GPL-3.0-or-later）开源发布。
