# Android 输入法对标评分

对标项目（GPL-3.0，Android，基于 librime / Xime 2.8.5）。
本文件由定期评审维护：每次在顶部追加一份带日期的评分卡，并更新下方记录的 SHA。
对标项目与 NexIME 同为 GPL-3.0；如复用代码，须按许可证保留版权与出处说明。

- **Last reviewed comparison commit:** `6ed9d3bda951e6226933b1d933a03bc106e5c6d3`（2026-12-13，`feat(键盘): 「已忘记…撤销」提示支持左右滑走 (#985)`）
- **Last reviewed NexIME main:** `4b0af1150cf1587bc4f6151909f0f14e412fe49b`（2026-12-12）
- **Last scorecard date:** 2026-12-14

---

## 2026-12-14 评分卡

**范围**：对标项目 `28f52811` → `6ed9d3bd`（3 个提交，2026-12-13）；NexIME main 自 `4b0af115`（2026-12-12）起无新增代码提交。
**视角**：在意观感（克制、无 AI 风渐变 / emoji 装饰）和顺手程度的日常用户。

### 对标项目本期变化

- `4ce33f5f` 修复在线模型目录（`store/models/index.yaml`）：整句模型改为列出内置的 `v10d-dr5pro`（`.lm` + `.vocab` + 6 层树注意力重排 `.onnx`），移除只有 `.lm` 的旧版 `v10d`，防止 1.16.11 在 Wi-Fi 下自动更新时覆盖掉重排模型。
- `a1ec4678` 数字后标点自动半角补上中文冒号「：」（`DigitSeparatorGuess.kt`、`ImeTextCommit.kt`、`SettingsSearch.kt`）：输入时间 `12:30` 保留半角 `:`，后续输入汉字、空格或回车时自动改回全角「：」，再点一次同键只改不加，紧接退格可撤回半角。
- `6ed9d3bd` 「已忘记…撤销」提示条支持左右滑走（`KeyboardView.kt`、`ImeKeyRouter.kt`、`ForgetUndoLayerTest.kt`）：48 dp 水平阈值，仅用 `graphicsLayer` 平移、不淡出、不拦截下方按键，滑走只收起提示而不撤销已删结果。
- 均为打磨与修复，各维度分数不变。

### NexIME 本期变化

- 自 2026-12-12 评分卡以来，`android/` 无新增代码提交。
- 对照本期对标细节：NexIME 在 `ImeSystemLogic.kt`（`resolveChineseSmartPunctuation`）已支持数字后「。」「：」转半角及二次点击还原全角（`12:30`、`1:` + `：` → `1：`），但尚未在后续输入非数字或回车时自动改回全角；删候选撤销条尚不支持左右滑走收起。

### 评分（1–10）

