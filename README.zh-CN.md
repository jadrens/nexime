# Nexime（千韵）

<p align="center">
  <strong>对标 Rime 的下一代四层异步神经网络与富媒体输入法引擎</strong><br/>
  <em>亚毫秒级 Viterbi/DAG 词图组句 · 220ms 停顿触发本地 Qwen3-0.6B 上下文与纠错预测 · TypeScript 热重载插件 SDK · Wayland Layer-Shell 原生透明富媒体候选窗 · Android NDK/Kotlin 跨平台子模块</em>
</p>

<p align="center">
  <a href="README.md">English</a> · <strong>简体中文</strong> · <a href="docs/PLUGIN_SDK.md">插件开发指南 (SDK)</a> · <a href="PROTOCOL.md">通信协议规范</a> · <a href="CONTRIBUTING.md">贡献指南</a>
</p>

---

## 项目简介

**Nexime（`千韵`）** 是一款面向现代 Linux Wayland 桌面（Fcitx5）与 Android 移动设备打造的可扩展、隐私优先、Rime 风格的**四层异步输入法引擎**：

- **零卡顿双阶段（Two-Phase）异步流水线**：Phase 0 在每次按键时于 **`< 1ms`** 内同步完成 K-Best Viterbi / DAG 词图整句拼写并立即返回，高速连打期间 **GPU 零负载**；当手指自然停顿满 **`220ms`** 时，Phase 1 自动唤醒本地微调 **`Qwen3-0.6B`（`Q4_K_M`）** 推理守护进程流式推送结合上下文与邻键纠错的候选词——一旦继续击键，立即通过 `AbortSignal` 与 `composeGen` 世代号毫秒级取消过期推理。
- **自动休眠本地大模型守护进程（空闲 `0 MB` 显存）**：基于 C++ `llama.cpp`（支持 Vulkan 核显/独显加速与 CPU SIMD 回退），Tier 3 推理进程在检测到多音节输入时通过异步 `warmup` 提前预热，并在空闲满 **`120s`** 后自动卸载模型权重与 KV 缓存（`sleep`），将 GPU 显存/GTT 占用降至 **`0–2 MB`**。
- **TypeScript 实时热重载插件系统（`@nexime/sdk`）**：只需将 `.ts` 文件放入 `~/.config/nexime/plugins/`，即可通过 `Processor`、`Segmentor`、同步/异步 `Translator`、`Filter` 以及自定义交互式 HTML/CSS 卡片扩展输入法能力，`fs.watch` 监听保存后 **`100ms`** 内自动无感热更新。
- **零抢焦点 Wayland Layer-Shell 富媒体候选面板**：基于 Qt6 `LayerShellQt`（`wlr-layer-shell`，`KeyboardInteractivityNone`）渲染透明无边框 WebView 面板，配合 `fcitx5-bridge` 内置的 `zwp_input_popup_surface_v2`（`wayland_v2`）亚毫秒级光标探测算法实现多显示器精准跟随，并在无 Overlay 时自动无损回退至 Fcitx5 ClassicUI。
- **桌面与移动端同源架构（`android/`）**：内置 Android NDK / Kotlin `InputMethodService` 子模块，在移动端复用同一套 C++ 词图检索与 GGUF 端侧推理内核。

---

## 四层系统架构图

