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
import androidx.annotation.StringRes

// Shared Wave 1B preference keys consumed by both SettingsActivity and NeximeInputMethodService.
internal const val PREF_COLOR_PRESET = "color_preset"
internal const val PREF_SHOW_KEY_BORDERS = "show_key_borders"
internal const val PREF_KEY_PREVIEW_POPUP = "key_preview_popup"
internal const val PREF_LONG_PRESS_DELAY_MS = "long_press_delay_ms"
internal const val PREF_KEY_SOUND_ENABLED = "key_sound_enabled"
internal const val PREF_KEY_SOUND_VOLUME = "key_sound_volume"
internal const val PREF_HAPTIC_STRENGTH_MS = "haptic_strength_ms"
internal const val PREF_AUTO_CAP_ENABLED = "auto_cap_enabled"
internal const val PREF_DOUBLE_SPACE_PERIOD = "double_space_period"
internal const val PREF_GLIDE_TYPING_ENABLED = "glide_typing_enabled"
internal const val PREF_CHINESE_AUTO_PAIR = "chinese_auto_pair"
internal const val PREF_FLOATING_MODE = "floating_mode"
internal const val PREF_FUZZY_PINYIN_CONFIG = "fuzzy_pinyin_config"
internal const val PREF_VOICE_CONTINUOUS = "voice_continuous"
internal const val PREF_VOICE_BACKEND_MODE = "voice_backend_mode"
internal const val PREF_VOICE_API_FORMAT = "voice_api_format"
internal const val PREF_VOICE_API_BASE_URL = "voice_api_base_url"
internal const val PREF_VOICE_API_KEY = "voice_api_key"
internal const val PREF_VOICE_API_MODEL = "voice_api_model"
internal const val PREF_VOICE_API_PROMPT = "voice_api_prompt"
internal const val PREF_RECENT_EMOJIS = "recent_emojis"
internal const val PREF_SHORTCUTS_EPOCH = "shortcuts_epoch"
internal const val PREF_CLOUD_SUGGESTIONS_ENABLED = "cloud_suggestions_enabled"
internal const val PREF_CLOUD_PROVIDER = "cloud_provider"
internal const val PREF_CLOUD_WIFI_ONLY = "cloud_wifi_only"
internal const val PREF_LLM_SUGGEST_ENABLED = "llm_suggest_enabled"
internal const val PREF_LLM_SUGGEST_BASE_URL = "llm_suggest_base_url"
internal const val PREF_LLM_SUGGEST_API_KEY = "llm_suggest_api_key"
internal const val PREF_LLM_SUGGEST_MODEL = "llm_suggest_model"
// Productivity & Smart Modes preference keys
internal const val PREF_FLICK_UP_ENABLED = "flick_up_enabled"
internal const val PREF_FLICK_DOWN_UPPERCASE = "flick_down_uppercase"
internal const val PREF_SMART_DIGIT_PUNCT = "smart_digit_punct"
internal const val PREF_T9_PUNCT_ORDER = "t9_punct_order"
internal const val PREF_FANCY_TEXT_STYLE = "fancy_text_style"
internal const val PREF_RECENT_KAOMOJI = "recent_kaomoji"
internal const val PREF_TRANSLATE_DIRECTION = "translate_direction"
internal const val PREF_INLINE_TRANSLATE_DIRECTION_ALIAS = "inline_translate_direction"
internal const val PREF_LEGACY_TOOLBAR_ORDER_ALIAS = "legacy_toolbar_order"
internal const val PREF_ENGLISH_LETTER_MODE = "english_letter_mode"
internal const val PREF_TWO_ROW_CANDIDATES = "two_row_candidate_mode"
internal const val PREF_API_RESET_EPOCH = "nexime_api_reset_epoch"
internal const val PREF_QUICK_PHRASES_EPOCH = "nexime_quick_phrases_epoch"
internal const val PREF_FLOATING_NORM_X = "floating_norm_x"
internal const val PREF_FLOATING_NORM_Y = "floating_norm_y"

internal const val DEFAULT_T9_PUNCT_ORDER_PREF = "，,。,？,！,、,：,…,～,（,“"

internal val T9_COMMON_PUNCT_POOL: List<String> = listOf(
    "，", "。", "？", "！", "、", "：", "…", "～", "（", "“", "《", "》", "@", "."
)

internal val TRANSLATE_DIRECTION_OPTIONS: List<Pair<String, Int>> = listOf(
    TranslateDirection.AUTO_ZH_EN.id to R.string.settings_chinese_english_auto,
    TranslateDirection.ZH_TO_EN.id to R.string.settings_chinese_english,
    TranslateDirection.EN_TO_ZH.id to R.string.settings_english_chinese,
    TranslateDirection.ZH_TO_JA.id to R.string.settings_chinese_japanese,
    TranslateDirection.ZH_TO_KO.id to R.string.settings_chinese_korean
)

internal fun normalizeTranslateDirectionPref(raw: String?): String {
    val sanitized = raw?.trim()?.replace('-', '_')
    return TranslateDirection.fromId(sanitized).id
}

internal data class LlmApiPreset(
    @StringRes val labelRes: Int,
    val baseUrl: String,
    val model: String
)

internal val LLM_API_PRESETS: List<LlmApiPreset> = listOf(
    LlmApiPreset(R.string.settings_siliconflow, "https://api.siliconflow.cn/v1", "Qwen/Qwen2.5-7B-Instruct"),
    LlmApiPreset(R.string.settings_deepseek, "https://api.deepseek.com/v1", "deepseek-chat"),
    LlmApiPreset(R.string.settings_openai, "https://api.openai.com/v1", "gpt-4o-mini"),
    LlmApiPreset(R.string.settings_qwen, "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-turbo"),
    LlmApiPreset(R.string.settings_gemini, "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.0-flash-lite"),
    LlmApiPreset(R.string.settings_ollama, "http://127.0.0.1:11434/v1", "qwen2.5:1.5b"),
    LlmApiPreset(R.string.settings_custom, "", "")
)

internal data class VoiceAsrPreset(
    @StringRes val labelRes: Int,
    val format: String,
    val baseUrl: String,
    val model: String
)

internal val VOICE_ASR_PRESETS: List<VoiceAsrPreset> = listOf(
    VoiceAsrPreset(R.string.settings_sensevoice_free_no_key, VoiceAsrConfig.FORMAT_GRADIO_SENSEVOICE, VoiceAsrConfig.FREE_SENSEVOICE_BASE_URL, VoiceAsrConfig.FREE_SENSEVOICE_MODEL),
    VoiceAsrPreset(R.string.settings_siliconflow_free, VoiceAsrConfig.FORMAT_WHISPER, "https://api.siliconflow.cn/v1", "FunAudioLLM/SenseVoiceSmall"),
    VoiceAsrPreset(R.string.settings_groq_whisper, VoiceAsrConfig.FORMAT_WHISPER, "https://api.groq.com/openai/v1", "whisper-large-v3-turbo"),
    VoiceAsrPreset(R.string.settings_openai_whisper, VoiceAsrConfig.FORMAT_WHISPER, "https://api.openai.com/v1", "whisper-1"),
    VoiceAsrPreset(R.string.settings_local_whisper, VoiceAsrConfig.FORMAT_WHISPER, "http://127.0.0.1:8000/v1", "whisper-1"),
    VoiceAsrPreset(R.string.settings_gemini_audio, VoiceAsrConfig.FORMAT_CHAT_AUDIO, "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.0-flash"),
    VoiceAsrPreset(R.string.settings_custom_endpoint, VoiceAsrConfig.FORMAT_WHISPER, "", "")
)

internal val VOICE_BACKEND_OPTIONS: List<Pair<String, Int>> = listOf(
    VoiceAsrConfig.BACKEND_EXAPI to R.string.settings_nexime_test_service,
    VoiceAsrConfig.BACKEND_PROVIDER to R.string.settings_own_service,
    VoiceAsrConfig.BACKEND_API to R.string.settings_custom_api,
    VoiceAsrConfig.BACKEND_AUTO to R.string.settings_auto_fallback,
    VoiceAsrConfig.BACKEND_SYSTEM to R.string.settings_system_recognition
)

internal val VOICE_API_FORMAT_OPTIONS: List<Pair<String, Int>> = listOf(
    VoiceAsrConfig.FORMAT_WHISPER to R.string.settings_whisper_compatible,
    VoiceAsrConfig.FORMAT_CHAT_AUDIO to R.string.settings_multimodal_chat,
    VoiceAsrConfig.FORMAT_GRADIO_SENSEVOICE to R.string.settings_free_sensevoice
)