| 维度 | 对标项目 | NexIME | 依据 |
| --- | --- | --- | --- |
| 输入准确度与候选 | 9 | 7 | 对标项目修复模型目录（`4ce33f5f`，`store/models/index.yaml`），避免 Wi-Fi 自动把 `v10d-dr5pro` 降级为无重排的 `v10d`。NexIME 本期无解码改动，`PhaseZeroSentenceReplayTest.kt` 仍无首选率门禁。 |
| 打字延迟与稳定性 | 8 | 7 | 对标项目撤销提示滑走仅改 `graphicsLayer` 平移（`6ed9d3bd`，`KeyboardView.kt`），不触发重测重排。NexIME 本期无改动，仍缺每键耗时回归门禁。 |
| 手写 | 9 | 6 | 两边本期均无改动。NexIME 已有半屏 / 全屏与工具栏入口（`HandwritingPanel.kt`），识别仍为无上下文重排的几何模板（`GeometricHandwritingRecognizer.kt`）。 |
| 语音输入 | 9 | 6 | 两边本期均无改动。NexIME 仍依赖系统 `SpeechRecognizer` 或在线接口（`voice/SpeechProviders.kt`），无内置离线模型。 |
| 布局与语言 | 9 | 7 | 对标项目数字后自动半角补上中文冒号并支持后续非数字自动还原全角（`a1ec4678`，`DigitSeparatorGuess.kt`）。NexIME 已有数字后「。」「：」转半角与二次点击还原（`ImeSystemLogic.kt`），缺后续非数字自动还原及 14 键 / 仓颉 / 注音等布局。 |
| 设置体验与观感 | 7 | 8 | 对标项目同步更新设置文案与搜索索引（`a1ec4678`，`LayoutDisplaySettingsScreen.kt`、`SettingsSearch.kt`）。NexIME 七类线框图标与克制动效整体仍更清爽，仅「特色功能速览」卡片（`SettingsOnboardingAndSchemaSection.kt`）略显营销感。 |
| 隐私与离线 | 9 | 8 | 两边本期均无改动，均有 `offline` flavor；NexIME 仍缺本地离线语音。 |
| 词库管理 | 9 | 7 | 对标项目为删候选撤销条补上左右滑走收起（`6ed9d3bd`，`ForgetUndoLayerTest.kt`），另有查词与排名页。NexIME 已有删候选撤销与独立备份，仍缺查词 / 排名解释页。 |
| 上手引导 | 8 | 7 | 对标项目修复模型目录版本一致性（`4ce33f5f`），减少自动更新误伤。NexIME 可选模型与词库的下载引导仍偏弱。 |
| **合计** | **77** | **63** | |

### NexIME 最该借鉴的 3 项（只取思路）

1. **用词组模型重排手写结果**：把 `GeometricHandwritingRecognizer.kt` 的 top-N 交给现有 Phase 0 词典 / bigram 重排，并结合光标前文（参考 `51aeca8a`），无需新模型。工作量：约 2–3 天。
2. **首选率与每键耗时回归门禁**：在 `ImeQuantitativeBenchmarkTest.kt` / `PhaseZeroSentenceReplayTest.kt` 加固定公开测试集，首选率下降或 p95 每键耗时超阈值时让 CI 失败。工作量：约 2 天。
3. **查词 / 候选解释页**：词卡展示来源词库、权重和各方案排名，支持删除 / 恢复 / 加短语（参考 `a68c8216`），补齐候选排序可解释性。工作量：约 3 天。

次要备选：完善 `resolveChineseSmartPunctuation`（`ImeSystemLogic.kt`），数字后转半角的 `.` / `:` 在后续输入汉字、空格或回车时自动改回全角并支持退格撤回（参考 `a1ec4678`，约 1 天）；为删候选撤销条加左右滑走收起（参考 `6ed9d3bd`，约 0.5 天）；删掉「特色功能速览」卡片（约 0.5 天）。

---

## 2026-12-12 评分卡

**范围**：对标项目 `8e963567` → `28f52811`（v1.16.11，2 个功能提交）；NexIME main `c504d44` → `9d9edc27`（26 个提交，Android 0.7.3）。
**视角**：在意观感（克制、无 AI 风渐变 / emoji 装饰）和顺手程度的日常用户。

### 对标项目本期变化

- `76736856` 修复固定键盘容器首帧宽度为 0 时唤起崩溃（稳定性）。
- `bcc61104` 手机 ZIP 恢复时自动识别按键配置备份和跨端 JSON 备份，分别恢复（用户不必先选对入口）。
- 本期没有新功能，分数不变。

### NexIME 本期变化