```mermaid
flowchart TB
    subgraph Client["桌面与移动端宿主"]
        App["Wayland / XWayland 应用程序"]
        AndroidApp["android/ — Kotlin 输入法服务 + JNI/NDK 内核"]
    end

    subgraph Tier1["Tier 1: fcitx5-bridge (C++20 极简通信桥)"]
        Bridge["双通道 AF_UNIX 客户端 (同步命令 <2ms + 异步事件流)"]
        Probe["wayland_v2 光标探测器 (zwp_input_popup_surface_v2)"]
        CtxFuse["96 字符 SurroundingText + 滚动上文融合器"]
    end

    subgraph Tier2["Tier 2: packages/core (Bun / TypeScript 核心引擎)"]
        Pipe["四阶段异步流水线 (composeGen + AbortSignal)"]
        Lex["SQLite 词库 K-Best Viterbi / DAG + 自学习用户词典"]
        SDK["PluginHost (@nexime/sdk 100ms fs.watch 热重载)"]
        Cloud["可选 Alt+Return 云端大模型按需升级"]
    end

    subgraph Tier3["Tier 3: daemon (C++ llama.cpp 推理守护进程)"]
        Qwen["Qwen3-0.6B (Q4_K_M) Vulkan / CPU 上下文纠错引擎"]
        Hibernate["220ms 停顿防抖 · 异步 warmup 预热 · 120s 空闲休眠 (0 MB 显存)"]
    end

    subgraph Tier4["Tier 4: wayland-overlay + panel-ui"]
        Overlay["Qt6 LayerShellQt 无边框透明 WebView (零焦点抢占)"]
        Playground["/playground 浏览器实时调试工作台"]
    end

    App <-->|"按键事件 / 行内 Preedit / 上屏文本"| Bridge
    Probe --> Bridge
    CtxFuse --> Bridge
    Bridge <-->|"nexime.sock (Phase 0 同步返回 & Phase 1 异步推送)"| Pipe
    Pipe <--> Lex
    Pipe <--> SDK
    Pipe -.->|"按需触发 Alt+Return"| Cloud
    Pipe <-->|"qwen-pinyin.sock (predict / warmup / sleep)"| Qwen
    Qwen --- Hibernate
    Pipe <-->|"ws://127.0.0.1:18990/ws (RenderState)"| Overlay
    Pipe <-->|"HTTP + WS"| Playground
    AndroidApp -.->|"共享 C++ 词图与 GGUF 推理内核"| Qwen
```

---

## 输入方案与 Rime 级核心特性