internal val KNOWN_TEXT_ONLY_LLM_HOSTS: List<String> = listOf(
    "deepseek.com",
    "dashscope.aliyuncs.com",
    "anthropic.com",
    "moonshot.cn",
    "bigmodel.cn",
    "minimaxi.com",
    "lingyiwanwu.com",
    "baichuan-ai.com"
)

internal fun isKnownTextOnlyLlmHost(lowerUrl: String): Boolean {
    val normalized = lowerUrl.trim().lowercase(Locale.ROOT)
    if (normalized.isEmpty()) return false
    val afterScheme = normalized.substringAfter("://", normalized)
    val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
    val host = authority.substringAfterLast('@').substringBefore(':').trim()
    if (host.isEmpty()) return false
    return KNOWN_TEXT_ONLY_LLM_HOSTS.any { domain ->
        host == domain || host.endsWith(".$domain")
    }
}

internal fun parseT9PunctOrderPref(raw: String?): List<String> {
    if (raw.isNullOrBlank()) return DEFAULT_T9_IDLE_PUNCTUATIONS
    val parsed = raw.split(',')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .take(10)
    return if (parsed.isNotEmpty()) parsed else DEFAULT_T9_IDLE_PUNCTUATIONS
}

internal enum class SettingsCategoryTab(@StringRes val labelRes: Int) {
    ALL(R.string.settings_settings),
    INPUT(R.string.settings_category_input),
    UI(R.string.settings_appearance_themes),
    AI_DICTIONARY(R.string.settings_category_ai_dictionary),
    SOUND_VIBRATION(R.string.settings_category_sound_vibration),
    CLIPBOARD_SYNC(R.string.settings_category_clipboard_sync),
    ADDONS(R.string.settings_category_addons),
    MISC(R.string.settings_category_misc),
    ABOUT(R.string.settings_category_about);

    val navigationIcon: ImageVector
        get() = when (this) {
            ALL -> NeximeIcons.SettingsGear
            INPUT -> NeximeIcons.Grid9
            UI -> NeximeIcons.ThemePalette
            AI_DICTIONARY -> NeximeIcons.SparkleAi
            SOUND_VIBRATION -> NeximeIcons.VibrateHaptic
            CLIPBOARD_SYNC -> NeximeIcons.Clipboard
            ADDONS -> NeximeIcons.AppsGrid
            MISC -> NeximeIcons.TuneSliders
            ABOUT -> NeximeIcons.TextSelectHandle
        }

    val hasKeyboardPreview: Boolean
        get() = this == INPUT || this == UI

}


internal data class ThemeOption(
    val id: String,
    @StringRes val titleRes: Int,
    val icon: ImageVector
)

internal val THEME_OPTIONS = listOf(
    ThemeOption("system", R.string.settings_system, NeximeIcons.AutoTheme),
    ThemeOption("dark", R.string.settings_dark, NeximeIcons.MoonDark),
    ThemeOption("light", R.string.settings_light, NeximeIcons.SunLight)
)

internal data class OneHandedOption(
    val id: String,
    @StringRes val titleRes: Int,
    val icon: ImageVector
)

internal val ONE_HANDED_OPTIONS = listOf(
    OneHandedOption("off", R.string.settings_off, NeximeIcons.ExpandFull),
    OneHandedOption("left", R.string.settings_left, NeximeIcons.ChevronLeft),
    OneHandedOption("right", R.string.settings_right, NeximeIcons.ChevronRight)
)

internal val VOICE_LANGUAGE_OPTIONS = listOf(
    VoiceInputLogic.VOICE_LANG_MODE_AUTO to R.string.settings_auto,
    VoiceInputLogic.VOICE_LANG_MODE_ZH to R.string.settings_chinese,
    VoiceInputLogic.VOICE_LANG_MODE_EN to R.string.settings_english
)

internal val BOTTOM_PADDING_PRESETS = listOf(
    0 to "0",
    8 to "8",
    28 to "28",
    64 to "64"
)

internal val HEIGHT_PERCENT_PRESETS = listOf(
    88 to "88%",
    100 to "100%",
    112 to "112%"
)

internal val WIDTH_PERCENT_PRESETS = listOf(
    78 to "78%",
    88 to "88%",
    100 to "100%"
)

internal val OFFSET_X_PRESETS = listOf(
    -40 to "-40",
    0 to "0",
    40 to "+40"
)

internal val DICT_FORMAT_BADGES = listOf(".scel", ".yaml", ".zip", ".txt")

internal data class FuzzyPairChipSpec(
    val label: String,
    val isChecked: (FuzzyPinyinConfig) -> Boolean,
    val toggle: (FuzzyPinyinConfig) -> FuzzyPinyinConfig
)

internal val FUZZY_PAIR_SPECS: List<FuzzyPairChipSpec> = listOf(
    FuzzyPairChipSpec("z / zh", { it.zZh }, { it.copy(zZh = !it.zZh) }),
    FuzzyPairChipSpec("c / ch", { it.cCh }, { it.copy(cCh = !it.cCh) }),
    FuzzyPairChipSpec("s / sh", { it.sSh }, { it.copy(sSh = !it.sSh) }),
    FuzzyPairChipSpec("l / n", { it.lN }, { it.copy(lN = !it.lN) }),
    FuzzyPairChipSpec("f / h", { it.fH }, { it.copy(fH = !it.fH) }),
    FuzzyPairChipSpec("r / l", { it.rL }, { it.copy(rL = !it.rL) }),
    FuzzyPairChipSpec("an / ang", { it.anAng }, { it.copy(anAng = !it.anAng) }),
    FuzzyPairChipSpec("en / eng", { it.enEng }, { it.copy(enEng = !it.enEng) }),
    FuzzyPairChipSpec("in / ing", { it.inIng }, { it.copy(inIng = !it.inIng) }),
    FuzzyPairChipSpec("ian / iang", { it.ianIang }, { it.copy(ianIang = !it.ianIang) }),
    FuzzyPairChipSpec("uan / uang", { it.uanUang }, { it.copy(uanUang = !it.uanUang) })
)

internal fun presetSwatchColor(preset: NeximeColorPreset, isDark: Boolean): Color = when (preset) {
    NeximeColorPreset.DYNAMIC -> if (isDark) Color(0xFFA8C7FA) else Color(0xFF0B57D0)
    NeximeColorPreset.DEFAULT_BLUE -> if (isDark) Color(0xFF8AB4F8) else Color(0xFF1A73E8)
    NeximeColorPreset.AMOLED_BLACK -> Color(0xFF111315)
    NeximeColorPreset.SAGE -> if (isDark) Color(0xFF8CD6B5) else Color(0xFF1C6B50)
    NeximeColorPreset.ROSE -> if (isDark) Color(0xFFFFB1C8) else Color(0xFF9C3B5C)
    NeximeColorPreset.SAND -> if (isDark) Color(0xFFE9C37E) else Color(0xFF835B1A)
    NeximeColorPreset.SLATE -> if (isDark) Color(0xFFD5D7DB) else Color(0xFF1A1C1E)
}


internal data class SettingsSectionEntry(
    val id: String,
    val categories: Set<SettingsCategoryTab>,
    @StringRes val titleRes: Int,
    val icon: ImageVector,
    val keywords: String,
    val content: @Composable () -> Unit
)

internal fun settingsSectionForPage(
    sections: List<SettingsSectionEntry>,
    category: SettingsCategoryTab,
    sectionId: String?
): SettingsSectionEntry? = sections.firstOrNull { it.id == sectionId && category in it.categories }

internal data class SettingsSubgroup(@StringRes val labelRes: Int, val sectionIds: List<String>)

internal fun SettingsCategoryTab.subgroups(): List<SettingsSubgroup> = when (this) {
    SettingsCategoryTab.INPUT -> listOf(
        SettingsSubgroup(R.string.settings_group_typing, listOf("schema_select", "chinese_output", "typo_fuzzy", "t9_punct", "feel_smart_typing"))
    )
    SettingsCategoryTab.UI -> listOf(
        SettingsSubgroup(R.string.settings_group_appearance, listOf("ui_language", "appearance_theme", "fancy_text", "number_pad_for_123")),
        SettingsSubgroup(R.string.settings_group_keyboard_display, listOf("dimensions_position", "toolbar_order"))
    )
    SettingsCategoryTab.AI_DICTIONARY -> listOf(
        SettingsSubgroup(R.string.settings_group_models, listOf("llm_suggest", "neural_engine")),
        SettingsSubgroup(R.string.settings_group_dictionary, listOf("dict_manage", "quick_phrases", "shortcuts"))
    )
    SettingsCategoryTab.MISC -> listOf(
        SettingsSubgroup(R.string.settings_group_tools, listOf("voice_api", "inline_translate")),
        SettingsSubgroup(R.string.settings_group_setup, listOf("onboarding_sandbox", "featured_guide"))
    )
    SettingsCategoryTab.CLIPBOARD_SYNC -> listOf(
        SettingsSubgroup(R.string.settings_group_clipboard, listOf("clipboard_screenshot")),
        SettingsSubgroup(R.string.settings_group_dictionary, listOf("dictionary_backup"))
    )
    else -> emptyList()
}