- 设置：分成七类，配线框图标和详情页（`370cd67c`、`9a888caa`、`1ef599b7`）；加入克制的转场动效（`43a43735`）；重做键盘布局设置页（`7f51b6a7`，`settings/SettingsKeyboardLayoutSection.kt`）。
- 多语言界面：en / zh-CN / zh-TW / ja 字符串全部抽取，并加 lint 与审计检查（`28751f73`）；可单独选择界面语言（`fbbe47f2`，`UiLocale.kt`）。
- 手写：半屏 / 全屏两种模式（`3d694b30`），工具栏一键进入（`27526c8e`），自动上屏改走共享候选路径（`57b6351f`，`ui/panels/HandwritingPanel.kt`）。
- 按键反馈：带衰减的振动和合成按键音（`37dd619b`，`KeyFeedback.kt`）。
- 布局：123 键可改为打开数字键盘（`e590d8f7`）；英文单词 / 字母模式并入 123 长按（`3a2c8cbb`）；**移除了笔画输入面板**（`969e9807`），五笔 86 保留。
- 工具栏：菜单改成横向滚动，可自定义，固定的工具菜单已恢复（`05250d87`、`9d9edc27`、`ui/panels/ToolbarToolsPanel.kt`）。
- 备份：剪贴板备份和个人词库备份分开设置（`231a0512`）。
- 更正上期：NexIME 在 `c504d44` 已有设置搜索（`SettingsScreenScaffold.kt` 中的 `matchesSettingsSearch`），上期写成「没有」是错的；删候选也已可撤销（`ce9d7d5` 的撤销提示）。

### 评分（1–10）

| 维度 | 对标项目 | NexIME | 依据 |
| --- | --- | --- | --- |
| 输入准确度与候选 | 9 | 7 | 对标项目本期没有改动排序。NexIME 本期没有改动解码；`PhaseZeroSentenceReplayTest.kt` 只做按键回放，仍没有首选率门禁。 |
| 打字延迟与稳定性 | 8 | 7 | 对标项目修复了首帧零宽崩溃（`76736856`）。NexIME 本期没有改动延迟；CI 缓存 Robolectric（`bd266ce8`），测试更稳。 |
| 手写 | 9 | 6（+1） | 对标项目：中 / 英 / 日 / LaTeX 连写，结果按上下文重排（`51aeca8a`）。NexIME：新增半屏 / 全屏和工具栏入口（`3d694b30`、`27526c8e`），用起来顺手多了；识别仍是几何模板（`GeometricHandwritingRecognizer.kt`），不看上下文。 |
| 语音输入 | 9 | 6 | 对标项目本期没有改动。NexIME 只本地化了语音模块（`voice/*`），仍没有内置离线模型。 |
| 布局与语言 | 9 | 7 | 对标项目：14 键、五笔 86/98、笔画、仓颉、注音，10 余种语言。NexIME：多了数字键盘选项（`e590d8f7`），但去掉了笔画面板（`969e9807`），两者抵消。 |
| 设置体验与观感 | 7 | 8（+1） | 对标项目：选项多，信息密度高。NexIME：七类线框图标、详情页和克制的动效（`370cd67c`、`43a43735`），界面完整支持四种语言（`28751f73`），按键反馈可调（`37dd619b`）；还剩「特色功能速览」卡片（`SettingsOnboardingAndSchemaSection.kt`）有营销腔。 |
| 隐私与离线 | 9 | 8 | 两边本期都没有改动。NexIME 有 `offline` flavor，但没有本地语音。 |
| 词库管理 | 9 | 7 | 对标项目：恢复时自动识别备份类型（`bcc61104`），另有查词页（`a68c8216`）。NexIME：剪贴板和词库备份分开（`231a0512`），仍没有查词 / 排名视图。 |
| 上手引导 | 8 | 7 | 对标项目本期没有改动。NexIME 可选界面语言（`fbbe47f2`）对非中文用户有帮助，但可选组件（模型、词库）的引导仍偏弱。 |
| **合计** | **77** | **63**（+2） | |

### NexIME 最该借鉴的 3 项（只取思路）

