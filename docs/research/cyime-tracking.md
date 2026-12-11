# CyIME 跟踪与对标评分

上游：[Cyletix/CyIME](https://github.com/Cyletix/CyIME)（GPL-3.0，Android，基于 librime / Xime 2.8.5）。
本文件由定期评审维护：每次在顶部追加一份带日期的评分卡，并更新下方记录的 SHA。
CyIME 与 NexIME 同为 GPL-3.0：下文只借鉴思路；若复用代码，须保留 CyIME 版权与出处说明。

- **Last reviewed CyIME commit:** `8e963567284bd78b400c31dfe154b7a1940decfa`（2026-12-10，`chore(版本): 1.16.10`）
- **Last reviewed NexIME main:** `c504d4485958c36c124ba1ecbaf7792fa8628c32`（2026-12-10）
- **Last scorecard date:** 2026-12-11

---

## 2026-12-11 评分卡（首次基线）

**范围**：首次建档，无历史 SHA。CyIME 取 2026-12-08 → 2026-12-10（v1.16.9、v1.16.10，约 60 个提交）；NexIME 取 main `c504d44` 的 `android/`。
**视角**：在意观感（克制、无 AI 风渐变 / emoji 装饰）和顺手程度的日常用户。

### CyIME 近期变化（摘要）

- 整句：`92728fdc` 全布局（九键 / 14 键 / 26 键 / 双拼）离线整句词组模型 + 树注意力神经重排；`49499977` 未登录高权重词按整词计分。
- 辅助码：`b1c4593d` 形码 / 笔画 / 声调与触发方式解耦，逐码退格；`9b2b91cc` 双拼句中直接辅助。
- 语音：`0b0e3a6e` 本地流式识别 + 可选在线 AI 定稿校正；`fcf9283a` 英文术语保护、防截短校验。
- 手写：`51aeca8a` 手写结果过词组模型并按光标前文排序；`6fac04ec` 连写合字 / 并排切分；`fef29036` 可选外部识别插件（默认关）。
- 布局 / 手势：`a6713105` 自适应单手、平板分体保护；`0faa4759` 单手模式开关；`8cc8f837` / `641e1f04` 九键滑行实时显词。
- 设置：`fd7cdac8` 存储空间分类清理、反馈入口、设置搜索翻译；`7c81cb45` 设置搜索索引 + 全页覆盖率单测门禁；`4ef5a50d` 合并七组相似设置。
- 词库：`a68c8216` 查词页改版（词卡显示权重、各键盘排名，可删 / 恢复 / 加短语）；`dbd2e7c2` 单字词频与五笔简码排序修正。
- 细节：`767126e9` 删候选 3 秒内可撤销；`975b7d9d` 删除键连删后下滑撤回；`0b13dfac` 工具栏长按快捷项。

### 评分（1–10）

| 维度 | CyIME | NexIME | 依据 |
| --- | --- | --- | --- |
| 输入准确度与候选 | 9 | 7 | CyIME：雾凇词库 + 自训整句模型（`92728fdc`），README 称首选率有回归门禁。NexIME：Phase 0 Viterbi（`engine/PhaseZeroSentenceDecoder.kt`）+ `rime_base_words.sqlite.gz`，有分段回退（`efb6115`），但缺首选率基准门禁。 |
| 打字延迟与稳定性 | 8 | 7 | CyIME：部署耗时分段日志、超 60 s 记录堆栈（`e6ee9d57`、`ba050a31`），逐键防抖修复（`e6ce3cfa`）。NexIME：纯 JVM 解码，LLM 异步不阻塞，后台缓存设上限（`5dc85b5`）；有 `ImeQuantitativeBenchmarkTest.kt`，但没有每键耗时回归门槛。 |
| 手写 | 9 | 5 | CyIME：中 / 英 / 日 / LaTeX 连写，S Pen，词组模型重排（`51aeca8a`）。NexIME：几何模板识别（`engine/GeometricHandwritingRecognizer.kt`、`assets/handwriting/*.bin.gz`，约 1.1 MB），单字为主，不按上下文重排。 |
| 语音输入 | 9 | 6 | CyIME：内置 SenseVoice 离线，可选 Paraformer 流式，AI 定稿（`0b0e3a6e`）。NexIME：系统 SpeechRecognizer + 自带接口（`voice/SpeechProviders.kt`、`SettingsModelsAndPrefs.kt` 预设 Whisper / SenseVoice 在线），带缓冲重试（`ee34f63`）；没有内置离线模型。 |
| 布局与语言 | 9 | 7 | CyIME：6 种双拼 + 自建、14 键、五笔 86/98、仓颉、注音，10 余种语言键盘。NexIME：全拼 / 双拼（`ShuangpinDecoder.kt`）、T9（`T9PinyinEngine.kt`）、五笔 86（`engine/WubiAndStrokeEngine.kt`）、日语罗马字（`engine/JapaneseRomajiEngine.kt`）、LaTeX 键盘；无 14 键、五笔 98、仓颉 / 注音，欧洲语言很少。 |
| 设置体验与观感 | 7 | 7 | CyIME：功能极多，靠设置搜索兜底（`7c81cb45`），刚合并相似项（`4ef5a50d`），信息密度仍偏高。NexIME：近期精简（`64fccf9`、`21d1e6e`）并复用真键盘预览（`SettingsLiveKeyboardPreview.kt`），整体克制；但仍有「特色功能速览」这类营销式卡片，也没有设置搜索。 |
| 隐私与离线 | 9 | 8 | CyIME：`assembleOffline` 从清单移除 INTERNET，模型可全部离线。NexIME：同样有 `offline` flavor（`android/app/build.gradle.kts`），无痕 / 密码模式自动关云端（`SettingsDictAndLlmSection.kt`）；但离线时没有本地语音。 |
| 词库管理 | 9 | 7 | CyIME：TXT / 搜狗 / QQ / Rime 导入，分类词库，查词页可看权重和各键盘排名（`a68c8216`）。NexIME：`data/ExternalDictImporter.kt` 支持 `.scel` / zip / Rime yaml，有用户词典；但没有「这个词为什么排第几」的查词与排名视图。 |
| 上手引导 | 8 | 7 | CyIME：按设备推荐配置、`SetupGuidePlan.kt` 下载引导，轻量 / 完整两种包。NexIME：`ImeOnboardingAndSandboxCard`（启用状态 + 输入测试）简洁好用；可选组件（模型、词库）的引导较弱。 |
| **合计** | **77** | **61** | |

### NexIME 最该借鉴的 3 项（只取思路）

1. **词组模型重排手写与语音结果**：把手写 top-N 和语音 n-best 交给现有 Phase 0 词典 / bigram 重排，并参考光标前文（参考 CyIME `51aeca8a`）。手写这一项短板最大，而且不需要新模型。工作量：约 2–3 天。
2. **首选率与每键耗时回归门禁**：在 `ImeQuantitativeBenchmarkTest.kt` 上加固定测试集（公开对话语料，只打分不训练），首选率下降或 p95 每键耗时超阈值就让 CI 失败（参考 CyIME README「选词用固定测试集检查」）。工作量：约 2 天。
3. **查词 / 候选解释页 + 删候选可撤销**：一张词卡显示来源词库、权重、在各方案下的排名，并支持删除 / 恢复 / 加短语；长按删候选后给 3 秒撤销条（参考 `a68c8216`、`767126e9`）。用户最常抱怨「乱排序」，这页能直接回答。工作量：约 3 天。

次要备选：设置搜索 + 覆盖率单测（`7c81cb45`，约 2 天）；内置离线流式 ASR（sherpa-onnx 级别，约 1–2 周，需权衡 APK 体积）。
