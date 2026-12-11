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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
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
import androidx.compose.ui.semantics.heading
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

@Composable
internal fun VoiceEnginePicker(selectedMode: String, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val current = VOICE_BACKEND_OPTIONS.firstOrNull { it.first == selectedMode } ?: VOICE_BACKEND_OPTIONS.first()
    Box(Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
            SettingsLeadingIcon(NeximeIcons.TuneSliders)
            Spacer(Modifier.width(8.dp))
            Text(text = current.second, modifier = Modifier.weight(1f))
            SettingsLeadingIcon(NeximeIcons.ChevronDown)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            for ((id, label) in VOICE_BACKEND_OPTIONS) {
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = {
                        expanded = false
                        onSelect(id)
                    }
                )
            }
        }
    }
}

@Composable
private fun ExapiSettings() {
    val context = LocalContext.current
    val prefs = remember(context) {
        context.getSharedPreferences(NeximeInputMethodService.PREFS_NAME, Context.MODE_PRIVATE)
    }
    var apiKey by remember(context) { mutableStateOf(ExapiVoiceSettings.readKey(context)) }
    var channel by remember(prefs) { mutableStateOf(prefs.getString(ExapiVoiceSettings.CHANNEL, "").orEmpty()) }
    var channels by remember { mutableStateOf(ExapiVoiceSettings.fallbackChannels) }
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        channels = withContext(Dispatchers.IO) { ExapiVoiceSettings.channels() }
    }
    Text(
        "exapi.jadren.cn 仅供测试，不保证可用性。录音将发送至该服务进行识别；如果请求受限，可能改用你已配置的自备服务。日常使用建议配置自己的语音 API。",
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = 12.sp,
        lineHeight = 17.sp
    )
    OutlinedTextField(
        value = apiKey,
        onValueChange = {
            apiKey = it
            ExapiVoiceSettings.writeKey(context, it.trim())
        },
        label = { Text("NexIME API 密钥（可选）") },
        leadingIcon = { SettingsLeadingIcon(NeximeIcons.LockClosed) },
        modifier = Modifier.fillMaxWidth(),
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        singleLine = true
    )
    Box {
        TextButton(onClick = { expanded = true }) {
            Text("识别渠道：${ExapiVoiceSettings.channelLabel(channel)}")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            for (option in (listOf("") + channels + channel).distinct()) {
                DropdownMenuItem(
                    text = { Text(ExapiVoiceSettings.channelLabel(option)) },
                    onClick = {
                        channel = option
                        prefs.edit().putString(ExapiVoiceSettings.CHANNEL, option).apply()
                        expanded = false
                    }
                )
            }
        }
    }
}

