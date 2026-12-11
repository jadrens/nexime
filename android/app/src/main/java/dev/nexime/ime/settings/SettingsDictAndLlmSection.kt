package dev.nexime.ime

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.core.view.WindowCompat
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.SoftwareKeyboardController
import dev.nexime.ime.SettingsActivity.*
import kotlinx.coroutines.CoroutineScope

internal fun SettingsScreenScope.buildCorrectionAndDictSections(): List<SettingsSectionEntry> = listOf(
    // ==================== CATEGORY 3: 纠错与词库 ====================
    SettingsSectionEntry(
        id = "llm_suggest",
        categories = setOf(SettingsCategoryTab.CORRECTION_DICT),
        title = "网络联想词与云输入",
        titleEn = "Cloud Suggestions & AI",
        titleJa = "クラウド予測とAI",
        icon = NeximeIcons.Globe,
        keywords = "双行 异步 云拼音 ai two row 网络联想词 热词 百度 谷歌 wifi llm 续写 大模型 deepseek qwen 通义 ollama siliconflow 硅基流动 openai gemini api key url"
    ) {
        Gm3SectionCard(title = tr("网络联想词与云输入", "Cloud Suggestions & AI", "クラウド予測とAI"), icon = NeximeIcons.Globe) {
            Gm3SwitchRow(
                title = if (BuildConfig.OFFLINE) tr("双行候选", "Two-row candidates", "候補の二段表示") else "AI 与云拼音独立轨道（双行候选）",
                icon = NeximeIcons.TwoRowSplit,
                subtitle = if (BuildConfig.OFFLINE) tr("本地模型的异步候选单独显示", "Show local model suggestions on a separate row", "ローカルモデルの候補を別の段に表示")
                else "默认开启：第一行固定显示本地词库候选，第二行独立异步承载云拼音与 AI 推理结果，彻底防止点击瞬间候选跳变",
                checked = twoRowCandidateMode,
                onCheckedChange = onToggleTwoRowCandidateMode
            )

            if (BuildConfig.OFFLINE) {
                Text(stringResource(R.string.offline_network_features_unavailable), color = cs.onSurfaceVariant, fontSize = 12.sp)
                return@Gm3SectionCard
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            Gm3SwitchRow(
                title = "网络联想词与云拼音",
                icon = NeximeIcons.Globe,
                subtitle = "联网获取实时热词、新地名与网络联想词；隐身与密码模式自动关闭，不上传上下文",
                checked = cloudSuggestionsEnabled,
                onCheckedChange = onToggleCloudSuggestions
            )

            if (cloudSuggestionsEnabled) {
                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

                Text(
                    text = "云端联想引擎",
                    color = cs.onSurfaceVariant,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    CloudProvider.entries.forEach { provider ->
                        Gm3PresetChip(
                            label = provider.label,
                            active = cloudProvider == provider.id,
                            onClick = { onSelectCloudProvider(provider.id) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

                Gm3SwitchRow(
                    title = "仅在 Wi-Fi 下联网",
                    icon = NeximeIcons.Globe,
                    subtitle = "关闭移动数据下的云端请求以节省流量",
                    checked = cloudWifiOnly,
                    onCheckedChange = onToggleCloudWifiOnly
                )
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            Gm3SwitchRow(
                title = "通用 LLM 句后智能续写 (API)",
                icon = SettingsIcons.Sparkle,
                subtitle = "输入上屏后，调用 OpenAI 兼容通用大模型 API，结合上下文智能预测下一词/短语；严格遵守无痕与密码模式保护",
                checked = llmSuggestEnabled,
                onCheckedChange = onToggleLlmSuggestEnabled
            )

            if (llmSuggestEnabled) {
                var showLlmApiKey by remember { mutableStateOf(false) }
                val normalizedPreviewUrl = LlmNextWordEngine.normalizeChatCompletionsUrl(llmSuggestBaseUrl)
                val isUrlInvalid = llmSuggestBaseUrl.isNotBlank() && normalizedPreviewUrl == null

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "快速填充预设接口",
                        color = cs.onSurfaceVariant,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                    if (voiceApiKey.isNotBlank()) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(cs.secondaryContainer)
                                .border(0.8.dp, cs.primary.copy(alpha = 0.5f), RoundedCornerShape(50))
                                .clickable(onClick = onCrossFillLlmFromVoice)
                                .padding(horizontal = 9.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = "复用语音 API Key/地址",
                                color = cs.onSecondaryContainer,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    LLM_API_PRESETS.forEach { preset ->
                        val isPresetActive = if (preset.baseUrl.isEmpty()) {
                            llmSuggestBaseUrl.isBlank()
                        } else {
                            llmSuggestBaseUrl.trim().trimEnd('/')
                                .equals(preset.baseUrl.trimEnd('/'), ignoreCase = true)
                        }
                        Gm3PresetChip(
                            label = preset.label,
                            active = isPresetActive,
                            onClick = { onSelectLlmPreset(preset.baseUrl, preset.model) }
                        )
                    }
                }

                OutlinedTextField(
                    value = llmSuggestBaseUrl,
                    onValueChange = onUpdateLlmSuggestBaseUrl,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    label = { Text("API Base URL 或完整接口地址", fontSize = 11.5.sp) },
                    leadingIcon = { SettingsLeadingIcon(NeximeIcons.Globe) },
                    placeholder = { Text(LlmNextWordEngine.DEFAULT_BASE_URL, fontSize = 12.sp) },
                    isError = isUrlInvalid,
                    supportingText = {
                        val hint = when {
                            isUrlInvalid -> "公网地址仅支持 https://，局域网/本机支持 http://"
                            normalizedPreviewUrl != null -> "实际请求：$normalizedPreviewUrl"
                            else -> "请填写 OpenAI 兼容接口地址或点击上方预设"
                        }
                        Text(text = hint, fontSize = 10.5.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Next
                    ),
                    singleLine = true
                )

                OutlinedTextField(
                    value = llmSuggestModel,
                    onValueChange = onUpdateLlmSuggestModel,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    label = { Text("Model", fontSize = 11.5.sp) },
                    leadingIcon = { SettingsLeadingIcon(SettingsIcons.Sparkle) },
                    placeholder = { Text(LlmNextWordEngine.DEFAULT_MODEL, fontSize = 12.sp) },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Ascii,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Next
                    ),
                    singleLine = true
                )

                OutlinedTextField(
                    value = llmSuggestApiKey,
                    onValueChange = onUpdateLlmSuggestApiKey,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    label = { Text("API Key（本地 Ollama 可留空）", fontSize = 11.5.sp) },
                    leadingIcon = { SettingsLeadingIcon(NeximeIcons.LockClosed) },
                    placeholder = { Text("sk-...", fontSize = 12.sp) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = { focusManager.clearFocus() }
                    ),
                    visualTransformation = if (showLlmApiKey) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        Text(
                            text = if (showLlmApiKey) "隐藏" else "显示",
                            color = cs.primary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { showLlmApiKey = !showLlmApiKey }
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                )

                val canTestLlm = !llmTestBusy &&
                    normalizedPreviewUrl != null &&
                    llmSuggestModel.isNotBlank()

                if (!canTestLlm && !llmTestBusy) {
                    Text(
                        text = if (llmSuggestBaseUrl.isBlank() || normalizedPreviewUrl == null) {
                            "请点击上方预设填入地址，或输入有效的自定义 API URL"
                        } else {
                            "请填写模型名称 (Model)"
                        },
                        color = cs.onSurfaceVariant,
                        fontSize = 11.sp
                    )
                }

                FilledTonalButton(
                    onClick = onTestLlmConnection,
                    enabled = canTestLlm,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp)
                ) {
                    Icon(
                        imageVector = SettingsIcons.Sparkle,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (llmTestBusy) "正在测试连接..." else "测试连接",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                llmTestResult?.let { (ok, message) ->
                    Text(
                        text = message,
                        color = if (ok) cs.primary else cs.error,
                        fontSize = 12.sp,
                        lineHeight = 16.sp
                    )
                }
            }
        }
    },

    SettingsSectionEntry(
        id = "typo_fuzzy",
        categories = setOf(SettingsCategoryTab.CORRECTION_DICT),
        title = "纠错与模糊音",
        titleEn = "Correction & Fuzzy Pinyin",
        titleJa = "補正・あいまい音",
        icon = NeximeIcons.SpellCheck,
        keywords = "纠错 邻键 容错 模糊音 fuzzy 前后鼻音 平翘舌 z zh c ch s sh l n f h r l an ang en eng in ing ian iang uan uang"
    ) {
        Gm3SectionCard(title = tr("纠错与模糊音", "Correction & Fuzzy Pinyin", "補正・あいまい音"), icon = NeximeIcons.SpellCheck) {
            Gm3SwitchRow(
                title = "邻键容错",
                icon = NeximeIcons.SpellCheck,
                subtitle = "中英文自动纠错与邻键容错",
                checked = typoTolerant,
                onCheckedChange = onToggleTypo
            )

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            Gm3SwitchRow(
                title = "模糊音",
                icon = NeximeIcons.Translate,
                subtitle = "按需启用声母与前后鼻音模糊匹配",
                checked = fuzzyConfig.enabled,
                onCheckedChange = { enabled ->
                    onUpdateFuzzyConfig(fuzzyConfig.copy(enabled = enabled))
                }
            )

            if (fuzzyConfig.enabled) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    fuzzyRows.forEach { rowSpecs ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            rowSpecs.forEach { spec ->
                                val active = spec.isChecked(fuzzyConfig)
                                Gm3PresetChip(
                                    label = spec.label,
                                    active = active,
                                    onClick = { onUpdateFuzzyConfig(spec.toggle(fuzzyConfig)) },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            if (rowSpecs.size < 3) {
                                Spacer(modifier = Modifier.weight((3 - rowSpecs.size).toFloat()))
                            }
                        }
                    }
                }
            }
        }
    },

    SettingsSectionEntry(
        id = "shortcuts",
        categories = setOf(SettingsCategoryTab.CORRECTION_DICT),
        title = "自定义快捷短语",
        titleEn = "Text Shortcuts",
        titleJa = "テキストショートカット",
        icon = NeximeIcons.InlineText,
        keywords = "快捷短语 快捷码 编码展开 个人词典 缩写 yx shortcut"
    ) {
        Gm3SectionCard(
            title = tr("自定义快捷短语", "Text Shortcuts", "テキストショートカット"),
            icon = NeximeIcons.InlineText,
            defaultExpanded = false
        ) {
            Text(
                text = "输入快捷码时自动在候选栏置顶展开对应短语（如 yx → 邮箱）",
                color = cs.onSurfaceVariant,
                fontSize = 12.sp
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = shortcutKeyDraft,
                    onValueChange = { if (it.length <= 24) shortcutKeyDraft = it },
                    modifier = Modifier.weight(0.36f),
                    shape = RoundedCornerShape(12.dp),
                    label = { Text("快捷码", fontSize = 11.5.sp) },
                    leadingIcon = { SettingsLeadingIcon(NeximeIcons.EnglishModeAbc) },
                    placeholder = { Text("yx", fontSize = 12.sp) },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Ascii,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Next
                    ),
                    singleLine = true
                )
                OutlinedTextField(
                    value = shortcutExpDraft,
                    onValueChange = { if (it.length <= 256) shortcutExpDraft = it },
                    modifier = Modifier.weight(0.64f),
                    shape = RoundedCornerShape(12.dp),
                    label = { Text("展开短语", fontSize = 11.5.sp) },
                    leadingIcon = { SettingsLeadingIcon(NeximeIcons.QuickPhrases) },
                    placeholder = { Text("me@example.com", fontSize = 12.sp) },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Text,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            if (shortcutKeyDraft.trim().isNotEmpty() && shortcutExpDraft.trim().isNotEmpty()) {
                                onAddShortcut(shortcutKeyDraft, shortcutExpDraft)
                                shortcutKeyDraft = ""
                                shortcutExpDraft = ""
                                focusManager.clearFocus()
                            }
                        }
                    ),
                    singleLine = true
                )
            }
            val canAddShortcut = shortcutKeyDraft.trim().isNotEmpty() && shortcutExpDraft.trim().isNotEmpty()
            Button(
                onClick = {
                    onAddShortcut(shortcutKeyDraft, shortcutExpDraft)
                    shortcutKeyDraft = ""
                    shortcutExpDraft = ""
                },
                enabled = canAddShortcut,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp)
            ) {
                Icon(
                    imageVector = NeximeIcons.PlusAdd,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("添加快捷短语", fontWeight = FontWeight.SemiBold)
            }

            if (userShortcuts.isNotEmpty()) {
                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    userShortcuts.forEach { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(cs.surfaceVariant.copy(alpha = 0.65f))
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(cs.primaryContainer)
                                    .padding(horizontal = 8.dp, vertical = 3.dp)
                            ) {
                                Text(
                                    text = item.shortcut,
                                    color = cs.onPrimaryContainer,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )
                            }
                            Text(
                                text = item.expansion,
                                color = cs.onSurface,
                                fontSize = 13.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .clickable { onRemoveShortcut(item.shortcut) },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = NeximeIcons.DeleteTrash,
                                    contentDescription = "删除短语 ${item.shortcut}",
                                    tint = cs.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            } else {
                Text(
                    text = "暂无已保存的快捷短语",
                    color = cs.onSurfaceVariant.copy(alpha = 0.75f),
                    fontSize = 12.sp
                )
            }
        }
    },

    SettingsSectionEntry(
        id = "dict_manage",
        categories = setOf(SettingsCategoryTab.CORRECTION_DICT),
        title = "词库管理",
        titleEn = "Dictionary Management",
        titleJa = "辞書管理",
        icon = NeximeIcons.DictBook,
        keywords = "词库 外部词库 外挂词库 rime txt scel yaml zip 细胞词库 个人词频 学习词频 屏蔽 恢复 迁移 备份 dictionary blocked backup migration gboard"
    ) {
        Gm3SectionCard(title = tr("词库管理", "Dictionary Management", "辞書管理"), icon = NeximeIcons.DictBook) {
            if (!sqlitePresent) {
                Text(
                    text = tr(
                        "完整词库不可用，当前使用基础词库，候选可能较少。",
                        "The full dictionary is unavailable. The basic dictionary may offer fewer candidates.",
                        "完全版の辞書を利用できません。基本辞書では候補が少なくなることがあります。"
                    ),
                    color = cs.onSurfaceVariant,
                    fontSize = 12.sp
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                DICT_FORMAT_BADGES.forEach { ext ->
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(cs.surfaceVariant)
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = ext,
                            color = cs.onSurfaceVariant,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            // External dictionary row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "外部词库",
                        color = cs.onSurface,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "$externalDictCount 条",
                        color = cs.onSurfaceVariant,
                        fontSize = 12.sp
                    )
                }
                Button(
                    onClick = onImportExternalDict,
                    enabled = !isDictBusy,
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Icon(
                        imageVector = NeximeIcons.UploadImport,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(if (isDictBusy) "导入中" else "导入", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    onClick = { showClearExternalDictConfirm = true },
                    enabled = !isDictBusy,
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Icon(
                        imageVector = NeximeIcons.DeleteTrash,
                        contentDescription = clearExternalDictCd,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }

            if (dictImportStatus.isNotEmpty()) {
                Text(
                    text = dictImportStatus,
                    color = cs.primary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            personalDictionaryMigration()

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            // User learned words row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "个人词频",
                        color = cs.onSurface,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "$userDictCount 条",
                        color = cs.onSurfaceVariant,
                        fontSize = 12.sp
                    )
                }
                FilledTonalButton(
                    onClick = { showClearUserDictConfirm = true },
                    enabled = !isDictBusy,
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Icon(
                        imageVector = NeximeIcons.DeleteTrash,
                        contentDescription = clearUserDictCd,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("清空", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
            }

            if (blockedWords.isNotEmpty()) {
                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "已屏蔽词条 (${blockedWords.size})",
                        color = cs.onSurface,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "点击 × 恢复提示",
                        color = cs.onSurfaceVariant,
                        fontSize = 11.5.sp
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    blockedWords.forEach { word ->
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(cs.surfaceVariant)
                                .border(0.8.dp, cs.outlineVariant.copy(alpha = 0.6f), RoundedCornerShape(50))
                                .semantics(mergeDescendants = true) {
                                    role = Role.Button
                                    contentDescription = "恢复提示 $word"
                                }
                                .clickable { onUnblockWord(word) }
                                .padding(start = 10.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = word,
                                color = cs.onSurface,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1
                            )
                            Icon(
                                imageVector = NeximeIcons.CloseX,
                                contentDescription = null,
                                tint = cs.onSurfaceVariant,
                                modifier = Modifier.size(13.dp)
                            )
                        }
                    }
                }
            }
        }
    },

    SettingsSectionEntry(
        id = "neural_engine",
        categories = setOf(SettingsCategoryTab.CORRECTION_DICT),
        title = "神经引擎与模型权重",
        titleEn = "Neural Engine & Model Weights",
        titleJa = "ニューラルエンジンとモデル重み",
        icon = SettingsIcons.Sparkle,
        keywords = "神经引擎 模型 权重 下载 导入 gguf qwen3 jni 本地模型 离线大模型 neural weights download import cdn chiboard"
    ) {
        val uiLang = currentUiLang()
        var customUrlExpanded by remember { mutableStateOf(false) }
        var customModelUrl by remember { mutableStateOf("") }
        var pendingDeleteModel by remember { mutableStateOf<InstalledGgufModel?>(null) }
        val activeMainModel = remember(installedGgufModels) {
            installedGgufModels.firstOrNull { it.slot == GgufModelSlot.PINYIN_MAIN && it.isSelectedForSlot }
        }
        val activeChiboardModel = remember(installedGgufModels) {
            installedGgufModels.firstOrNull { it.slot == GgufModelSlot.CHIBOARD && it.isSelectedForSlot }
        }

        pendingDeleteModel?.let { toDelete ->
            AlertDialog(
                onDismissRequest = { pendingDeleteModel = null },
                title = {
                    Text(
                        tr("删除本地模型？", "Delete Local Model?", "ローカルモデルを削除しますか？"),
                        fontWeight = FontWeight.SemiBold
                    )
                },
                text = {
                    Text(
                        tr(
                            "确定删除「${toDelete.displayTitle(uiLang)}」（${toDelete.fileName}，${toDelete.sizeMb} MB）？删除后可随时重新下载或导入。",
                            "Delete \"${toDelete.displayTitle(uiLang)}\" (${toDelete.fileName}, ${toDelete.sizeMb} MB)? You can re-download or import it anytime.",
                            "「${toDelete.displayTitle(uiLang)}」（${toDelete.fileName}・${toDelete.sizeMb} MB）を削除しますか？いつでも再取得できます。"
                        )
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            pendingDeleteModel = null
                            onDeleteGgufModel(toDelete)
                        }
                    ) {
                        Text(tr("删除", "Delete", "削除"), color = cs.error, fontWeight = FontWeight.SemiBold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingDeleteModel = null }) {
                        Text(tr("取消", "Cancel", "キャンセル"))
                    }
                }
            )
        }

        Gm3SectionCard(
            title = tr("神经引擎与模型权重", "Neural Engine & Model Weights", "ニューラルエンジンとモデル重み"),
            icon = SettingsIcons.Sparkle
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Gm3StatusBadge(
                    label = "JNI",
                    ready = jniLoaded,
                    modifier = Modifier.weight(1f)
                )
                Gm3StatusBadge(
                    label = tr("词库", "Dict", "辞書"),
                    ready = sqlitePresent,
                    modifier = Modifier.weight(1f)
                )
                Gm3StatusBadge(
                    label = if (ggufPresent) "${ggufSizeMb}MB" else "GGUF",
                    ready = ggufPresent,
                    modifier = Modifier.weight(1.1f)
                )
                if (chiboardGgufPresent) {
                    Gm3StatusBadge(
                        label = tr("驰笔 ${chiboardGgufSizeMb}M", "Chiboard ${chiboardGgufSizeMb}M", "Chiboard ${chiboardGgufSizeMb}M"),
                        ready = true,
                        modifier = Modifier.weight(1.2f)
                    )
                }
            }

            // 0. Clear Active Model Summary Banner
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(
                        if (activeMainModel != null || activeChiboardModel != null) {
                            cs.primaryContainer.copy(alpha = 0.55f)
                        } else {
                            cs.surfaceVariant.copy(alpha = 0.5f)
                        }
                    )
                    .border(
                        width = 1.dp,
                        color = if (activeMainModel != null || activeChiboardModel != null) {
                            cs.primary.copy(alpha = 0.45f)
                        } else {
                            cs.outlineVariant.copy(alpha = 0.45f)
                        },
                        shape = RoundedCornerShape(14.dp)
                    )
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = if (activeMainModel != null || activeChiboardModel != null) {
                            NeximeIcons.CheckCircle
                        } else {
                            SettingsIcons.Sparkle
                        },
                        contentDescription = null,
                        tint = if (activeMainModel != null || activeChiboardModel != null) cs.primary else cs.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = tr("当前已选模型", "Currently Selected Model", "現在選択中のモデル"),
                        color = cs.onSurface,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (activeMainModel != null) {
                    Text(
                        text = tr(
                            "通用主模型：${activeMainModel.displayTitle(uiLang)}（${activeMainModel.sizeMb} MB）",
                            "General: ${activeMainModel.displayTitle(uiLang)} (${activeMainModel.sizeMb} MB)",
                            "汎用メイン：${activeMainModel.displayTitle(uiLang)}（${activeMainModel.sizeMb} MB）"
                        ),
                        color = cs.onPrimaryContainer,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = activeMainModel.fileName,
                        color = cs.onSurfaceVariant,
                        fontSize = 10.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                } else {
                    Text(
                        text = if (BuildConfig.OFFLINE) {
                            tr("通用主模型：未安装", "General: Not installed", "汎用メイン：未導入")
                        } else tr(
                            "通用主模型：未安装（请从下方下载或导入本地 GGUF）",
                            "General: Not installed (download or import a local GGUF below)",
                            "汎用メイン：未導入（下からダウンロードまたはインポート）"
                        ),
                        color = cs.onSurfaceVariant,
                        fontSize = 11.5.sp
                    )
                }
                if (activeChiboardModel != null) {
                    Text(
                        text = tr(
                            "驰笔整句模型：${activeChiboardModel.displayTitle(uiLang)}（${activeChiboardModel.sizeMb} MB）",
                            "Chiboard: ${activeChiboardModel.displayTitle(uiLang)} (${activeChiboardModel.sizeMb} MB)",
                            "Chiboard：${activeChiboardModel.displayTitle(uiLang)}（${activeChiboardModel.sizeMb} MB）"
                        ),
                        color = cs.onPrimaryContainer,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // 1. Installed Local Models List (select / switch / delete)
            if (installedGgufModels.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = tr(
                            "本地已安装模型 (${installedGgufModels.size})",
                            "Installed Local Models (${installedGgufModels.size})",
                            "ローカル導入済みモデル (${installedGgufModels.size})"
                        ),
                        color = cs.onSurface,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = tr("点击切换当前模型", "Tap to switch", "タップで切替"),
                        color = cs.onSurfaceVariant,
                        fontSize = 11.sp
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    installedGgufModels.forEach { model ->
                        val isSelected = model.isSelectedForSlot
                        val slotTag = when (model.slot) {
                            GgufModelSlot.PINYIN_MAIN -> tr("通用", "General", "汎用")
                            GgufModelSlot.CHIBOARD -> tr("驰笔整句", "Chiboard", "Chiboard")
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(13.dp))
                                .background(
                                    if (isSelected) cs.primaryContainer.copy(alpha = 0.72f)
                                    else cs.surfaceVariant.copy(alpha = 0.45f)
                                )
                                .border(
                                    width = if (isSelected) 1.25.dp else 0.8.dp,
                                    color = if (isSelected) cs.primary else cs.outlineVariant.copy(alpha = 0.45f),
                                    shape = RoundedCornerShape(13.dp)
                                )
                                .clickable(enabled = !isGgufBusy && !isSelected) {
                                    onSelectGgufModel(model)
                                }
                                .padding(horizontal = 11.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(if (isSelected) cs.primary else cs.secondaryContainer)
                                            .padding(horizontal = 6.dp, vertical = 1.5.dp)
                                    ) {
                                        Text(
                                            text = slotTag,
                                            color = if (isSelected) cs.onPrimary else cs.onSecondaryContainer,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1
                                        )
                                    }
                                    Text(
                                        text = model.displayTitle(uiLang),
                                        color = if (isSelected) cs.onPrimaryContainer else cs.onSurface,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                }
                                Text(
                                    text = "${model.fileName} · ${model.sizeMb} MB",
                                    color = if (isSelected) {
                                        cs.onPrimaryContainer.copy(alpha = 0.78f)
                                    } else {
                                        cs.onSurfaceVariant
                                    },
                                    fontSize = 10.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            if (isSelected) {
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(cs.primary)
                                        .padding(horizontal = 9.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Icon(
                                        imageVector = NeximeIcons.CheckDone,
                                        contentDescription = selectedCd,
                                        tint = cs.onPrimary,
                                        modifier = Modifier.size(13.dp)
                                    )
                                    Text(
                                        text = tr("当前已选", "Selected", "選択中"),
                                        color = cs.onPrimary,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1
                                    )
                                }
                            } else {
                                FilledTonalButton(
                                    onClick = { onSelectGgufModel(model) },
                                    enabled = !isGgufBusy,
                                    shape = RoundedCornerShape(18.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 3.dp)
                                ) {
                                    Text(
                                        text = tr("启用", "Use", "使用"),
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }

                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .clickable(enabled = !isGgufBusy) { pendingDeleteModel = model },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = NeximeIcons.DeleteTrash,
                                    contentDescription = tr("删除 ${model.fileName}", "Delete ${model.fileName}", "${model.fileName} を削除"),
                                    tint = cs.onSurfaceVariant,
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                        }
                    }
                }
            }

            // 2. Local file import (always supported, preserves filename & auto-selects)
            if (ggufPresent) {
                FilledTonalButton(
                    onClick = onImportGguf,
                    enabled = !isGgufBusy,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Icon(
                        imageVector = NeximeIcons.UploadImport,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        if (isGgufBusy) tr("处理中...", "Working...", "処理中...")
                        else tr("导入本地 GGUF 模型文件", "Import Local GGUF Model File", "ローカル GGUF モデルをインポート"),
                        fontWeight = FontWeight.Medium
                    )
                }
            } else {
                Button(
                    onClick = onImportGguf,
                    enabled = !isGgufBusy,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Icon(
                        imageVector = NeximeIcons.UploadImport,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        if (isGgufBusy) tr("处理中...", "Working...", "処理中...")
                        else tr("导入本地 GGUF 权重", "Import Local GGUF Weight", "ローカル GGUF 重みをインポート"),
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            if (BuildConfig.OFFLINE) {
                Text(stringResource(R.string.offline_import_model), color = cs.onSurfaceVariant, fontSize = 12.sp)
                if (importStatus.isNotEmpty()) {
                    Text(importStatus, color = cs.primary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
                return@Gm3SectionCard
            }

            // 3. Online CDN weight download presets (https://file.koi.ci/d/cdn/)
            Text(
                text = tr("在线下载权重（官方 CDN）", "Download Weights Online (Official CDN)", "重みをオンラインダウンロード（公式CDN）"),
                color = cs.onSurface,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = tr(
                    "直接从 file.koi.ci CDN 下载量化模型并自动校验安装，下载后可在上方列表随时切换。",
                    "Download quantized GGUF weights from file.koi.ci CDN with automatic verification and switch anytime above.",
                    "file.koi.ci CDN から量子化 GGUF モデルを直接ダウンロードし、上のリストからいつでも切り替えられます。"
                ),
                color = cs.onSurfaceVariant,
                fontSize = 11.5.sp,
                lineHeight = 16.sp
            )

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                GgufModelCatalog.PRESETS.forEach { preset ->
                    val isThisDownloading = isGgufBusy && activeGgufDownloadId == preset.id
                    val installedMatch = installedGgufModels.firstOrNull {
                        it.fileName.equals(preset.targetFileName, ignoreCase = true)
                    }
                    val isPresetActive = installedMatch?.isSelectedForSlot == true
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                if (isPresetActive) cs.primaryContainer.copy(alpha = 0.45f)
                                else cs.surfaceVariant.copy(alpha = 0.42f)
                            )
                            .border(
                                width = if (isThisDownloading || isPresetActive) 1.2.dp else 1.dp,
                                color = when {
                                    isThisDownloading -> cs.primary
                                    isPresetActive -> cs.primary.copy(alpha = 0.75f)
                                    else -> cs.outlineVariant.copy(alpha = 0.45f)
                                },
                                shape = RoundedCornerShape(14.dp)
                            )
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = preset.title(uiLang),
                                    color = cs.onSurface,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 2
                                )
                                Text(
                                    text = "${preset.desc(uiLang)} · ${preset.sizeMb} MB",
                                    color = cs.onSurfaceVariant,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp
                                )
                            }
                            when {
                                isThisDownloading -> {
                                    OutlinedButton(
                                        onClick = onCancelGgufDownload,
                                        shape = RoundedCornerShape(20.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                    ) {
                                        Text(tr("取消", "Cancel", "キャンセル"), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                                isPresetActive -> {
                                    Row(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(50))
                                            .background(cs.primary)
                                            .padding(horizontal = 9.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                                    ) {
                                        Icon(
                                            imageVector = NeximeIcons.CheckDone,
                                            contentDescription = selectedCd,
                                            tint = cs.onPrimary,
                                            modifier = Modifier.size(13.dp)
                                        )
                                        Text(
                                            text = tr("已启用", "Active", "使用中"),
                                            color = cs.onPrimary,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                }
                                installedMatch != null -> {
                                    FilledTonalButton(
                                        onClick = { onSelectGgufModel(installedMatch) },
                                        enabled = !isGgufBusy,
                                        shape = RoundedCornerShape(20.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                    ) {
                                        Text(
                                            tr("启用", "Use", "使用"),
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                }
                                else -> {
                                    FilledTonalButton(
                                        onClick = { onDownloadGgufPreset(preset) },
                                        enabled = !isGgufBusy,
                                        shape = RoundedCornerShape(20.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                    ) {
                                        Text(
                                            tr("下载", "Download", "取得"),
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                }
                            }
                        }

                        if (isThisDownloading) {
                            val progress = ggufDownloadProgress
                            if (progress != null) {
                                LinearProgressIndicator(
                                    progress = { progress },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(3.dp))
                                )
                            } else {
                                LinearProgressIndicator(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(3.dp))
                                )
                            }
                        }
                    }
                }
            }

            // 3. Optional custom download URL
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { customUrlExpanded = !customUrlExpanded }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = tr("自定义链接下载 GGUF", "Download GGUF from Custom URL", "カスタム URL から GGUF をダウンロード"),
                    color = cs.primary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = if (customUrlExpanded) "▲" else "▼",
                    color = cs.primary,
                    fontSize = 11.sp
                )
            }

            if (customUrlExpanded) {
                OutlinedTextField(
                    value = customModelUrl,
                    leadingIcon = { SettingsLeadingIcon(NeximeIcons.Globe) },
                    onValueChange = { customModelUrl = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !isGgufBusy,
                    placeholder = {
                        Text(
                            text = GgufModelCatalog.PRESETS.first().url,
                            fontSize = 11.5.sp
                        )
                    },
                    label = {
                        Text(tr("GGUF 直链地址 (http/https)", "Direct GGUF URL (http/https)", "GGUF 直リンク URL (http/https)"), fontSize = 12.sp)
                    },
                    shape = RoundedCornerShape(12.dp)
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val isCustomDownloading = isGgufBusy && activeGgufDownloadId == "custom_url"
                    if (isCustomDownloading) {
                        OutlinedButton(
                            onClick = onCancelGgufDownload,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(20.dp)
                        ) {
                            Text(tr("取消下载", "Cancel Download", "ダウンロードをキャンセル"), fontWeight = FontWeight.SemiBold)
                        }
                    } else {
                        Button(
                            onClick = { onDownloadGgufUrl(customModelUrl) },
                            enabled = !isGgufBusy && customModelUrl.isNotBlank(),
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(20.dp)
                        ) {
                            Text(tr("从链接下载并安装", "Download & Install from URL", "URL からダウンロードして導入"), fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                if (isGgufBusy && activeGgufDownloadId == "custom_url") {
                    val progress = ggufDownloadProgress
                    if (progress != null) {
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                        )
                    }
                }
            }

            if (importStatus.isNotEmpty()) {
                Text(
                    text = importStatus,
                    color = cs.primary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    },

    SettingsSectionEntry(
        id = "plugins_center",
        categories = setOf(SettingsCategoryTab.CORRECTION_DICT, SettingsCategoryTab.SCHEMA_LAYOUT),
        title = "跨端插件与共用设置窗口",
        titleEn = "Cross-Platform Plugins & Shared Settings",
        titleJa = "クロスプラットフォーム拡張と共通設定",
        icon = NeximeIcons.AppsGrid,
        keywords = "插件 plugin 跨端 js nexplugin quickjs webview sdk 扩展 脚本 共用设置 桌面 windows linux settings 签名"
    ) {
        CrossPlatformPluginCenterCard()
    }
)