1. **用词组模型重排手写结果**：手写入口已经顺手，下一步把几何识别的 top-N 交给 Phase 0 词典 / bigram 重排，并参考光标前文（对标提交 `51aeca8a`）。不需要新模型。工作量：约 2–3 天。
2. **首选率与每键耗时回归门禁**：在 `ImeQuantitativeBenchmarkTest.kt` / `PhaseZeroSentenceReplayTest.kt` 上加固定测试集（公开对话语料，只打分不训练）；首选率下降或 p95 每键耗时超出阈值时让 CI 失败。工作量：约 2 天。
3. **查词 / 候选解释页**：一张词卡显示来源词库、权重和在各方案下的排名，可以删除、恢复、加短语（参考 `a68c8216`）。删候选撤销已经有了，补上这一页就能回答「为什么这样排」。工作量：约 3 天。

次要备选：只留一个「恢复备份」入口，按文件内容自动判断是词库还是剪贴板备份（参考 `bcc61104`，约 0.5 天）；给键盘宿主加首帧零宽测量的单测（参考 `76736856`，约 0.5 天）；删掉「特色功能速览」卡片（约 0.5 天）。

---

## 2026-12-11 评分卡（首次基线）

**范围**：首次建档，无历史 SHA。对标项目取 2026-12-08 → 2026-12-10（v1.16.9、v1.16.10，约 60 个提交）；NexIME 取 main `c504d44` 的 `android/`。
**视角**：在意观感（克制、无 AI 风渐变 / emoji 装饰）和顺手程度的日常用户。

### 对标项目近期变化（摘要）

- 整句：`92728fdc` 全布局（九键 / 14 键 / 26 键 / 双拼）离线整句词组模型 + 树注意力神经重排；`49499977` 未登录高权重词按整词计分。
- 辅助码：`b1c4593d` 形码 / 笔画 / 声调与触发方式解耦，逐码退格；`9b2b91cc` 双拼句中直接辅助。
- 语音：`0b0e3a6e` 本地流式识别 + 可选在线 AI 定稿校正；`fcf9283a` 英文术语保护、防截短校验。
- 手写：`51aeca8a` 手写结果过词组模型并按光标前文排序；`6fac04ec` 连写合字 / 并排切分；`fef29036` 可选外部识别插件（默认关）。
- 布局 / 手势：`a6713105` 自适应单手、平板分体保护；`0faa4759` 单手模式开关；`8cc8f837` / `641e1f04` 九键滑行实时显词。
- 设置：`fd7cdac8` 存储空间分类清理、反馈入口、设置搜索翻译；`7c81cb45` 设置搜索索引 + 全页覆盖率单测门禁；`4ef5a50d` 合并七组相似设置。
- 词库：`a68c8216` 查词页改版（词卡显示权重、各键盘排名，可删 / 恢复 / 加短语）；`dbd2e7c2` 单字词频与五笔简码排序修正。
- 细节：`767126e9` 删候选 3 秒内可撤销；`975b7d9d` 删除键连删后下滑撤回；`0b13dfac` 工具栏长按快捷项。

### 评分（1–10）