Nexime 原生内置 **6 套主流双拼与全拼方案**，随时可通过 **`F4`**、**`Ctrl+` `** 或输入 **`/schema`** 实时切换并持久化：

| 方案 ID | 方案名称 | 键位布局与特色规则 | 形状辅助码筛字（`[` 或 `` ` ``） |
| :--- | :--- | :--- | :--- |
| `microsoft` | **微软双拼** | 默认方案；智能识别 `; = ing` 韵母与中文分号 `；`、`y = ü/uai`、`o` 引导零声母 | 五笔 86 辅码 + 墨奇/鹤形回退 |
| `xiaohe` | **小鹤双拼** | 双字母零声母（`aa/ah/ai/an/ao/ee/ei/en/er/oo/ou`）、`v = ü/ui` | 小鹤鹤形辅助码 |
| `moqi` | **墨奇双拼** | 小鹤声韵布局 + 墨奇音形部件拆分精准消歧 | 墨奇音形辅助码 |
| `ziranma` | **自然码双拼** | 经典自然码键位（`y = ing/uai`、`v = ü/ui`，兼容双写与 `o` 零声母） | 自然码形码辅码 |
| `sogou` | **搜狗双拼** | `; = ing`、`y = ü/uai`、`v = ui`、`o` 引导零声母 | 五笔 / 鹤形辅码 |
| `quanpin` | **标准全拼** | 动态规划音节切分、超级简拼（`jttqzh` → `今天天气真好`）、前后鼻音/平翘舌模糊音、邻键纠错图 | 五笔 / 鹤形辅码 |

### 对标 Rime 的进阶输入体验
- **渐进式分步选词（`consumedSyllables`）**：长句输入中途选择 1 字或 2 字前缀候选时，立即将该前缀上屏，依据 `Segment.spans` 精确裁剪剩余原始双拼/全拼编码继续组词，同时将已选前缀实时注入 Qwen3 上下文；待整句选完后自动将**完整组合词**写入 `user_dict.sqlite` 用户词典，下次整句直接首位命中。
- **任意长度形码辅助码筛字（`[` / `` ` ``）**：无论单字还是多字词，随时输入 `[` 或 `` ` `` 加 1–2 位五笔/墨奇/鹤形/自然码辅码（如 `nihao[wq`）即可秒速定位同音字，无需翻页；按 `Ctrl+BackSpace` 或 `Ctrl+W` 可一键剥离末尾辅码。
- **96 字符跨句上下文感知**：自动融合客户端 `SurroundingText` 与引擎内置的 96 字符 UTF-8 滚动上屏缓冲区（即使在不支持 `SurroundingText` 的 Wayland 终端或浏览器中也能保持跨句语义连贯，例如上文含 `芳文社` 时输入 `xhfzvn` 自动首选 `香风智乃`）。
- **可选 `Alt+Return` 云端大模型升级**：默认 **100% 纯本地离线运行**；当用户主动配置兼容 OpenAI 接口的云端密钥后，组词状态下按 `Alt+Return` 可按需调用云端大模型处理生僻长尾跨语种输入。
- **完整的 Rime / Emacs 快捷键生态**：
  - **单击 `Shift`（`<= 300ms`）**：丝滑切换 `中` / `En` 模式（编码中切换自动上屏已敲英文并清空状态）。
  - **`F4` / `Ctrl+\``**：呼出交互式输入方案与邻键纠错开关菜单。
  - **`Shift+Return`**：提交带空格分隔的展开拼音串。
  - **`Shift+Delete` / `Ctrl+K`**：从用户自学习词典中删除当前高亮自造词。
  - **`Ctrl+BackSpace` / `Ctrl+W`**：按音节（或整段辅码）回删；**`Ctrl+U` / `Ctrl+G`** 清空当前编码。
  - **`Ctrl+N` / `Ctrl+P` / `Ctrl+J` / `Tab` / `Shift+Tab`**：前后移动高亮候选；**`-` / `=` / `PageUp` / `PageDown`** 翻页。
  - **顶字选词与智能标点**：候选页外数字键（`0` 或 `7–9`）自动将首选词连同数字一并上屏；数字后的 `.` 与 `:`（如 `3.14`、`12:30`）自动保护为半角符号；中文引号 `“”` 与 `‘’` 自动配对开合。

### 内置斜杠命令与富媒体面板组件
直接输入 `/`（或输入 `=` 进入极速算式模式）即可唤醒富媒体卡片：
- `/calc 2^10 + sqrt(144)`（或 `=100 km to mi`）— 科学计算器、十六进制/二进制转换与单位换算交互卡
- `/bqb [关键词]` — 8 宫格表情包贴纸画廊，支持点击或回车通过 `wl-copy` 一键复制图片至 Wayland 剪贴板
- `/color #4f46e5` — 实时 HEX / RGB / HSL 色彩预览与取色卡片
- `/sys` 与 `/time` — Linux CPU 负载/内存进度条实时监控卡、ISO / Unix 时间戳卡片
- `/schema`、`/ui`、`/plugins` — 方案切换器、面板缩放调节（`88%` / `100%` / `112%`）与插件热重载监控中心

---

## 实测性能与内存/显存占用

测试环境：Linux Wayland（`Hyprland`，AMD Radeon 核显 `llama.cpp` Vulkan 后端 + `Qwen3-0.6B` `Q4_K_M` 量化模型）：

| 指标 / 子系统 | 实测数据 | 底层技术机制 |
| :--- | :--- | :--- |
| **Phase 0 同步响应延迟** | **`< 1 ms`**（中位数 `0.25–0.8 ms`） | 内存音节片段缓存 + SQLite `mmap` K-Best Viterbi (`K=4`) 词图搜索，零 GPU 调用 |
| **高速连打期间 GPU 负载** | **`0 %` GPU**（击键间隔 `< 220 ms`） | `220 ms` `AbortSignal` 停顿防抖在请求发往 `qwen-pinyin.sock` 前直接本地取消 |
| **Phase 1 热态神经网络推理** | **`~177 ms`** | `Qwen3-0.6B` (`Q4_K_M`) Vulkan 核显词表约束混合束搜索解码 |
| **空闲休眠态 GPU 显存 / GTT** | **`0 – 2 MB`** | 空闲满 `120 s` 自动触发 `maybe_hibernate_idle()`（或 `{"op":"sleep"}`）释放全部显存，配合多音节 `warmup` 预唤醒 |
| **休眠态守护进程系统内存 (RSS)** | **`~24 MB`**（热态约 `~468 MB`） | 休眠时彻底卸载模型权重与 KV 缓存，仅保留轻量级 Unix Socket 监听线程 |
| **Wayland `wayland_v2` 光标探测** | **`< 0.5 ms`**（命中行底缓存） | 独立 `wl_event_queue` + `1×1` 全透明 `zwp_input_popup_surface_v2` 表面单次往返探测 |
| **TypeScript 插件热重载耗时** | **`~100 ms`** | `fs.watch` 防抖 + Bun 原生 TypeScript 模块动态热替换 |

---

## 快速开始

### 1. 安装依赖并构建词库
```bash
# 安装 Monorepo 工作区依赖
bun install

# 编译 SQLite 全拼/简拼/模糊音词库与多方案形码辅助码表
bun run build:dicts
```

### 2. 编译原生 C++ 组件（`daemon`、`fcitx5-bridge`、`wayland-overlay`）
```bash
# Tier 3: Qwen3-0.6B llama.cpp Vulkan/CPU 推理守护进程
cmake -B daemon/build -S daemon -DCMAKE_BUILD_TYPE=Release
cmake --build daemon/build -j"$(nproc)"

# Tier 1: Fcitx5 极简通信桥插件 + Wayland v2 光标探测器
cmake -B fcitx5-bridge/build -S fcitx5-bridge -DCMAKE_BUILD_TYPE=Release
cmake --build fcitx5-bridge/build -j"$(nproc)"

# Tier 4: Qt6 LayerShellQt 无边框透明 WebView 候选悬浮窗
cmake -B wayland-overlay/build -S wayland-overlay -DCMAKE_BUILD_TYPE=Release
cmake --build wayland-overlay/build -j"$(nproc)"
```

### 3. 一键部署用户态服务并注册 Fcitx5
```bash
./scripts/install.sh
```
安装脚本会自动备份当前 Fcitx5 配置，部署并启动 `systemd --user` 服务（`qwen-pinyin-daemon.service`、`nexime-core.service`、`nexime-overlay.service`），安装 `/usr/lib/fcitx5/libnexime.so` 并将 `千韵 Nexime` 注册至 Fcitx5 输入法列表。

### 4. 查看运行状态与浏览器调试台
```bash
# 查看四层服务状态、当前方案、词库就绪情况与显存休眠遥测
bun run cli status

# 或直接请求核心诊断接口
curl -s http://127.0.0.1:18990/api/status | jq
```
浏览器打开 **`http://127.0.0.1:18990/playground`** 即可在不影响系统输入焦点的独立沙盒中实时测试双拼切分、观察 `RenderState` 数据流并预览自定义 HTML 插件卡片。

---

## 使用 `@nexime/sdk` 编写热重载插件

只需约 20 行严格类型安全的 TypeScript 即可扩展 Nexime：

```ts
import { definePlugin } from "@nexime/sdk";

export default definePlugin({
  id: "hello_world",
  name: "千韵问候插件",
  translators: [
    {
      name: "hello_sync",
      mode: "sync",
      translate(ctx) {
        if (ctx.rawInput !== "/hi") return [];
        return [
          {
            id: "hi_1",
            text: "你好，千韵 Nexime！✨",
            comment: "插件",
            badges: [{ text: "SDK", tone: "accent" }],
            score: 220,
            source: "hello_world",
          },
        ];
      },
    },
  ],
});
```

将其保存为 `~/.config/nexime/plugins/hello_world.ts`，无需重启任何进程，直接打字输入 `/hi` 即可立即体验！

仓库内置了两个开箱即用的进阶参考插件（[`examples/plugins/`](examples/plugins/)）：
- [`examples/plugins/github_shortcode.ts`](examples/plugins/github_shortcode.ts) — 演示 `Processor` + `Segmentor` + 同步 `Translator` + 交互式 HTML 卡片，支持行内 `:rocket` 短代码与 `/gh` Git 提交规范前缀。
- [`examples/plugins/translate_async.ts`](examples/plugins/translate_async.ts) — 演示支持 `AbortSignal` 取消防抖的异步中英互译插件（`/tr`），内置离线开发者词典并支持无缝对接 LibreTranslate 或兼容 OpenAI 的翻译接口。

---

## 文档导航

- **[docs/PLUGIN_SDK.md](docs/PLUGIN_SDK.md)** — `@nexime/sdk` 完整 TypeScript 类型参考、双阶段执行模型与交互式 HTML 组件开发指南。
- **[PROTOCOL.md](PROTOCOL.md)** — `nexime.sock`、`qwen-pinyin.sock`（`predict` / `warmup` / `sleep`）、`composeGen` 并发控制、`consumedSyllables` 分步选词、`wayland_v2` 光标探测与 `NEXIME:` `LayerShellQt` 几何同步协议规范。
- **[CONTRIBUTING.md](CONTRIBUTING.md)** — 仓库目录结构、快速本地调试流程、自动化测试命令与核心架构不变量。
- **[README.md](README.md)** — Primary English README.

---

## 开源许可

本项目基于 MIT License 开源发布。