internal fun parseSettingsCategoryKey(raw: String?): SettingsCategoryTab? {
    val norm = raw?.trim()?.lowercase(Locale.ROOT)?.replace('-', '_') ?: return null
    return when (norm) {
        "all", "全部" -> SettingsCategoryTab.ALL
        "input", "schema_layout", "input_typing", "schema", "size_layout", "layout", "键盘布局", "方案与布局" -> SettingsCategoryTab.INPUT
        "ui", "appearance_feel", "appearance", "theme", "feel", "外观与手感" -> SettingsCategoryTab.UI
        "ai_dictionary", "correction_dict", "dict", "cloud", "ai", "纠错与词库" -> SettingsCategoryTab.AI_DICTIONARY
        "sound_vibration", "sound", "vibration" -> SettingsCategoryTab.SOUND_VIBRATION
        "addons", "add_ons", "plugins" -> SettingsCategoryTab.ADDONS
        "misc", "clipboard_voice", "voice", "剪贴板与语音" -> SettingsCategoryTab.MISC
        "clipboard_sync", "clipboard" -> SettingsCategoryTab.CLIPBOARD_SYNC
        "about" -> SettingsCategoryTab.ABOUT
        else -> null
    }
}

internal fun resolveDeepLinkTarget(
    rawCategory: String?,
    rawSection: String?
): Pair<SettingsCategoryTab, String?> {
    val explicitCat = parseSettingsCategoryKey(rawCategory)
    val normSec = rawSection?.trim()?.lowercase(Locale.ROOT)?.replace('-', '_')
    if (normSec.isNullOrEmpty()) {
        return (explicitCat ?: SettingsCategoryTab.ALL) to null
    }
    val (secTab, canonicalId) = when (normSec) {
        "voice_api", "voice", "asr" -> SettingsCategoryTab.MISC to "voice_api"
        "llm_suggest", "llm", "cloud_suggest", "cloud" -> SettingsCategoryTab.AI_DICTIONARY to "llm_suggest"
        "quick_phrases", "phrases", "quick_phrase" -> SettingsCategoryTab.AI_DICTIONARY to "quick_phrases"
        "t9_punct", "t9" -> SettingsCategoryTab.INPUT to "t9_punct"
        "toolbar_order", "toolbar" -> SettingsCategoryTab.UI to "toolbar_order"
        "inline_translate", "translate" -> SettingsCategoryTab.MISC to "inline_translate"
        "clipboard_screenshot", "clipboard", "screenshot" -> SettingsCategoryTab.CLIPBOARD_SYNC to "clipboard_screenshot"
        "dictionary_backup" -> SettingsCategoryTab.CLIPBOARD_SYNC to "dictionary_backup"
        "ui_language" -> SettingsCategoryTab.UI to "ui_language"
        "number_pad_for_123" -> SettingsCategoryTab.UI to "number_pad_for_123"
        "fancy_text", "fancy" -> SettingsCategoryTab.UI to "fancy_text"
        "appearance_theme", "theme" -> SettingsCategoryTab.UI to "appearance_theme"
        "feel_smart_typing", "feel" -> SettingsCategoryTab.INPUT to "feel_smart_typing"
        "key_feedback", "haptics" -> SettingsCategoryTab.SOUND_VIBRATION to "key_feedback"
        "schema_select", "schema" -> SettingsCategoryTab.INPUT to "schema_select"
        "dimensions_position", "dimensions", "resize" -> SettingsCategoryTab.UI to "dimensions_position"
        "featured_guide", "latex" -> SettingsCategoryTab.MISC to "featured_guide"
        "handwriting" -> SettingsCategoryTab.INPUT to "layout_handwriting"
        "typo_fuzzy", "fuzzy" -> SettingsCategoryTab.INPUT to "typo_fuzzy"
        "shortcuts", "shortcut" -> SettingsCategoryTab.AI_DICTIONARY to "shortcuts"
        "dict_manage", "dict" -> SettingsCategoryTab.AI_DICTIONARY to "dict_manage"
        "neural_engine", "gguf" -> SettingsCategoryTab.AI_DICTIONARY to "neural_engine"
        "plugins_center", "plugins", "plugin", "shared_settings" -> SettingsCategoryTab.ADDONS to "plugins_center"
        "onboarding_sandbox", "sandbox" -> SettingsCategoryTab.MISC to "onboarding_sandbox"
        "chinese_output" -> SettingsCategoryTab.INPUT to normSec
        "about" -> SettingsCategoryTab.ABOUT to normSec
        else -> (if (KeyboardLayoutGroup.entries.any { it.sectionId == normSec }) SettingsCategoryTab.INPUT
            else explicitCat ?: SettingsCategoryTab.ALL) to normSec
    }
    return secTab to canonicalId
}

internal fun matchesSettingsSearch(queryTokens: List<String>, entry: SettingsSectionEntry, localizedTitle: String): Boolean {
    if (queryTokens.isEmpty()) return true
    val haystack = "$localizedTitle ${entry.keywords}".lowercase(Locale.ROOT)
    return queryTokens.all { token -> haystack.contains(token) }
}