| 维度 | 对标项目 | NexIME | 依据 |
| --- | --- | --- | --- |
| 输入准确度与候选 | 9 | 7 | 对标项目：雾凇词库 + 自训整句模型（`92728fdc`），README 称首选率有回归门禁。NexIME：Phase 0 Viterbi（`engine/PhaseZeroSentenceDecoder.kt`）+ `rime_base_words.sqlite.gz`，有分段回退（`efb6115`），但缺首选率基准门禁。 |
| 打字延迟与稳定性 | 8 | 7 | 对标项目：部署耗时分段日志、超 60 s 记录堆栈（`e6ee9d57`、`ba050a31`），逐键防抖修复（`e6ce3cfa`）。NexIME：纯 JVM 解码，LLM 异步不阻塞，后台缓存设上限（`5dc85b5`）；有 `ImeQuantitativeBenchmarkTest.kt`，但没有每键耗时回归门槛。 |
| 手写 | 9 | 5 | 对标项目：中 / 英 / 日 / LaTeX 连写，S Pen，词组模型重排（`51aeca8a`）。NexIME：几何模板识别（`engine/GeometricHandwritingRecognizer.kt`、`assets/handwriting/*.bin.gz`，约 1.1 MB），单字为主，不按上下文重排。 |
| 语音输入 | 9 | 6 | 对标项目：内置 SenseVoice 离线，可选 Paraformer 流式，AI 定稿（`0b0e3a6e`）。NexIME：系统 SpeechRecognizer + 自带接口（`voice/SpeechProviders.kt`、`SettingsModelsAndPrefs.kt` 预设 Whisper / SenseVoice 在线），带缓冲重试（`ee34f63`）；没有内置离线模型。 |
| 布局与语言 | 9 | 7 | 对标项目：6 种双拼 + 自建、14 键、五笔 86/98、仓颉、注音，10 余种语言键盘。NexIME：全拼 / 双拼（`ShuangpinDecoder.kt`）、T9（`T9PinyinEngine.kt`）、五笔 86（`engine/WubiAndStrokeEngine.kt`）、日语罗马字（`engine/JapaneseRomajiEngine.kt`）、LaTeX 键盘；无 14 键、五笔 98、仓颉 / 注音，欧洲语言很少。 |
| 设置体验与观感 | 7 | 7 | 对标项目：功能极多，靠设置搜索兜底（`7c81cb45`），刚合并相似项（`4ef5a50d`），信息密度仍偏高。NexIME：近期精简（`64fccf9`、`21d1e6e`）并复用真键盘预览（`SettingsLiveKeyboardPreview.kt`），整体克制；但仍有「特色功能速览」这类营销式卡片，也没有设置搜索。 |
| 隐私与离线 | 9 | 8 | 对标项目：`assembleOffline` 从清单移除 INTERNET，模型可全部离线。NexIME：同样有 `offline` flavor（`android/app/build.gradle.kts`），无痕 / 密码模式自动关云端（`SettingsDictAndLlmSection.kt`）；但离线时没有本地语音。 |
| 词库管理 | 9 | 7 | 对标项目：TXT / 搜狗 / QQ / Rime 导入，分类词库，查词页可看权重和各键盘排名（`a68c8216`）。NexIME：`data/ExternalDictImporter.kt` 支持 `.scel` / zip / Rime yaml，有用户词典；但没有「这个词为什么排第几」的查词与排名视图。 |
| 上手引导 | 8 | 7 | 对标项目：按设备推荐配置、`SetupGuidePlan.kt` 下载引导，轻量 / 完整两种包。NexIME：`ImeOnboardingAndSandboxCard`（启用状态 + 输入测试）简洁好用；可选组件（模型、词库）的引导较弱。 |
| **合计** | **77** | **61** | |

### NexIME 最该借鉴的 3 项（只取思路）

1. **词组模型重排手写与语音结果**：把手写 top-N 和语音 n-best 交给现有 Phase 0 词典 / bigram 重排，并参考光标前文（对标提交 `51aeca8a`）。手写这一项短板最大，而且不需要新模型。工作量：约 2–3 天。
2. **首选率与每键耗时回归门禁**：在 `ImeQuantitativeBenchmarkTest.kt` 上加固定测试集（公开对话语料，只打分不训练），首选率下降或 p95 每键耗时超阈值就让 CI 失败（对标项目 README「选词用固定测试集检查」）。工作量：约 2 天。
3. **查词 / 候选解释页 + 删候选可撤销**：一张词卡显示来源词库、权重、在各方案下的排名，并支持删除 / 恢复 / 加短语；长按删候选后给 3 秒撤销条（参考 `a68c8216`、`767126e9`）。用户最常抱怨「乱排序」，这页能直接回答。工作量：约 3 天。

次要备选：设置搜索 + 覆盖率单测（`7c81cb45`，约 2 天）；内置离线流式 ASR（sherpa-onnx 级别，约 1–2 周，需权衡 APK 体积）。
