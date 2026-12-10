<div align="center">
  <img src="docs/assets/nexime-icon.svg" alt="千韵折行鹤图标" width="108" height="108" />
  <h1>千韵 NexIME</h1>
  <p><strong>基于 LLM 的开源输入法，上手即用。</strong></p>
  <p><a href="README.en.md">English</a></p>
</div>

千韵仍处于早期开发阶段。安装后可直接用词库打字，本地 AI 模型和联网服务按需配置。

## 主要特性

- **拼音与简繁**：支持全拼和微软、小鹤、自然码等双拼方案，可切换简体或繁体输出。方案与快捷键因平台而异。
- **独立异步候选**：先显示本地词库候选，云拼音、本地 Qwen 或已配置的云端 AI 结果随后显示在独立区域，不挤占主候选的位置。
- **Android 语音输入**：可用系统语音或自备语音 API。NexIME 测试服务仅用于试用，不建议用于日常听写。

## 下载安装

| 平台 | 安装与启用 |
| --- | --- |
| Android 9+ | 安装 APK，打开千韵，按首页提示启用并选择输入法。没有 APK 时，可[从源码构建](#从源码构建)。 |
| Linux（Wayland + Fcitx5） | 安装 [Linux 软件包](#linux-软件包)，或[从源码构建](#从源码构建)后运行 `./desktop/linux/install.sh`。 |
| Windows 10/11（TSF） | 按 [Windows 安装指南](desktop/windows/README.md#installation--uninstallation-on-windows-1011)准备安装目录，以管理员身份运行 `install.ps1`，再按 `Win + Space` 切换到千韵。 |

### Linux 软件包

- **Ubuntu 24.04**：从 [GitHub Releases](https://github.com/jadrens/nexime/releases) 下载与你的架构匹配的 `.deb` 和 `.sha256`；在下载目录运行 `sha256sum -c nexime_*.deb.sha256`、`sudo apt install ./nexime_*.deb`。另需安装 [Bun](https://bun.sh/docs/installation)。Debian 13 或 Ubuntu 26.04 请在目标发行版上[构建自己的包](package/linux/deb/README.md)，不要跨版本混装。
- **Arch Linux**：本仓库提供 [AUR 格式的 PKGBUILD](package/linux/aur/nexime-git)，无需等到发布到 AUR。克隆本仓库，进入 `package/linux/aur/nexime-git`，安装 `base-devel` 和 `git` 后，按 [AGENTS.md](AGENTS.md) 在 cgroup v2 限额内运行 `makepkg -si`。

在 Wayland 图形会话内，以桌面用户身份执行（不要加 `sudo`），然后重启 Fcitx5 并在配置里添加 NexIME：

```sh
systemctl --user daemon-reload
systemctl --user enable --now nexime-core.service nexime-overlay.service
```

软件包不含 GGUF 权重。需要本地 AI 时，安装 `curl` 后运行 `nexime-download-model`（驰笔版可另用 `nexime-download-model chiboard`）。守护进程还需要 `pinyin_lexicon.sqlite` 和 `typo_graph.json`，请将已有文件放到同一数据目录（默认 `~/.local/share/nexime/`），再运行 `systemctl --user enable --now qwen-pinyin-daemon.service`。

基础词库可从 Rime Ice 生成：运行 `bun run /usr/lib/nexime/scripts/dicts/build_dicts.ts --rime-dir /path/to/rime-ice`，然后重启 `nexime-core.service`。运行 `nexime-cli settings` 打开设置。

## 配置

- **方案与简繁**：Android 可以长按键盘底行的语言键切换；Linux 可在 Fcitx5 的 NexIME 设置中调整；Windows 见[配置说明](desktop/windows/README.md#data--configuration-paths)。
- **云拼音与 AI**：Android 在设置中搜索「云拼音」或「双行候选」；Linux 可运行 `bun run cli settings` 打开设置。云拼音和云端 AI 是不同功能；不想联网时，分别检查相应开关。
- **Android 语音**：打开「设置 → 剪贴板与语音」，在「语音识别引擎」选择「自备服务」并填写凭据。也可以选择「系统语音」。`exapi.jadren.cn` 是测试服务，不保证可用性；自备服务失败时，应用可能回退到测试服务。

### Android 自备语音服务

额度以各服务商控制台为准。下表描述千韵的接入方式，不代表服务商所有接口。

| 服务 | 识别方式 | 需要填写 |
| --- | --- | --- |
| [科大讯飞](https://www.xfyun.cn/doc/asr/voicedictation/API.html) | 流式 | App ID、API Key、API Secret |
| [Cloudflare Workers AI](https://developers.cloudflare.com/ai-gateway/usage/websockets-api/realtime-api/#speech-to-text-stt) | 流式 | 账户 ID、AI Gateway 名称、API Token |
| [腾讯云 ASR](https://cloud.tencent.com/document/product/1093/48982) | 流式 | App ID、Secret ID、Secret Key |
| [Azure Speech](https://learn.microsoft.com/azure/ai-services/speech-service/) | 流式 | 资源密钥、区域 |
| [Cartesia](https://docs.cartesia.ai/api-reference/stt/websocket) | 流式 | API Key（普通话使用默认 `ink-preview` 模型） |
| [Google Cloud STT](https://cloud.google.com/speech-to-text/docs/reference/rest/v1/speech/recognize) | 松手后识别（REST） | API Key |
| [Deepgram](https://developers.deepgram.com/reference/speech-to-text/listen-streaming) | 流式 | API Key |
| [AssemblyAI](https://www.assemblyai.com/docs/api-reference/streaming-api/universal-streaming) | 流式 | API Key |
| [Speechmatics](https://docs.speechmatics.com/api-ref/realtime-transcription-websocket) | 流式 | API Key |

## 本地模型

[Hugging Face 模型仓库](https://huggingface.co/jadrens/nexime-qwen3-0.6b-pinyin)提供 Qwen3-0.6B 的 GGUF 权重。普通词库输入不需要下载模型。

- **Android**：在设置里搜索「本地模型」，在线下载或导入 GGUF。一般拼音可用[四方案 10% Q4_K_M](https://huggingface.co/jadrens/nexime-qwen3-0.6b-pinyin/resolve/main/qwen3-0.6b-v3-4scheme-10pct-q4_k_m.gguf)。
- **桌面**：可下载[四方案 5% Q4_K_M](https://huggingface.co/jadrens/nexime-qwen3-0.6b-pinyin/resolve/main/qwen3-0.6b-v3-4scheme-5pct-q4_k_m.gguf)或[驰笔 5% Q4_K_M](https://huggingface.co/jadrens/nexime-qwen3-0.6b-pinyin/resolve/main/qwen3-0.6b-v3-chiboard-5pct-q4_k_m.gguf)。模型路径和方案匹配见模型卡及各平台文档。

## 从源码构建

先阅读[开发文档](docs/DEVELOPMENT.md)准备依赖，并按 [AGENTS.md](AGENTS.md) 在 cgroup v2 限额内构建：CPU 配额为逻辑核心数 × 80%，内存上限为 80%。

- **Android**：在 `android/` 下按[构建说明](docs/DEVELOPMENT.md#43-android-工程编译与测试)运行 Gradle 的 `assembleDebug`，APK 位于 `android/app/build/outputs/apk/debug/app-debug.apk`。默认构建不内置 GGUF。
- **Linux**：在仓库根目录运行 `bun install`，构建设置面板（`bun run build:ui`）并准备词库（`bun run build:dicts`）。将 `fcitx5-bridge` 和 `wayland-overlay` 分别构建到各自的 `build/` 目录；需要本地 Qwen 时，另建 [`daemon`](docs/DEVELOPMENT.md#44-c-推理守护进程-daemon)。然后运行安装脚本。
- **Windows**：在 Linux 上运行 `./desktop/windows/scripts/build-windows.sh`，将生成的 `dist/windows/` 复制到 Windows。工具链与词库准备见 [Windows 构建说明](desktop/windows/README.md#cross-compilation-on-linux)。

开发参考：[Android 架构](docs/ANDROID_ARCHITECTURE.md) · [插件 SDK](docs/PLUGIN_SDK.md) · [通信协议](PROTOCOL.md) · [参与贡献](CONTRIBUTING.md)

## 隐私

本地词库组句和本地 Qwen 推理无需联网。使用云拼音时，拼音会发送给云拼音供应商；使用云端 AI 时，相关输入或上下文可能发送给所配置的服务；联网语音识别会发送录音。如需离线使用，请关闭云端功能，并停用联网语音识别。详见[安全与隐私说明](SECURITY.md)。

## 许可证

代码使用 [GPL-3.0-or-later](LICENSE)。Hugging Face 上的模型权重按 [CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/) 提供，详见模型卡。