internal class SettingsHostState(
    val activity: SettingsActivity,
    val prefs: SharedPreferences,
    val mainHandler: Handler,
    val modelsDir: File,
    val ggufTarget: File,
    val sqliteTarget: File,
    val userDictTarget: File,
    val context: Context,
    val appContext: Context,
    val shortcutsDict: AndroidUserDict,
    val quickPhraseStore: QuickPhrasesStore,
    initialScope: CoroutineScope
) {
    var scope: CoroutineScope = initialScope

    fun nextApiResetEpoch(): Long = prefs.getLongCompat(PREF_API_RESET_EPOCH, 0L) + 1L
    fun nextQuickPhrasesEpoch(): Long = prefs.getLongCompat(PREF_QUICK_PHRASES_EPOCH, 0L) + 1L

    // Core existing preferences
    var keyboardLayoutSelection by mutableStateOf(readKeyboardLayoutSelection(prefs))
    var themeMode by run {
        mutableStateOf(
            prefs.getString(NeximeInputMethodService.PREF_THEME_MODE, "system") ?: "system"
        )
    }
    var bottomPaddingDp by run {
        mutableIntStateOf(
            prefs.getInt(NeximeInputMethodService.PREF_BOTTOM_PADDING_DP, NeximeInputMethodService.DEFAULT_BOTTOM_PADDING_DP).coerceIn(0, 96)
        )
    }
    var respectNavBarInset by run {
        mutableStateOf(
            prefs.getBoolean(NeximeInputMethodService.PREF_RESPECT_NAV_BAR_INSET, true)
        )
    }
    var keyboardHeightPercent by run {
        mutableIntStateOf(
            prefs.getInt(NeximeInputMethodService.PREF_KEYBOARD_HEIGHT_PERCENT, 100).coerceIn(75, 130)
        )
    }
    var keyboardWidthPercent by run {
        mutableIntStateOf(
            prefs.getInt(NeximeInputMethodService.PREF_KEYBOARD_WIDTH_PERCENT, 100).coerceIn(72, 100)
        )
    }
    var keyboardOffsetXDp by run {
        mutableIntStateOf(
            prefs.getInt(NeximeInputMethodService.PREF_KEYBOARD_OFFSET_X_DP, 0).coerceIn(-80, 80)
        )
    }
    var oneHandedMode by run {
        val raw = prefs.getString(NeximeInputMethodService.PREF_ONE_HANDED_MODE, "off") ?: "off"
        mutableStateOf(if (raw == "left" || raw == "right") raw else "off")
    }
    var showNumberRow by run {
        mutableStateOf(prefs.getBoolean(NeximeInputMethodService.PREF_SHOW_NUMBER_ROW, false))
    }
    var showShuangpinHints by run {
        mutableStateOf(prefs.getBoolean(NeximeInputMethodService.PREF_SHOW_SHUANGPIN_HINTS, false))
    }
    var hideJapaneseInput by run {
        mutableStateOf(prefs.getBoolean(NeximeInputMethodService.PREF_HIDE_JAPANESE, false))
    }
    var inlineComposing by run {
        mutableStateOf(prefs.getBoolean(NeximeInputMethodService.PREF_INLINE_COMPOSING, NeximeInputMethodService.DEFAULT_INLINE_COMPOSING))
    }
    var hapticEnabled by run {
        mutableStateOf(prefs.getBoolean(NeximeInputMethodService.PREF_HAPTIC_ENABLED, true))
    }
    var typoTolerant by run {
        mutableStateOf(prefs.getBoolean(NeximeInputMethodService.PREF_TYPO_TOLERANT, true))
    }
    var voiceLanguageMode by run {
        mutableStateOf(
            VoiceInputLogic.normalizeLanguageModePref(
                prefs.getString(
                    NeximeInputMethodService.PREF_VOICE_LANGUAGE_MODE,
                    VoiceInputLogic.VOICE_LANG_MODE_AUTO
                )
            )
        )
    }
    var voicePreferOnDevice by run {
        mutableStateOf(
            prefs.getBoolean(NeximeInputMethodService.PREF_VOICE_PREFER_ON_DEVICE, false)
        )
    }

    // New Wave 1B preferences
    var colorPreset by run {
        mutableStateOf(
            NeximeColorPreset.fromId(prefs.getString(PREF_COLOR_PRESET, NeximeColorPreset.DYNAMIC.id)).id
        )
    }
    var showKeyBorders by run {
        mutableStateOf(prefs.getBoolean(PREF_SHOW_KEY_BORDERS, true))
    }
    var keyPreviewPopup by run {
        mutableStateOf(prefs.getBoolean(PREF_KEY_PREVIEW_POPUP, true))
    }
    var longPressDelayMs by run {
        mutableIntStateOf(prefs.getInt(PREF_LONG_PRESS_DELAY_MS, 280).coerceIn(150, 600))
    }
    var handwritingAutoCommitMs by mutableIntStateOf(
        prefs.getInt(NeximeInputMethodService.PREF_HANDWRITING_AUTO_COMMIT_MS, 0)
    )
    var handwritingFullScreen by mutableStateOf(
        prefs.getBoolean(NeximeInputMethodService.PREF_HANDWRITING_FULL_SCREEN, false)
    )
    var keySoundEnabled by run {
        mutableStateOf(prefs.getBoolean(PREF_KEY_SOUND_ENABLED, false))
    }
    var keySoundVolume by run {
        mutableIntStateOf(prefs.getInt(PREF_KEY_SOUND_VOLUME, 50).coerceIn(0, 100))
    }
    var hapticIntensity by run {
        mutableIntStateOf(readHapticIntensity(prefs))
    }
    var keyFeedbackStyle by run {
        mutableStateOf(KeyFeedbackStyle.fromId(prefs.getString(PREF_KEY_FEEDBACK_STYLE, null)))
    }
    var autoCapEnabled by run {
        mutableStateOf(prefs.getBoolean(PREF_AUTO_CAP_ENABLED, true))
    }
    var doubleSpacePeriod by run {
        mutableStateOf(prefs.getBoolean(PREF_DOUBLE_SPACE_PERIOD, true))
    }
    var glideTypingEnabled by run {
        mutableStateOf(prefs.getBoolean(PREF_GLIDE_TYPING_ENABLED, true))
    }
    var chineseAutoPair by run {
        mutableStateOf(prefs.getBoolean(PREF_CHINESE_AUTO_PAIR, true))
    }
    var floatingMode by run {
        mutableStateOf(prefs.getBoolean(PREF_FLOATING_MODE, false))
    }
    var fuzzyConfig by run {
        mutableStateOf(
            FuzzyPinyinConfig.fromPrefString(prefs.getString(PREF_FUZZY_PINYIN_CONFIG, null))
        )
    }
    var voiceContinuous by run {
        mutableStateOf(prefs.getBoolean(PREF_VOICE_CONTINUOUS, true))
    }
    var voiceBackendMode by run {
        mutableStateOf(
            VoiceAsrConfig.normalizeBackendMode(
                prefs.getString(PREF_VOICE_BACKEND_MODE, VoiceAsrConfig.BACKEND_EXAPI)
            )
        )
    }
    var voiceApiFormat by run {
        mutableStateOf(
            VoiceAsrConfig.normalizeApiFormat(
                prefs.getString(PREF_VOICE_API_FORMAT, VoiceAsrConfig.FORMAT_WHISPER)
            )
        )
    }
    var voiceApiBaseUrl by run {
        val savedUrl = prefs.getString(PREF_VOICE_API_BASE_URL, "") ?: ""
        val savedKey = prefs.getString(PREF_VOICE_API_KEY, "") ?: ""
        val savedModel = prefs.getString(PREF_VOICE_API_MODEL, VoiceAsrConfig.DEFAULT_MODEL)
            ?: VoiceAsrConfig.DEFAULT_MODEL
        val savedFmt = VoiceAsrConfig.normalizeApiFormat(
            prefs.getString(PREF_VOICE_API_FORMAT, VoiceAsrConfig.FORMAT_WHISPER)
        )
        val resolvedUrl = if (
            savedUrl.isBlank() &&
            (
                savedKey.isNotBlank() ||
                    VoiceAsrConfig.normalizeBackendMode(
                        prefs.getString(PREF_VOICE_BACKEND_MODE, VoiceAsrConfig.BACKEND_AUTO)
                    ) == VoiceAsrConfig.BACKEND_API
                )
        ) {
            val inferred = VoiceAsrConfig.inferProviderBaseUrl(savedKey, savedModel, savedFmt)
            prefs.edit().putString(PREF_VOICE_API_BASE_URL, inferred).apply()
            inferred
        } else {
            savedUrl
        }
        mutableStateOf(resolvedUrl)
    }
    var voiceApiKey by run {
        mutableStateOf(prefs.getString(PREF_VOICE_API_KEY, "") ?: "")
    }
    var voiceApiModel by run {
        mutableStateOf(
            prefs.getString(PREF_VOICE_API_MODEL, VoiceAsrConfig.DEFAULT_MODEL)
                ?: VoiceAsrConfig.DEFAULT_MODEL
        )
    }
    var voiceApiPrompt by run {
        mutableStateOf(prefs.getString(PREF_VOICE_API_PROMPT, "") ?: "")
    }
    val voiceTestEngine = run { CustomAsrVoiceEngine() }
    var voiceTestBusy by run { mutableStateOf(false) }
    var voiceTestResult by run { mutableStateOf<Pair<Boolean, String>?>(null) }
    var voiceTestJob by run { mutableStateOf<Job?>(null) }
    var cloudSuggestionsEnabled by run {
        mutableStateOf(prefs.getBoolean(PREF_CLOUD_SUGGESTIONS_ENABLED, true))
    }
    var cloudProvider by run {
        mutableStateOf(
            CloudProvider.fromId(prefs.getString(PREF_CLOUD_PROVIDER, CloudProvider.AUTO.id)).id
        )
    }
    var cloudWifiOnly by run {
        mutableStateOf(prefs.getBoolean(PREF_CLOUD_WIFI_ONLY, false))
    }
    var llmSuggestEnabled by run {
        mutableStateOf(prefs.getBoolean(PREF_LLM_SUGGEST_ENABLED, false))
    }
    var llmSuggestBaseUrl by run {
        mutableStateOf(
            prefs.getString(PREF_LLM_SUGGEST_BASE_URL, LlmNextWordEngine.DEFAULT_BASE_URL)
                ?: LlmNextWordEngine.DEFAULT_BASE_URL
        )
    }
    var llmSuggestApiKey by run {
        mutableStateOf(prefs.getString(PREF_LLM_SUGGEST_API_KEY, "") ?: "")
    }
    var llmSuggestModel by run {
        mutableStateOf(
            prefs.getString(PREF_LLM_SUGGEST_MODEL, LlmNextWordEngine.DEFAULT_MODEL)
                ?: LlmNextWordEngine.DEFAULT_MODEL
        )
    }
    val llmTestEngine = run { LlmNextWordEngine() }
    var llmTestBusy by run { mutableStateOf(false) }
    var llmTestResult by run { mutableStateOf<Pair<Boolean, String>?>(null) }
    var llmTestJob by run { mutableStateOf<Job?>(null) }
    var flickUpEnabled by run {
        mutableStateOf(prefs.getBoolean(PREF_FLICK_UP_ENABLED, true))
    }
    var flickDownUppercase by run {
        mutableStateOf(prefs.getBoolean(PREF_FLICK_DOWN_UPPERCASE, false))
    }
    var smartDigitPunct by run {
        mutableStateOf(prefs.getBoolean(PREF_SMART_DIGIT_PUNCT, true))
    }
    var t9PunctOrder by run {
        mutableStateOf(parseT9PunctOrderPref(prefs.getString(PREF_T9_PUNCT_ORDER, DEFAULT_T9_PUNCT_ORDER_PREF)))
    }
    var fancyTextStyleId by run {
        mutableStateOf(
            FancyTextStyle.fromId(prefs.getString(PREF_FANCY_TEXT_STYLE, FancyTextStyle.OFF.id)).id
        )
    }
    var englishLetterMode by run {
        mutableStateOf(prefs.getBoolean(PREF_ENGLISH_LETTER_MODE, false))
    }
    var twoRowCandidateMode by run {
        mutableStateOf(prefs.getBoolean(PREF_TWO_ROW_CANDIDATES, true))
    }
    var toolbarOrder by run {
        val rawOrder = prefs.getString(NeximeInputMethodService.PREF_TOOLBAR_ORDER, null)
            ?: prefs.getString(PREF_LEGACY_TOOLBAR_ORDER_ALIAS, null)
        mutableStateOf(resolveFullToolbarOrder(NeximeInputMethodService.parseToolbarOrder(rawOrder)))
    }
    var hiddenToolbarTools by mutableStateOf(
        prefs.getStringSet(NeximeInputMethodService.PREF_HIDDEN_TOOLBAR_TOOLS, null).orEmpty().toSet()
    )
    var translateDirectionId by run {
        val rawDir = prefs.getString(PREF_TRANSLATE_DIRECTION, null)
            ?: prefs.getString(PREF_INLINE_TRANSLATE_DIRECTION_ALIAS, null)
        mutableStateOf(normalizeTranslateDirectionPref(rawDir))
    }
    var quickPhrases by run {
        mutableStateOf(quickPhraseStore.getAll())
    }

    // Live 2-step IME onboarding state
    var onboardingStatus by run {
        mutableStateOf(activity.inspectImeOnboardingStatus(context))
    }

    // Personal text shortcuts & blocked words state
    var userShortcuts by run { mutableStateOf<List<UserShortcut>>(emptyList()) }
    var blockedWords by run { mutableStateOf<List<String>>(emptyList()) }
    val lastSelfQuickPhrasesEpoch = run { AtomicLong(-1L) }
    val lastSelfShortcutsEpoch = run { AtomicLong(-1L) }

    var userDictCount by run { mutableIntStateOf(0) }
    var externalDictCount by run { mutableIntStateOf(0) }
    var dictImportStatus by run { mutableStateOf("") }
    var isDictBusy by run { mutableStateOf(false) }

    var ggufPresent by run { mutableStateOf(false) }
    var ggufSizeMb by run { mutableIntStateOf(0) }
    var chiboardGgufPresent by run { mutableStateOf(false) }
    var chiboardGgufSizeMb by run { mutableIntStateOf(0) }
    var installedGgufModels by run { mutableStateOf<List<InstalledGgufModel>>(emptyList()) }
    var selectedMainGgufFile by run {
        mutableStateOf(prefs.getString(NeximeInputMethodService.PREF_SELECTED_GGUF_FILE, null))
    }
    var selectedChiboardGgufFile by run {
        mutableStateOf(prefs.getString(NeximeInputMethodService.PREF_SELECTED_CHIBOARD_GGUF_FILE, null))
    }
    var sqlitePresent by run { mutableStateOf(false) }
    var importStatus by run { mutableStateOf("") }
    var isGgufBusy by run { mutableStateOf(false) }
    var ggufDownloadProgress by run { mutableStateOf<Float?>(null) }
    var activeGgufDownloadId by run { mutableStateOf<String?>(null) }
    var ggufDownloadCancelFlag by run { mutableStateOf<java.util.concurrent.atomic.AtomicBoolean?>(null) }
    var sandboxText by run { mutableStateOf("") }
    var initialLoadDone by run { mutableStateOf(false) }

    var dictCountJob by run { mutableStateOf<Job?>(null) }

    var hasMicPermission by run {
        mutableStateOf(VoicePermissionActivity.hasAudioPermission(context))
    }
    var voiceServiceAvailable by run {
        mutableStateOf(
            AndroidVoiceInputController.isStandardRecognitionAvailable(context) ||
                AndroidVoiceInputController.isOnDeviceRecognitionAvailable(context)
        )
    }
    var onDeviceVoiceSupported by run {
        mutableStateOf(AndroidVoiceInputController.isOnDeviceRecognitionAvailable(context))
    }
    var hasScreenshotMediaPerm by run {
        mutableStateOf(MediaPermissionActivity.hasFullMediaPermission(context))
    }
    var hasPartialMediaPerm by run {
        mutableStateOf(MediaPermissionActivity.hasPartialMediaPermissionOnly(context))
    }

    fun applyGgufInventory(sqliteOk: Boolean, inventory: GgufInventorySnapshot) {
        sqlitePresent = sqliteOk
        installedGgufModels = inventory.models
        val activeMain = inventory.activeMainModel
        val activeChiboard = inventory.activeChiboardModel
        ggufPresent = activeMain != null
        ggufSizeMb = activeMain?.sizeMb ?: 0
        chiboardGgufPresent = activeChiboard != null
        chiboardGgufSizeMb = activeChiboard?.sizeMb ?: 0
        if (activeMain != null && selectedMainGgufFile != activeMain.fileName) {
            selectedMainGgufFile = activeMain.fileName
        } else if (activeMain == null && selectedMainGgufFile != null) {
            selectedMainGgufFile = null
        }
        if (activeChiboard != null && selectedChiboardGgufFile != activeChiboard.fileName) {
            selectedChiboardGgufFile = activeChiboard.fileName
        } else if (activeChiboard == null && selectedChiboardGgufFile != null) {
            selectedChiboardGgufFile = null
        }
    }

    suspend fun refreshGgufInventorySuspend() {
        val mainPref = prefs.getString(NeximeInputMethodService.PREF_SELECTED_GGUF_FILE, selectedMainGgufFile)
        val cbPref = prefs.getString(NeximeInputMethodService.PREF_SELECTED_CHIBOARD_GGUF_FILE, selectedChiboardGgufFile)
        val (sqliteOk, inventory) = withContext(Dispatchers.IO) {
            val sqOk = sqliteTarget.exists() && sqliteTarget.length() >= SettingsActivity.MIN_VALID_SQLITE_BYTES
            val inv = GgufModelCatalog.scanInstalledModels(modelsDir, mainPref, cbPref)
            sqOk to inv
        }
        applyGgufInventory(sqliteOk, inventory)
    }

    suspend fun refreshShortcutsSuspend() {
        val diskList = withContext(Dispatchers.IO) {
            UserLearningDictionary.readUserShortcutsIo(appContext)
        }
        userShortcuts = diskList
    }

    suspend fun refreshBlockedWordsSuspend() {
        val diskSet = withContext(Dispatchers.IO) {
            UserLearningDictionary.readBlockedWordsIo(appContext)
        }
        blockedWords = diskSet.sorted()
    }

    suspend fun refreshQuickPhrasesSuspend() {
        val loaded = withContext(Dispatchers.IO) {
            quickPhraseStore.reloadFromDisk()
        }
        quickPhrases = loaded
    }

    suspend fun refreshDictCountsSuspend() {
        val (uCount, extCount) = withContext(Dispatchers.IO) {
            activity.readUserDictCount(userDictTarget) to activity.readExternalDictCount(userDictTarget)
        }
        userDictCount = uCount
        externalDictCount = extCount
        refreshShortcutsSuspend()
        refreshBlockedWordsSuspend()
        refreshQuickPhrasesSuspend()
    }

    fun refreshDictCountsAsync() {
        dictCountJob?.cancel()
        dictCountJob = scope.launch {
            refreshDictCountsSuspend()
        }
    }

    fun syncFromSharedPreferenceChange(sp: SharedPreferences, key: String?) {
        when (key) {
            NeximeInputMethodService.PREF_SCHEMA_ID,
            NeximeInputMethodService.PREF_INPUT_LANGUAGE,
            NeximeInputMethodService.PREF_RECENT_INPUT_LANGUAGES -> {
                keyboardLayoutSelection = readKeyboardLayoutSelection(sp)
            }
            NeximeInputMethodService.PREF_THEME_MODE -> {
                themeMode = sp.getString(NeximeInputMethodService.PREF_THEME_MODE, "system") ?: "system"
            }
            NeximeInputMethodService.PREF_BOTTOM_PADDING_DP -> {
                bottomPaddingDp = sp.getInt(NeximeInputMethodService.PREF_BOTTOM_PADDING_DP, NeximeInputMethodService.DEFAULT_BOTTOM_PADDING_DP).coerceIn(0, 96)
            }
            NeximeInputMethodService.PREF_RESPECT_NAV_BAR_INSET -> {
                respectNavBarInset = sp.getBoolean(NeximeInputMethodService.PREF_RESPECT_NAV_BAR_INSET, true)
            }
            NeximeInputMethodService.PREF_KEYBOARD_HEIGHT_PERCENT -> {
                keyboardHeightPercent = sp.getInt(NeximeInputMethodService.PREF_KEYBOARD_HEIGHT_PERCENT, 100).coerceIn(75, 130)
            }
            NeximeInputMethodService.PREF_KEYBOARD_WIDTH_PERCENT -> {
                keyboardWidthPercent = sp.getInt(NeximeInputMethodService.PREF_KEYBOARD_WIDTH_PERCENT, 100).coerceIn(72, 100)
            }
            NeximeInputMethodService.PREF_KEYBOARD_OFFSET_X_DP -> {
                keyboardOffsetXDp = sp.getInt(NeximeInputMethodService.PREF_KEYBOARD_OFFSET_X_DP, 0).coerceIn(-80, 80)
            }
            NeximeInputMethodService.PREF_ONE_HANDED_MODE -> {
                val rawOh = sp.getString(NeximeInputMethodService.PREF_ONE_HANDED_MODE, "off") ?: "off"
                oneHandedMode = if (rawOh == "left" || rawOh == "right") rawOh else "off"
            }
            NeximeInputMethodService.PREF_SHOW_NUMBER_ROW -> {
                showNumberRow = sp.getBoolean(NeximeInputMethodService.PREF_SHOW_NUMBER_ROW, false)
            }
            NeximeInputMethodService.PREF_SHOW_SHUANGPIN_HINTS -> {
                showShuangpinHints = sp.getBoolean(NeximeInputMethodService.PREF_SHOW_SHUANGPIN_HINTS, false)
            }
            NeximeInputMethodService.PREF_HIDE_JAPANESE -> {
                hideJapaneseInput = sp.getBoolean(NeximeInputMethodService.PREF_HIDE_JAPANESE, false)
                keyboardLayoutSelection = readKeyboardLayoutSelection(sp)
            }
            NeximeInputMethodService.PREF_INLINE_COMPOSING -> {
                inlineComposing = sp.getBoolean(NeximeInputMethodService.PREF_INLINE_COMPOSING, NeximeInputMethodService.DEFAULT_INLINE_COMPOSING)
            }
            NeximeInputMethodService.PREF_HAPTIC_ENABLED -> {
                hapticEnabled = sp.getBoolean(NeximeInputMethodService.PREF_HAPTIC_ENABLED, true)
            }
            NeximeInputMethodService.PREF_TYPO_TOLERANT -> {
                typoTolerant = sp.getBoolean(NeximeInputMethodService.PREF_TYPO_TOLERANT, true)
            }
            NeximeInputMethodService.PREF_VOICE_LANGUAGE_MODE -> {
                voiceLanguageMode = VoiceInputLogic.normalizeLanguageModePref(
                    sp.getString(
                        NeximeInputMethodService.PREF_VOICE_LANGUAGE_MODE,
                        VoiceInputLogic.VOICE_LANG_MODE_AUTO
                    )
                )
            }
            NeximeInputMethodService.PREF_VOICE_PREFER_ON_DEVICE -> {
                voicePreferOnDevice = sp.getBoolean(
                    NeximeInputMethodService.PREF_VOICE_PREFER_ON_DEVICE,
                    false
                )
            }
            PREF_COLOR_PRESET -> {
                colorPreset = NeximeColorPreset.fromId(
                    sp.getString(PREF_COLOR_PRESET, NeximeColorPreset.DYNAMIC.id)
                ).id
            }
            PREF_SHOW_KEY_BORDERS -> {
                showKeyBorders = sp.getBoolean(PREF_SHOW_KEY_BORDERS, true)
            }
            PREF_KEY_PREVIEW_POPUP -> {
                keyPreviewPopup = sp.getBoolean(PREF_KEY_PREVIEW_POPUP, true)
            }
            PREF_LONG_PRESS_DELAY_MS -> {
                longPressDelayMs = sp.getInt(PREF_LONG_PRESS_DELAY_MS, 280).coerceIn(150, 600)
            }
            NeximeInputMethodService.PREF_HANDWRITING_AUTO_COMMIT_MS -> {
                handwritingAutoCommitMs = sp.getInt(NeximeInputMethodService.PREF_HANDWRITING_AUTO_COMMIT_MS, 0)
            }
            NeximeInputMethodService.PREF_HANDWRITING_FULL_SCREEN -> {
                handwritingFullScreen = sp.getBoolean(NeximeInputMethodService.PREF_HANDWRITING_FULL_SCREEN, false)
            }
            PREF_KEY_SOUND_ENABLED -> {
                keySoundEnabled = sp.getBoolean(PREF_KEY_SOUND_ENABLED, false)
            }
            PREF_KEY_SOUND_VOLUME -> {
                keySoundVolume = sp.getInt(PREF_KEY_SOUND_VOLUME, 50).coerceIn(0, 100)
            }
            PREF_HAPTIC_STRENGTH_MS, PREF_HAPTIC_INTENSITY -> {
                hapticIntensity = readHapticIntensity(sp)
            }
            PREF_KEY_FEEDBACK_STYLE -> {
                keyFeedbackStyle = KeyFeedbackStyle.fromId(sp.getString(PREF_KEY_FEEDBACK_STYLE, null))
            }
            PREF_AUTO_CAP_ENABLED -> {
                autoCapEnabled = sp.getBoolean(PREF_AUTO_CAP_ENABLED, true)
            }
            PREF_DOUBLE_SPACE_PERIOD -> {
                doubleSpacePeriod = sp.getBoolean(PREF_DOUBLE_SPACE_PERIOD, true)
            }
            PREF_GLIDE_TYPING_ENABLED -> {
                glideTypingEnabled = sp.getBoolean(PREF_GLIDE_TYPING_ENABLED, true)
            }
            PREF_CHINESE_AUTO_PAIR -> {
                chineseAutoPair = sp.getBoolean(PREF_CHINESE_AUTO_PAIR, true)
            }
            PREF_FLOATING_MODE -> {
                floatingMode = sp.getBoolean(PREF_FLOATING_MODE, false)
            }
            PREF_FUZZY_PINYIN_CONFIG -> {
                fuzzyConfig = FuzzyPinyinConfig.fromPrefString(
                    sp.getString(PREF_FUZZY_PINYIN_CONFIG, null)
                )
            }
            PREF_VOICE_CONTINUOUS -> {
                voiceContinuous = sp.getBoolean(PREF_VOICE_CONTINUOUS, true)
            }
            PREF_CLOUD_SUGGESTIONS_ENABLED -> {
                cloudSuggestionsEnabled = sp.getBoolean(PREF_CLOUD_SUGGESTIONS_ENABLED, true)
            }
            PREF_CLOUD_PROVIDER -> {
                cloudProvider = CloudProvider.fromId(
                    sp.getString(PREF_CLOUD_PROVIDER, CloudProvider.AUTO.id)
                ).id
            }
            PREF_CLOUD_WIFI_ONLY -> {
                cloudWifiOnly = sp.getBoolean(PREF_CLOUD_WIFI_ONLY, false)
            }
            PREF_LLM_SUGGEST_ENABLED -> {
                llmSuggestEnabled = sp.getBoolean(PREF_LLM_SUGGEST_ENABLED, false)
            }
            PREF_LLM_SUGGEST_BASE_URL -> {
                val next = sp.getString(
                    PREF_LLM_SUGGEST_BASE_URL,
                    LlmNextWordEngine.DEFAULT_BASE_URL
                ) ?: LlmNextWordEngine.DEFAULT_BASE_URL
                if (next != llmSuggestBaseUrl.trim()) {
                    llmSuggestBaseUrl = next
                }
            }
            PREF_LLM_SUGGEST_API_KEY -> {
                val next = sp.getString(PREF_LLM_SUGGEST_API_KEY, "") ?: ""
                if (next != llmSuggestApiKey.trim()) {
                    llmSuggestApiKey = next
                }
            }
            PREF_LLM_SUGGEST_MODEL -> {
                val next = sp.getString(
                    PREF_LLM_SUGGEST_MODEL,
                    LlmNextWordEngine.DEFAULT_MODEL
                ) ?: LlmNextWordEngine.DEFAULT_MODEL
                if (next != llmSuggestModel.trim()) {
                    llmSuggestModel = next
                }
            }
            PREF_VOICE_BACKEND_MODE -> {
                voiceBackendMode = VoiceAsrConfig.normalizeBackendMode(
                    sp.getString(PREF_VOICE_BACKEND_MODE, VoiceAsrConfig.BACKEND_EXAPI)
                )
            }
            PREF_VOICE_API_FORMAT -> {
                voiceApiFormat = VoiceAsrConfig.normalizeApiFormat(
                    sp.getString(PREF_VOICE_API_FORMAT, VoiceAsrConfig.FORMAT_WHISPER)
                )
            }
            PREF_VOICE_API_BASE_URL -> {
                val next = sp.getString(PREF_VOICE_API_BASE_URL, "") ?: ""
                if (next != voiceApiBaseUrl.trim()) {
                    voiceApiBaseUrl = next
                }
            }
            PREF_VOICE_API_KEY -> {
                val next = sp.getString(PREF_VOICE_API_KEY, "") ?: ""
                if (next != voiceApiKey.trim()) {
                    voiceApiKey = next
                }
            }
            PREF_VOICE_API_MODEL -> {
                val next = sp.getString(
                    PREF_VOICE_API_MODEL,
                    VoiceAsrConfig.DEFAULT_MODEL
                ) ?: VoiceAsrConfig.DEFAULT_MODEL
                if (next != voiceApiModel.trim()) {
                    voiceApiModel = next
                }
            }
            PREF_VOICE_API_PROMPT -> {
                val next = sp.getString(PREF_VOICE_API_PROMPT, "") ?: ""
                if (next != voiceApiPrompt.trim()) {
                    voiceApiPrompt = next
                }
            }
            PREF_FLICK_UP_ENABLED -> {
                flickUpEnabled = sp.getBoolean(PREF_FLICK_UP_ENABLED, true)
            }
            PREF_FLICK_DOWN_UPPERCASE -> {
                flickDownUppercase = sp.getBoolean(PREF_FLICK_DOWN_UPPERCASE, false)
            }
            PREF_SMART_DIGIT_PUNCT -> {
                smartDigitPunct = sp.getBoolean(PREF_SMART_DIGIT_PUNCT, true)
            }
            PREF_T9_PUNCT_ORDER -> {
                t9PunctOrder = parseT9PunctOrderPref(
                    sp.getString(PREF_T9_PUNCT_ORDER, DEFAULT_T9_PUNCT_ORDER_PREF)
                )
            }
            PREF_FANCY_TEXT_STYLE -> {
                fancyTextStyleId = FancyTextStyle.fromId(
                    sp.getString(PREF_FANCY_TEXT_STYLE, FancyTextStyle.OFF.id)
                ).id
            }
            PREF_ENGLISH_LETTER_MODE -> {
                englishLetterMode = sp.getBoolean(PREF_ENGLISH_LETTER_MODE, false)
            }
            PREF_TWO_ROW_CANDIDATES -> {
                twoRowCandidateMode = sp.getBoolean(PREF_TWO_ROW_CANDIDATES, true)
            }
            NeximeInputMethodService.PREF_TOOLBAR_ORDER,
            PREF_LEGACY_TOOLBAR_ORDER_ALIAS -> {
                val rawOrder = sp.getString(NeximeInputMethodService.PREF_TOOLBAR_ORDER, null)
                    ?: sp.getString(PREF_LEGACY_TOOLBAR_ORDER_ALIAS, null)
                toolbarOrder = resolveFullToolbarOrder(NeximeInputMethodService.parseToolbarOrder(rawOrder))
            }
            NeximeInputMethodService.PREF_HIDDEN_TOOLBAR_TOOLS -> {
                hiddenToolbarTools = sp.getStringSet(key, null).orEmpty().toSet()
            }
            PREF_TRANSLATE_DIRECTION,
            PREF_INLINE_TRANSLATE_DIRECTION_ALIAS -> {
                val rawDir = sp.getString(PREF_TRANSLATE_DIRECTION, null)
                    ?: sp.getString(PREF_INLINE_TRANSLATE_DIRECTION_ALIAS, null)
                translateDirectionId = normalizeTranslateDirectionPref(rawDir)
            }
            PREF_QUICK_PHRASES_EPOCH -> {
                val incoming = sp.getLongCompat(PREF_QUICK_PHRASES_EPOCH, 0L)
                if (incoming == 0L || incoming != lastSelfQuickPhrasesEpoch.get()) {
                    scope.launch { refreshQuickPhrasesSuspend() }
                }
            }
            PREF_SHORTCUTS_EPOCH -> {
                val incoming = sp.getLongCompat(PREF_SHORTCUTS_EPOCH, 0L)
                if (incoming == 0L || incoming != lastSelfShortcutsEpoch.get()) {
                    refreshDictCountsAsync()
                }
            }
            NeximeInputMethodService.PREF_USER_DICT_EPOCH,
            NeximeInputMethodService.PREF_EXTERNAL_DICT_EPOCH -> {
                refreshDictCountsAsync()
            }
            null -> {
                keyboardLayoutSelection = readKeyboardLayoutSelection(sp)
                themeMode = sp.getString(NeximeInputMethodService.PREF_THEME_MODE, "system") ?: "system"
                bottomPaddingDp = sp.getInt(NeximeInputMethodService.PREF_BOTTOM_PADDING_DP, NeximeInputMethodService.DEFAULT_BOTTOM_PADDING_DP).coerceIn(0, 96)
                respectNavBarInset = sp.getBoolean(NeximeInputMethodService.PREF_RESPECT_NAV_BAR_INSET, true)
                keyboardHeightPercent = sp.getInt(NeximeInputMethodService.PREF_KEYBOARD_HEIGHT_PERCENT, 100).coerceIn(75, 130)
                keyboardWidthPercent = sp.getInt(NeximeInputMethodService.PREF_KEYBOARD_WIDTH_PERCENT, 100).coerceIn(72, 100)
                keyboardOffsetXDp = sp.getInt(NeximeInputMethodService.PREF_KEYBOARD_OFFSET_X_DP, 0).coerceIn(-80, 80)
                val rawOh = sp.getString(NeximeInputMethodService.PREF_ONE_HANDED_MODE, "off") ?: "off"
                oneHandedMode = if (rawOh == "left" || rawOh == "right") rawOh else "off"
                showNumberRow = sp.getBoolean(NeximeInputMethodService.PREF_SHOW_NUMBER_ROW, false)
                showShuangpinHints = sp.getBoolean(NeximeInputMethodService.PREF_SHOW_SHUANGPIN_HINTS, false)
                hideJapaneseInput = sp.getBoolean(NeximeInputMethodService.PREF_HIDE_JAPANESE, false)
                inlineComposing = sp.getBoolean(NeximeInputMethodService.PREF_INLINE_COMPOSING, NeximeInputMethodService.DEFAULT_INLINE_COMPOSING)
                hapticEnabled = sp.getBoolean(NeximeInputMethodService.PREF_HAPTIC_ENABLED, true)
                typoTolerant = sp.getBoolean(NeximeInputMethodService.PREF_TYPO_TOLERANT, true)
                voiceLanguageMode = VoiceInputLogic.normalizeLanguageModePref(
                    sp.getString(
                        NeximeInputMethodService.PREF_VOICE_LANGUAGE_MODE,
                        VoiceInputLogic.VOICE_LANG_MODE_AUTO
                    )
                )
                voicePreferOnDevice = sp.getBoolean(
                    NeximeInputMethodService.PREF_VOICE_PREFER_ON_DEVICE,
                    false
                )
                colorPreset = NeximeColorPreset.fromId(
                    sp.getString(PREF_COLOR_PRESET, NeximeColorPreset.DYNAMIC.id)
                ).id
                showKeyBorders = sp.getBoolean(PREF_SHOW_KEY_BORDERS, true)
                keyPreviewPopup = sp.getBoolean(PREF_KEY_PREVIEW_POPUP, true)
                longPressDelayMs = sp.getInt(PREF_LONG_PRESS_DELAY_MS, 280).coerceIn(150, 600)
                handwritingAutoCommitMs = sp.getInt(NeximeInputMethodService.PREF_HANDWRITING_AUTO_COMMIT_MS, 0)
                handwritingFullScreen = sp.getBoolean(NeximeInputMethodService.PREF_HANDWRITING_FULL_SCREEN, false)
                keySoundEnabled = sp.getBoolean(PREF_KEY_SOUND_ENABLED, false)
                keySoundVolume = sp.getInt(PREF_KEY_SOUND_VOLUME, 50).coerceIn(0, 100)
                hapticIntensity = readHapticIntensity(sp)
                keyFeedbackStyle = KeyFeedbackStyle.fromId(sp.getString(PREF_KEY_FEEDBACK_STYLE, null))
                autoCapEnabled = sp.getBoolean(PREF_AUTO_CAP_ENABLED, true)
                doubleSpacePeriod = sp.getBoolean(PREF_DOUBLE_SPACE_PERIOD, true)
                glideTypingEnabled = sp.getBoolean(PREF_GLIDE_TYPING_ENABLED, true)
                chineseAutoPair = sp.getBoolean(PREF_CHINESE_AUTO_PAIR, true)
                floatingMode = sp.getBoolean(PREF_FLOATING_MODE, false)
                fuzzyConfig = FuzzyPinyinConfig.fromPrefString(
                    sp.getString(PREF_FUZZY_PINYIN_CONFIG, null)
                )
                voiceContinuous = sp.getBoolean(PREF_VOICE_CONTINUOUS, true)
                cloudSuggestionsEnabled = sp.getBoolean(PREF_CLOUD_SUGGESTIONS_ENABLED, true)
                cloudProvider = CloudProvider.fromId(
                    sp.getString(PREF_CLOUD_PROVIDER, CloudProvider.AUTO.id)
                ).id
                cloudWifiOnly = sp.getBoolean(PREF_CLOUD_WIFI_ONLY, false)
                llmSuggestEnabled = sp.getBoolean(PREF_LLM_SUGGEST_ENABLED, false)
                llmSuggestBaseUrl = sp.getString(
                    PREF_LLM_SUGGEST_BASE_URL,
                    LlmNextWordEngine.DEFAULT_BASE_URL
                ) ?: LlmNextWordEngine.DEFAULT_BASE_URL
                llmSuggestApiKey = sp.getString(PREF_LLM_SUGGEST_API_KEY, "") ?: ""
                llmSuggestModel = sp.getString(
                    PREF_LLM_SUGGEST_MODEL,
                    LlmNextWordEngine.DEFAULT_MODEL
                ) ?: LlmNextWordEngine.DEFAULT_MODEL
                voiceBackendMode = VoiceAsrConfig.normalizeBackendMode(
                    sp.getString(PREF_VOICE_BACKEND_MODE, VoiceAsrConfig.BACKEND_EXAPI)
                )
                voiceApiFormat = VoiceAsrConfig.normalizeApiFormat(
                    sp.getString(PREF_VOICE_API_FORMAT, VoiceAsrConfig.FORMAT_WHISPER)
                )
                voiceApiBaseUrl = sp.getString(PREF_VOICE_API_BASE_URL, "") ?: ""
                voiceApiKey = sp.getString(PREF_VOICE_API_KEY, "") ?: ""
                voiceApiModel = sp.getString(
                    PREF_VOICE_API_MODEL,
                    VoiceAsrConfig.DEFAULT_MODEL
                ) ?: VoiceAsrConfig.DEFAULT_MODEL
                voiceApiPrompt = sp.getString(PREF_VOICE_API_PROMPT, "") ?: ""
                flickUpEnabled = sp.getBoolean(PREF_FLICK_UP_ENABLED, true)
                flickDownUppercase = sp.getBoolean(PREF_FLICK_DOWN_UPPERCASE, false)
                smartDigitPunct = sp.getBoolean(PREF_SMART_DIGIT_PUNCT, true)
                t9PunctOrder = parseT9PunctOrderPref(
                    sp.getString(PREF_T9_PUNCT_ORDER, DEFAULT_T9_PUNCT_ORDER_PREF)
                )
                fancyTextStyleId = FancyTextStyle.fromId(
                    sp.getString(PREF_FANCY_TEXT_STYLE, FancyTextStyle.OFF.id)
                ).id
                englishLetterMode = sp.getBoolean(PREF_ENGLISH_LETTER_MODE, false)
                twoRowCandidateMode = sp.getBoolean(PREF_TWO_ROW_CANDIDATES, true)
                val rawOrder = sp.getString(NeximeInputMethodService.PREF_TOOLBAR_ORDER, null)
                    ?: sp.getString(PREF_LEGACY_TOOLBAR_ORDER_ALIAS, null)
                toolbarOrder = resolveFullToolbarOrder(NeximeInputMethodService.parseToolbarOrder(rawOrder))
                hiddenToolbarTools = sp.getStringSet(NeximeInputMethodService.PREF_HIDDEN_TOOLBAR_TOOLS, null).orEmpty().toSet()
                val rawDir = sp.getString(PREF_TRANSLATE_DIRECTION, null)
                    ?: sp.getString(PREF_INLINE_TRANSLATE_DIRECTION_ALIAS, null)
                translateDirectionId = normalizeTranslateDirectionPref(rawDir)
                refreshDictCountsAsync()
            }
        }
    }
}