internal fun SettingsScreenScope.buildClipboardAndVoiceSections(): List<SettingsSectionEntry> = listOf(
    // ==================== CATEGORY 4: 剪贴板与语音 ====================
    SettingsSectionEntry(
        id = "inline_translate",
        categories = setOf(SettingsCategoryTab.CLIPBOARD_VOICE),
        title = "默认行内翻译方向",
        titleEn = "Default Inline Translation",
        titleJa = "デフォルト翻訳方向",
        icon = NeximeIcons.Translate,
        keywords = "翻译 translate 行内翻译 方向 中英 英中 日语 韩语 自动 auto zh en ja ko"
    ) {
        if (BuildConfig.OFFLINE) {
            Text(stringResource(R.string.offline_network_features_unavailable), color = cs.onSurfaceVariant, fontSize = 12.sp)
            return@SettingsSectionEntry
        }
        TranslateDirectionCard(
            selectedDirectionId = translateDirectionId,
            onSelectTranslateDirection = onSelectTranslateDirection
        )
    },

    SettingsSectionEntry(
        id = "quick_phrases",
        categories = setOf(SettingsCategoryTab.CLIPBOARD_VOICE),
        title = "常用语管理",
        titleEn = "Quick Phrases",
        titleJa = "定型文管理",
        icon = NeximeIcons.QuickPhrases,
        keywords = "常用语 phrase quick phrases 快捷回复 地址联络 工作沟通 自定义 模板 日期 时间 剪贴板"
    ) {
        QuickPhrasesManageCard(
            phrases = quickPhrases,
            onAddPhrase = onAddQuickPhrase,
            onUpdatePhrase = onUpdateQuickPhrase,
            onTogglePin = onToggleQuickPhrasePin,
            onRemovePhrase = onRemoveQuickPhrase,
            onRequestResetDefaults = { showResetQuickPhrasesConfirm = true }
        )
    },

    SettingsSectionEntry(
        id = "clipboard_screenshot",
        categories = setOf(SettingsCategoryTab.CLIPBOARD_VOICE),
        title = "剪贴板与截屏感知",
        titleEn = "Clipboard & Screenshot",
        titleJa = "クリップボードと画面認識",
        icon = NeximeIcons.Clipboard,
        keywords = "剪贴板 clipboard 截屏 screenshot 相册 权限 图片 粘贴 验证码"
    ) {
        Gm3SectionCard(title = tr("剪贴板与截屏感知", "Clipboard & Screenshot", "クリップボードと画面認識"), icon = NeximeIcons.CameraCapture) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Gm3StatusBadge(
                    label = when {
                        hasScreenshotMediaPerm -> "截屏自动感知已开启"
                        hasPartialMediaPerm -> "仅部分照片权限（需全部允许）"
                        else -> "未开启截屏自动感知"
                    },
                    ready = hasScreenshotMediaPerm,
                    modifier = Modifier.weight(1f)
                )
                if (!hasScreenshotMediaPerm) {
                    Button(
                        onClick = onRequestScreenshotPermission,
                        shape = RoundedCornerShape(20.dp)
                    ) {
                        Icon(
                            imageVector = NeximeIcons.CameraCapture,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = if (hasPartialMediaPerm) "升级全部允许" else "授予相册权限",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
            Text(
                text = "开启全部照片权限后，系统截屏将在键盘顶部自动弹出 1 键粘贴建议；无痕及密码框自动屏蔽。",
                color = cs.onSurfaceVariant,
                fontSize = 12.sp
            )
        }
    },

    SettingsSectionEntry(
        id = "voice_api",
        categories = setOf(SettingsCategoryTab.CLIPBOARD_VOICE),
        title = "语音输入",
        titleEn = "Voice Input",
        titleJa = "音声入力",
        icon = SettingsIcons.Microphone,
        keywords = "语音 voice asr whisper sensevoice groq 麦克风 听写 硅基流动 siliconflow 免费 离线 连续 识别 热词 api"
    ) {
        Gm3SectionCard(title = tr("语音输入", "Voice Input", "音声入力"), icon = SettingsIcons.Microphone) {
            if (BuildConfig.OFFLINE) {
                Text(stringResource(R.string.offline_voice_unavailable), color = cs.onSurfaceVariant, fontSize = 12.sp)
                return@Gm3SectionCard
            }
            val effectiveVoiceUrl = VoiceAsrConfig(
                backendMode = voiceBackendMode,
                apiFormat = voiceApiFormat,
                baseUrl = voiceApiBaseUrl,
                apiKey = voiceApiKey,
                model = voiceApiModel
            ).effectiveBaseUrl()
            val isCustomVoiceConfigured = voiceBackendMode != VoiceAsrConfig.BACKEND_SYSTEM &&
                CustomAsrVoiceEngine.normalizeAsrEndpointUrl(effectiveVoiceUrl, voiceApiFormat) != null &&
                voiceApiModel.isNotBlank()

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Gm3StatusBadge(
                    label = when {
                        !hasMicPermission -> "未授权麦克风"
                        isCustomVoiceConfigured -> "麦克风已授权 · API 已就绪"
                        voiceServiceAvailable -> "麦克风已授权 · 系统语音就绪"
                        else -> "麦克风已授权 · 建议配置下方 API"
                    },
                    ready = hasMicPermission && (isCustomVoiceConfigured || voiceServiceAvailable),
                    modifier = Modifier.weight(1f)
                )
                if (!hasMicPermission) {
                    Button(
                        onClick = onRequestMicPermission,
                        shape = RoundedCornerShape(20.dp)
                    ) {
                        Icon(
                            imageVector = SettingsIcons.Microphone,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("授权", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                } else if (!voiceServiceAvailable && !isCustomVoiceConfigured) {
                    FilledTonalButton(
                        onClick = onOpenVoiceSystemSettings,
                        shape = RoundedCornerShape(20.dp)
                    ) {
                        Icon(
                            imageVector = NeximeIcons.SettingsGear,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("系统设置", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }

            // Voice language mode 3-segment selector: 自动 / 中文 / English
            SettingsEntryLabel(NeximeIcons.Globe, tr("识别语言", "Recognition language", "認識言語"))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(cs.surfaceVariant)
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                for ((modeId, label) in VOICE_LANGUAGE_OPTIONS) {
                    val selected = voiceLanguageMode == modeId
                    val tint = if (selected) cs.onPrimaryContainer else cs.onSurface
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) cs.primaryContainer else Color.Transparent)
                            .border(
                                width = if (selected) 1.dp else 0.dp,
                                color = if (selected) cs.primary else Color.Transparent,
                                shape = RoundedCornerShape(10.dp)
                            )
                            .clickable { onSelectVoiceLanguageMode(modeId) }
                            .padding(horizontal = 6.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = label,
                            color = tint,
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1
                        )
                    }
                }
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            Gm3SwitchRow(
                title = "连续语音听写",
                icon = SettingsIcons.Microphone,
                subtitle = "一句识别完成后自动继续聆听下一句",
                checked = voiceContinuous,
                onCheckedChange = onToggleVoiceContinuous
            )

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Gm3SwitchRow(
                    title = "离线语音优先",
                    icon = NeximeIcons.MicOff,
                    subtitle = if (onDeviceVoiceSupported) "系统模式优先本地识别，失败自动回退" else "设备暂未启用系统离线语音包",
                    checked = voicePreferOnDevice,
                    onCheckedChange = onToggleVoicePreferOnDevice
                )
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

            SettingsEntryLabel(SettingsIcons.Microphone, tr("语音识别引擎", "Recognition engine", "音声認識エンジン"))
            VoiceEnginePicker(voiceBackendMode, onSelectVoiceBackendMode)

            if (voiceBackendMode == VoiceAsrConfig.BACKEND_EXAPI) {
                ExapiSettings()
            } else if (voiceBackendMode == VoiceAsrConfig.BACKEND_PROVIDER) {
                SpeechProviderSettings()
            } else if (voiceBackendMode != VoiceAsrConfig.BACKEND_SYSTEM) {
                if (voiceBackendMode == VoiceAsrConfig.BACKEND_AUTO) {
                    Text(
                        text = "系统识别不可用且未配置其他接口时，自动模式可能使用免费的 SenseVoice 公共演示；录音会上传到第三方 Hugging Face 服务。若不希望使用此演示，请选择系统识别。",
                        color = cs.onSurfaceVariant,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                }
                var showVoiceApiKey by remember { mutableStateOf(false) }
                val resolvedAsrUrl = CustomAsrVoiceEngine.normalizeAsrEndpointUrl(
                    effectiveVoiceUrl,
                    voiceApiFormat
                )
                val isVoiceUrlInvalid = voiceApiBaseUrl.isNotBlank() && resolvedAsrUrl == null

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "硅基流动 / Groq 注册即享免费额度，需填写对应平台 API Key；本地 Whisper/FunASR 可留空 Key。",
                        color = cs.onSurfaceVariant,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        modifier = Modifier.weight(1f)
                    )
                    if (llmSuggestApiKey.isNotBlank()) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(cs.secondaryContainer)
                                .border(0.8.dp, cs.primary.copy(alpha = 0.5f), RoundedCornerShape(50))
                                .clickable(onClick = onCrossFillVoiceFromLlm)
                                .padding(horizontal = 9.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = "复用续写 LLM API Key/地址",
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
                    VOICE_ASR_PRESETS.forEach { preset ->
                        val isPresetActive = if (preset.baseUrl.isEmpty()) {
                            voiceApiBaseUrl.isBlank()
                        } else {
                            voiceApiBaseUrl.trim().trimEnd('/')
                                .equals(preset.baseUrl.trimEnd('/'), ignoreCase = true) &&
                                voiceApiFormat == preset.format
                        }
                        Gm3PresetChip(
                            label = preset.label,
                            active = isPresetActive,
                            onClick = {
                                onSelectVoiceAsrPreset(preset.format, preset.baseUrl, preset.model)
                            }
                        )
                    }
                }

                // 2-segment protocol format selector: Whisper 兼容 vs 多模态对话
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(cs.surfaceVariant)
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    for ((fmtId, fmtLabel) in VOICE_API_FORMAT_OPTIONS) {
                        val selected = voiceApiFormat == fmtId
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(9.dp))
                                .background(if (selected) cs.primaryContainer else Color.Transparent)
                                .border(
                                    width = if (selected) 1.dp else 0.dp,
                                    color = if (selected) cs.primary else Color.Transparent,
                                    shape = RoundedCornerShape(9.dp)
                                )
                                .clickable { onSelectVoiceApiFormat(fmtId) }
                                .padding(horizontal = 6.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = fmtLabel,
                                color = if (selected) cs.onPrimaryContainer else cs.onSurface,
                                fontSize = 12.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = voiceApiBaseUrl,
                    onValueChange = onUpdateVoiceApiBaseUrl,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    label = { Text("语音 API Base URL 或完整接口地址", fontSize = 11.5.sp) },
                    leadingIcon = { SettingsLeadingIcon(NeximeIcons.Globe) },
                    placeholder = { Text(VoiceAsrConfig.DEFAULT_BASE_URL, fontSize = 12.sp) },
                    isError = isVoiceUrlInvalid,
                    supportingText = {
                        val hint = when {
                            isVoiceUrlInvalid -> "公网仅支持 https://，本机/局域网(127.0.0.1/192.168.x.x)支持 http://"
                            resolvedAsrUrl != null -> "实际请求：$resolvedAsrUrl"
                            else -> "请点击上方预设填入地址，或输入自定义 API URL（自动模式留空将回退系统语音）"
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
                    value = voiceApiModel,
                    onValueChange = onUpdateVoiceApiModel,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    label = { Text("语音模型 (Model)", fontSize = 11.5.sp) },
                    leadingIcon = { SettingsLeadingIcon(SettingsIcons.Microphone) },
                    placeholder = { Text(VoiceAsrConfig.DEFAULT_MODEL, fontSize = 12.sp) },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Ascii,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Next
                    ),
                    singleLine = true
                )

                OutlinedTextField(
                    value = voiceApiKey,
                    onValueChange = onUpdateVoiceApiKey,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    label = { Text("API Key（本地 Whisper/FunASR 可留空）", fontSize = 11.5.sp) },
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
                    visualTransformation = if (showVoiceApiKey) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        Text(
                            text = if (showVoiceApiKey) "隐藏" else "显示",
                            color = cs.primary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { showVoiceApiKey = !showVoiceApiKey }
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                )

                OutlinedTextField(
                    value = voiceApiPrompt,
                    onValueChange = onUpdateVoiceApiPrompt,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    label = { Text("识别热词 / 提示词（可选）", fontSize = 11.5.sp) },
                    leadingIcon = { SettingsLeadingIcon(NeximeIcons.InlineText) },
                    placeholder = { Text("如：专业名词、医药名、中英混排标点", fontSize = 12.sp) },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Text,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = { focusManager.clearFocus() }
                    ),
                    singleLine = true
                )

                val canTestVoiceApi = !voiceTestBusy &&
                    resolvedAsrUrl != null &&
                    voiceApiModel.isNotBlank()

                if (!canTestVoiceApi && !voiceTestBusy) {
                    Text(
                        text = if (voiceApiBaseUrl.isBlank() || resolvedAsrUrl == null) {
                            "请点击上方预设填入地址，或输入自定义 API URL"
                        } else {
                            "请填写语音模型名称 (Model)"
                        },
                        color = cs.primary,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium
                    )
                }

                FilledTonalButton(
                    onClick = onTestVoiceApiConnection,
                    enabled = canTestVoiceApi,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp)
                ) {
                    Icon(
                        imageVector = SettingsIcons.Microphone,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (voiceTestBusy) "正在测试语音 API..." else "测试语音 API 连接",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                voiceTestResult?.let { (ok, message) ->
                    Text(
                        text = message,
                        color = if (ok) cs.primary else cs.error,
                        fontSize = 12.sp,
                        lineHeight = 16.sp
                    )
                }
            }
        }
    }
)

@Composable
internal fun Gm3IntSlider(
    value: Int,
    onValueChange: (Int) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    var isDragging by remember { mutableStateOf(false) }
    var sliderPos by remember {
        mutableFloatStateOf(value.toFloat().coerceIn(valueRange.start, valueRange.endInclusive))
    }
    LaunchedEffect(enabled) {
        if (!enabled) {
            isDragging = false
        }
    }
    LaunchedEffect(value, isDragging) {
        if (!isDragging) {
            sliderPos = value.toFloat().coerceIn(valueRange.start, valueRange.endInclusive)
        }
    }
    Slider(
        value = sliderPos,
        onValueChange = { raw ->
            if (!enabled) return@Slider
            isDragging = true
            val clamped = raw.coerceIn(valueRange.start, valueRange.endInclusive)
            sliderPos = clamped
            onValueChange(clamped.roundToInt())
        },
        onValueChangeFinished = {
            if (!enabled) return@Slider
            isDragging = false
            val snapped = sliderPos.roundToInt().toFloat().coerceIn(valueRange.start, valueRange.endInclusive)
            sliderPos = snapped
            onValueChange(snapped.roundToInt())
        },
        enabled = enabled,
        valueRange = valueRange,
        modifier = modifier
    )
}

@Composable
internal fun Gm3MetricHeader(
    icon: ImageVector,
    title: String,
    valueText: String
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SettingsLeadingIcon(icon)
        Text(
            text = title,
            color = cs.onSurface,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = valueText,
            color = cs.primary,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
internal fun Gm3StatusBadge(
    label: String,
    ready: Boolean,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (ready) cs.primaryContainer.copy(alpha = 0.72f) else cs.surfaceVariant)
            .padding(horizontal = 8.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (ready) NeximeIcons.CheckCircle else SettingsIcons.Sparkle,
            contentDescription = null,
            tint = if (ready) cs.primary else cs.onSurfaceVariant.copy(alpha = 0.55f),
            modifier = Modifier.size(14.dp)
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = label,
            color = if (ready) cs.onPrimaryContainer else cs.onSurfaceVariant,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
internal fun Gm3PresetChip(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val cs = MaterialTheme.colorScheme
    val background by animateColorAsState(
        if (active) cs.primaryContainer else cs.surfaceVariant, tween(150), label = "presetBackground"
    )
    val outline by animateColorAsState(
        if (active) cs.primary else cs.outlineVariant.copy(alpha = 0.5f), tween(150), label = "presetOutline"
    )
    val textColor by animateColorAsState(
        if (active) cs.onPrimaryContainer else cs.onSurfaceVariant, tween(150), label = "presetText"
    )
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(background)
            .border(
                width = 1.dp,
                color = outline,
                shape = RoundedCornerShape(10.dp)
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = textColor,
            fontSize = 11.5.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
internal fun SettingsLeadingIcon(icon: ImageVector) {
    Icon(
        imageVector = icon,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(20.dp)
    )
}

@Composable
internal fun SettingsEntryLabel(icon: ImageVector, title: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SettingsLeadingIcon(icon)
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.semantics { heading() }
        )
    }
}

@Composable
internal fun Gm3SectionCard(
    title: String? = null,
    icon: ImageVector? = null,
    collapsible: Boolean = title != null,
    defaultExpanded: Boolean = true,
    content: @Composable ColumnScope.() -> Unit
) {
    val cs = MaterialTheme.colorScheme
    var expanded by rememberSaveable(title) { mutableStateOf(defaultExpanded) }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(200),
        label = "sectionChevron"
    )

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        color = cs.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (title != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .then(
                            if (collapsible) {
                                Modifier.clickable { expanded = !expanded }
                            } else {
                                Modifier
                            }
                        )
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (icon != null) {
                        SettingsLeadingIcon(icon)
                    }
                    Text(
                        text = title,
                        color = cs.onSurface,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).semantics { heading() }
                    )
                    if (collapsible) {
                        Icon(
                            imageVector = NeximeIcons.ChevronDown,
                            contentDescription = null,
                            tint = cs.onSurfaceVariant,
                            modifier = Modifier
                                .rotate(chevronRotation)
                                .size(18.dp)
                        )
                    }
                }
            }
            if (!collapsible || title == null) {
                content()
            } else {
                AnimatedVisibility(
                    visible = expanded,
                    enter = expandVertically(tween(220)) + fadeIn(tween(160)),
                    exit = shrinkVertically(tween(200)) + fadeOut(tween(140))
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        content = content
                    )
                }
            }
        }
    }
}

@Composable
internal fun Gm3SwitchRow(
    title: String,
    icon: ImageVector,
    subtitle: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(4.dp))
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SettingsLeadingIcon(icon)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = cs.onSurface,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )
            if (!subtitle.isNullOrEmpty()) {
                Text(
                    text = subtitle,
                    color = cs.onSurfaceVariant,
                    fontSize = 11.5.sp,
                    lineHeight = 15.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled
        )
    }
}
