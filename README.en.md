<div align="center">
  <img src="docs/assets/nexime-icon.svg" alt="NexIME origami crane icon" width="108" height="108" />
  <h1>NexIME (千韵)</h1>
  <p><strong>An open-source, LLM-powered input method that works out of the box.</strong></p>
  <p><a href="README.md">简体中文</a></p>
</div>

NexIME is in early development. You can type with the dictionary right after installation; local AI models and online services are optional.

## Features

- **Pinyin and script conversion:** Use full Pinyin or a Shuangpin layout such as Microsoft, Xiaohe, or Ziranma. Output can be Simplified or Traditional Chinese. Layouts and shortcuts vary by platform.
- **Separate asynchronous candidates:** Dictionary candidates show up first. Cloud Pinyin, local Qwen, or configured cloud AI results can appear in a separate area without displacing them.
- **Android voice input:** Use system recognition or your own speech API. The NexIME test service is for evaluation, not everyday dictation.

## Installation

| Platform | Install and enable |
| --- | --- |
| Android 9+ | Install the APK, open NexIME, and follow the setup prompts to enable and select the keyboard. If you do not have an APK, [build one from source](#build-from-source). |
| Linux (Wayland + Fcitx5) | Install a [Linux package](#linux-packages), or [build from source](#build-from-source) and run `./desktop/linux/install.sh`. |
| Windows 10/11 (TSF) | Prepare the files using the [Windows installation guide](desktop/windows/README.md#installation--uninstallation-on-windows-1011). Run `install.ps1` as administrator, then use `Win + Space` to select NexIME. |

### Linux packages

- **Ubuntu 24.04:** Download the matching `.deb` and `.sha256` from [GitHub Releases](https://github.com/jadrens/nexime/releases), then run `sha256sum -c nexime_*.deb.sha256` and `sudo apt install ./nexime_*.deb`. Install [Bun](https://bun.sh/docs/installation) separately. For Debian 13 or Ubuntu 26.04, [build the package](package/linux/deb/README.md) on the target distro instead.
- **Arch Linux:** Clone this repository and enter `package/linux/aur/nexime-git`. With `base-devel` and `git` installed, run `makepkg -si` under the cgroup limits in [AGENTS.md](AGENTS.md). The recipe can be used directly; it is not published to the AUR.

As your desktop user in the Wayland session (without `sudo`), run `systemctl --user daemon-reload` then `systemctl --user enable --now nexime-core.service nexime-overlay.service`. Restart Fcitx5 and add NexIME in its configuration.

Model weights are not bundled. For local AI, install `curl` and run `nexime-download-model` (optionally also `nexime-download-model chiboard`). The daemon also needs an existing `pinyin_lexicon.sqlite` and `typo_graph.json` in the same data directory (default `~/.local/share/nexime/`). Then run `systemctl --user enable --now qwen-pinyin-daemon.service`.

To generate the basic dictionary from Rime Ice, run `bun run /usr/lib/nexime/scripts/dicts/build_dicts.ts --rime-dir /path/to/rime-ice` and restart `nexime-core.service`. Run `nexime-cli settings` to open settings.

## Settings

- **Layout and output script:** On Android, long-press the bottom-row language key. On Linux, use the NexIME settings in Fcitx5. See the [Windows settings guide](desktop/windows/README.md#data--configuration-paths) for Windows.
- **Cloud Pinyin and AI:** Search Android settings for Cloud Pinyin or the two-row candidate option. On Linux, run `bun run cli settings`. Cloud Pinyin and cloud AI have separate controls; check both if you want offline input.
- **Android voice:** Under **Settings → Clipboard & Voice**, select your own provider as the recognition engine and enter your credentials, or choose system recognition. The `exapi.jadren.cn` test service is not guaranteed to be available. If your provider fails, the app may fall back to the test service.

### Android speech providers

Check each provider's dashboard for quotas. The table describes the API used by NexIME.

| Provider | Recognition | Credentials |
| --- | --- | --- |
| [iFLYTEK](https://www.xfyun.cn/doc/asr/voicedictation/API.html) | Streaming | App ID, API key, API secret |
| [Cloudflare Workers AI](https://developers.cloudflare.com/ai-gateway/usage/websockets-api/realtime-api/#speech-to-text-stt) | Streaming | Account ID, AI Gateway name, API token |
| [Tencent Cloud ASR](https://cloud.tencent.com/document/product/1093/48982) | Streaming | App ID, Secret ID, Secret Key |
| [Azure Speech](https://learn.microsoft.com/azure/ai-services/speech-service/) | Streaming | Resource key and region |
| [Cartesia](https://docs.cartesia.ai/api-reference/stt/websocket) | Streaming | API key (use the default `ink-preview` model for Mandarin) |
| [Google Cloud STT](https://cloud.google.com/speech-to-text/docs/reference/rest/v1/speech/recognize) | On release (REST) | API key |
| [Deepgram](https://developers.deepgram.com/reference/speech-to-text/listen-streaming) | Streaming | API key |
| [AssemblyAI](https://www.assemblyai.com/docs/api-reference/streaming-api/universal-streaming) | Streaming | API key |
| [Speechmatics](https://docs.speechmatics.com/api-ref/realtime-transcription-websocket) | Streaming | API key |

## Local models

Download Qwen3-0.6B GGUF weights from the [Hugging Face model repository](https://huggingface.co/jadrens/nexime-qwen3-0.6b-pinyin). Dictionary-based typing does not require a model download.

- **Android:** Open the local model settings to download or import a GGUF file. For ordinary Pinyin, use the [four-layout 10% Q4_K_M model](https://huggingface.co/jadrens/nexime-qwen3-0.6b-pinyin/resolve/main/qwen3-0.6b-v3-4scheme-10pct-q4_k_m.gguf).
- **Desktop:** Choose the [four-layout 5% Q4_K_M model](https://huggingface.co/jadrens/nexime-qwen3-0.6b-pinyin/resolve/main/qwen3-0.6b-v3-4scheme-5pct-q4_k_m.gguf) or the [Chiboard 5% Q4_K_M model](https://huggingface.co/jadrens/nexime-qwen3-0.6b-pinyin/resolve/main/qwen3-0.6b-v3-chiboard-5pct-q4_k_m.gguf). See the model card and platform docs for paths and compatible layouts.

## Build from source

See the [development guide](docs/DEVELOPMENT.md) for prerequisites and [AGENTS.md](AGENTS.md) for the required cgroup v2 limits: CPU quota of 80% per logical core and a memory cap of 80%.

- **Android:** Follow the [Android build instructions](docs/DEVELOPMENT.md#43-android-工程编译与测试) and run Gradle's `assembleDebug` task in `android/`. The APK is at `android/app/build/outputs/apk/debug/app-debug.apk`. The default build does not bundle a GGUF model.
- **Linux:** At the repository root, run `bun install`, build the settings UI (`bun run build:ui`), and prepare the dictionaries (`bun run build:dicts`). Build `fcitx5-bridge` and `wayland-overlay` in their respective `build/` directories, then run the installer. For local Qwen, also build the [daemon](docs/DEVELOPMENT.md#44-c-推理守护进程-daemon).
- **Windows:** On Linux, run `./desktop/windows/scripts/build-windows.sh` and copy `dist/windows/` to Windows. See the [Windows build guide](desktop/windows/README.md#cross-compilation-on-linux) for toolchains and dictionaries.

Developer references: [Android architecture](docs/ANDROID_ARCHITECTURE.md) · [Plugin SDK](docs/PLUGIN_SDK.md) · [Wire protocol](PROTOCOL.md) · [Contributing](CONTRIBUTING.md)

## Privacy

Dictionary composition and local Qwen inference work offline. Cloud Pinyin sends Pinyin queries to its provider. Cloud AI may send relevant input or context to the configured service, and online speech recognition sends recorded audio. For offline use, switch off cloud features and avoid online speech recognition. See the [security and privacy policy](SECURITY.md).

## License

The source code is licensed under [GPL-3.0-or-later](LICENSE). Model weights on Hugging Face are distributed under [CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/); see the model card.