@get:StringRes
internal val NeximeColorPreset.settingsLabelRes: Int
    get() = when (this) {
        NeximeColorPreset.DYNAMIC -> R.string.settings_dynamic_color
        NeximeColorPreset.DEFAULT_BLUE -> R.string.settings_default_blue
        NeximeColorPreset.AMOLED_BLACK -> R.string.settings_amoled_black
        NeximeColorPreset.SAGE -> R.string.settings_sage_green
        NeximeColorPreset.ROSE -> R.string.settings_twilight_rose
        NeximeColorPreset.SAND -> R.string.settings_warm_sand
        NeximeColorPreset.SLATE -> R.string.settings_slate_gray
    }

@get:StringRes
internal val QuickPhraseCategory.settingsLabelRes: Int
    get() = when (this) {
        QuickPhraseCategory.REPLY -> R.string.settings_replies
        QuickPhraseCategory.CONTACT -> R.string.settings_addresses_and_contacts
        QuickPhraseCategory.WORK -> R.string.settings_work
        QuickPhraseCategory.CUSTOM -> R.string.settings_custom
    }

@get:StringRes
internal val FancyTextStyle.settingsLabelRes: Int
    get() = when (this) {
        FancyTextStyle.OFF -> R.string.settings_off_2
        FancyTextStyle.BUBBLE -> R.string.settings_circled
        FancyTextStyle.BOLD_SERIF -> R.string.settings_bold
        FancyTextStyle.SCRIPT -> R.string.settings_script
        FancyTextStyle.MONO -> R.string.settings_monospace
        FancyTextStyle.STRIKETHROUGH -> R.string.settings_strikethrough
        FancyTextStyle.BRACKETS -> R.string.settings_brackets
        FancyTextStyle.SPARKLE -> R.string.settings_stars
        FancyTextStyle.FLORAL -> R.string.settings_flowers
        FancyTextStyle.KAOMOJI_TAIL -> R.string.settings_kaomoji_suffix
    }

@get:StringRes
internal val CloudProvider.settingsLabelRes: Int
    get() = when (this) {
        CloudProvider.AUTO -> R.string.settings_auto
        CloudProvider.BAIDU -> R.string.settings_baidu_direct
        CloudProvider.GOOGLE -> R.string.settings_google
        CloudProvider.BING -> R.string.settings_bing
    }

@get:StringRes
internal val SpeechField.settingsLabelRes: Int
    get() = when (this) {
        SpeechField.API_KEY -> R.string.settings_api_key_token
        SpeechField.API_SECRET -> R.string.settings_api_secret
        SpeechField.APP_ID -> R.string.settings_app_id
        SpeechField.SECRET_ID -> R.string.settings_secret_id
        SpeechField.SECRET_KEY -> R.string.settings_secret_key
        SpeechField.ACCOUNT_ID -> R.string.settings_account_id
        SpeechField.GATEWAY -> R.string.settings_ai_gateway
        SpeechField.REGION -> R.string.settings_region
        SpeechField.MODEL -> R.string.settings_model_optional
        SpeechField.LANGUAGE -> R.string.settings_language_code_optional
    }

@get:StringRes
internal val SpeechProvider.settingsLabelRes: Int
    get() = when (this) {
        SpeechProvider.IFLYTEK -> R.string.settings_iflytek
        SpeechProvider.CLOUDFLARE -> R.string.settings_cloudflare_workers_ai
        SpeechProvider.TENCENT -> R.string.settings_tencent_cloud_asr
        SpeechProvider.AZURE -> R.string.settings_azure_speech
        SpeechProvider.CARTESIA -> R.string.settings_cartesia
        SpeechProvider.GOOGLE -> R.string.settings_google_cloud_stt_v1
        SpeechProvider.DEEPGRAM -> R.string.settings_deepgram
        SpeechProvider.ASSEMBLY -> R.string.settings_assemblyai
        SpeechProvider.SPEECHMATICS -> R.string.settings_speechmatics
    }
