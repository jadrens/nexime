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

@Composable
internal fun SettingsActivity.RenderBoundSettingsScreen(
    hostState: SettingsHostState,
    useDarkTheme: Boolean,
    externalDictPicker: ManagedActivityResultLauncher<Array<String>, Uri?>,
    ggufPicker: ManagedActivityResultLauncher<Array<String>, Uri?>,
    micPermLauncher: ManagedActivityResultLauncher<String, Boolean>,
    screenshotPermLauncher: ManagedActivityResultLauncher<String, Boolean>
) = with(hostState) {
    val personalDictionaryMigration = rememberPersonalDictionaryMigration(hostState)
    NeximeSettingsScreen(
        useDarkTheme = useDarkTheme,
        deepLinkCategory = deepLinkCategory,
        deepLinkSection = deepLinkSection,
        deepLinkEpoch = deepLinkEpoch,
        imeEnabled = onboardingStatus.isEnabled,
        imeDefault = onboardingStatus.isDefault,
        keyboardLayoutSelection = keyboardLayoutSelection,
        onSelectKeyboardLayout = { selection ->
            selection.persist(prefs)
            keyboardLayoutSelection = readKeyboardLayoutSelection(prefs)
        },
        themeMode = themeMode,
        colorPreset = colorPreset,
        showKeyBorders = showKeyBorders,
        keyPreviewPopup = keyPreviewPopup,
        longPressDelayMs = longPressDelayMs,
        handwritingAutoCommitMs = handwritingAutoCommitMs,
        handwritingFullScreen = handwritingFullScreen,
        keySoundEnabled = keySoundEnabled,
        keySoundVolume = keySoundVolume,
        hapticIntensity = hapticIntensity,
        keyFeedbackStyle = keyFeedbackStyle,
        autoCapEnabled = autoCapEnabled,
        doubleSpacePeriod = doubleSpacePeriod,
        glideTypingEnabled = glideTypingEnabled,
        chineseAutoPair = chineseAutoPair,
        floatingMode = floatingMode,
        fuzzyConfig = fuzzyConfig,
        cloudSuggestionsEnabled = cloudSuggestionsEnabled,
        cloudProvider = cloudProvider,
        cloudWifiOnly = cloudWifiOnly,
        llmSuggestEnabled = llmSuggestEnabled,
        llmSuggestBaseUrl = llmSuggestBaseUrl,
        llmSuggestApiKey = llmSuggestApiKey,
        llmSuggestModel = llmSuggestModel,
        llmTestBusy = llmTestBusy,
        llmTestResult = llmTestResult,
        flickUpEnabled = flickUpEnabled,
        flickDownUppercase = flickDownUppercase,
        smartDigitPunct = smartDigitPunct,
        t9PunctOrder = t9PunctOrder,
        fancyTextStyleId = fancyTextStyleId,
        englishLetterMode = englishLetterMode,
        twoRowCandidateMode = twoRowCandidateMode,
        toolbarOrder = toolbarOrder,
        hiddenToolbarTools = hiddenToolbarTools,
        translateDirectionId = translateDirectionId,
        quickPhrases = quickPhrases,
        voiceContinuous = voiceContinuous,
        hasScreenshotMediaPerm = hasScreenshotMediaPerm,
        hasPartialMediaPerm = hasPartialMediaPerm,
        userShortcuts = userShortcuts,
        blockedWords = blockedWords,
        bottomPaddingDp = bottomPaddingDp,
        respectNavBarInset = respectNavBarInset,
        keyboardHeightPercent = keyboardHeightPercent,
        keyboardWidthPercent = keyboardWidthPercent,
        keyboardOffsetXDp = keyboardOffsetXDp,
        oneHandedMode = oneHandedMode,
        showNumberRow = showNumberRow,
        showShuangpinHints = showShuangpinHints,
        hideJapaneseInput = hideJapaneseInput,
        inlineComposing = inlineComposing,
        hapticEnabled = hapticEnabled,
        typoTolerant = typoTolerant,
        hasMicPermission = hasMicPermission,
        voiceServiceAvailable = voiceServiceAvailable,
        onDeviceVoiceSupported = onDeviceVoiceSupported,
        voiceLanguageMode = voiceLanguageMode,
        voicePreferOnDevice = voicePreferOnDevice,
        voiceBackendMode = voiceBackendMode,
        voiceApiFormat = voiceApiFormat,
        voiceApiBaseUrl = voiceApiBaseUrl,
        voiceApiKey = voiceApiKey,
        voiceApiModel = voiceApiModel,
        voiceApiPrompt = voiceApiPrompt,
        voiceTestBusy = voiceTestBusy,
        voiceTestResult = voiceTestResult,
        userDictCount = userDictCount,
        externalDictCount = externalDictCount,
        dictImportStatus = dictImportStatus,
        isDictBusy = isDictBusy,
        ggufPresent = ggufPresent,
        ggufSizeMb = ggufSizeMb,
        chiboardGgufPresent = chiboardGgufPresent,
        chiboardGgufSizeMb = chiboardGgufSizeMb,
        installedGgufModels = installedGgufModels,
        sqlitePresent = sqlitePresent,
        jniLoaded = NativeEngineBridge.isNativeLibraryLoaded,
        importStatus = importStatus,
        isGgufBusy = isGgufBusy,
        ggufDownloadProgress = ggufDownloadProgress,
        activeGgufDownloadId = activeGgufDownloadId,
        sandboxText = sandboxText,
        onSandboxChange = { sandboxText = it },
        onOpenSystemImeSettings = {
            runCatching {
                startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
            }
        },
        onShowImePicker = {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showInputMethodPicker()
        },
        onSelectColorPreset = { presetId ->
            val clean = NeximeColorPreset.fromId(presetId).id
            if (clean != colorPreset) {
                colorPreset = clean
                prefs.edit().putString(PREF_COLOR_PRESET, clean).apply()
            }
        },
        onToggleShowKeyBorders = { enabled ->
            if (enabled != showKeyBorders) {
                showKeyBorders = enabled
                prefs.edit().putBoolean(PREF_SHOW_KEY_BORDERS, enabled).apply()
            }
        },
        onToggleKeyPreviewPopup = { enabled ->
            if (enabled != keyPreviewPopup) {
                keyPreviewPopup = enabled
                prefs.edit().putBoolean(PREF_KEY_PREVIEW_POPUP, enabled).apply()
            }
        },
        onUpdateLongPressDelayMs = { delayMs ->
            val clamped = delayMs.coerceIn(150, 600)
            if (clamped != longPressDelayMs) {
                longPressDelayMs = clamped
                prefs.edit().putInt(PREF_LONG_PRESS_DELAY_MS, clamped).apply()
            }
        },
        onUpdateHandwritingAutoCommitMs = { delayMs ->
            handwritingAutoCommitMs = delayMs
            prefs.edit().putInt(NeximeInputMethodService.PREF_HANDWRITING_AUTO_COMMIT_MS, delayMs).apply()
        },
        onSetHandwritingFullScreen = { fullScreen ->
            if (handwritingFullScreen != fullScreen) {
                handwritingFullScreen = fullScreen
                prefs.edit().putBoolean(NeximeInputMethodService.PREF_HANDWRITING_FULL_SCREEN, fullScreen).apply()
            }
        },
        onToggleKeySoundEnabled = { enabled ->
            if (enabled != keySoundEnabled) {
                keySoundEnabled = enabled
                prefs.edit().putBoolean(PREF_KEY_SOUND_ENABLED, enabled).apply()
            }
        },
        onUpdateKeySoundVolume = { vol ->
            val clamped = vol.coerceIn(0, 100)
            if (clamped != keySoundVolume) {
                keySoundVolume = clamped
                prefs.edit().putInt(PREF_KEY_SOUND_VOLUME, clamped).apply()
            }
        },
        onUpdateHapticIntensity = { intensity ->
            val clamped = intensity.coerceIn(0, 100)
            if (clamped != hapticIntensity) {
                hapticIntensity = clamped
                prefs.edit().putInt(PREF_HAPTIC_INTENSITY, clamped).apply()
            }
        },
        onSelectKeyFeedbackStyle = { style ->
            if (style != keyFeedbackStyle) {
                keyFeedbackStyle = style
                prefs.edit().putString(PREF_KEY_FEEDBACK_STYLE, style.id).apply()
            }
        },
        onToggleAutoCap = { enabled ->
            if (enabled != autoCapEnabled) {
                autoCapEnabled = enabled
                prefs.edit().putBoolean(PREF_AUTO_CAP_ENABLED, enabled).apply()
            }
        },
        onToggleDoubleSpacePeriod = { enabled ->
            if (enabled != doubleSpacePeriod) {
                doubleSpacePeriod = enabled
                prefs.edit().putBoolean(PREF_DOUBLE_SPACE_PERIOD, enabled).apply()
            }
        },
        onToggleGlideTyping = { enabled ->
            if (enabled != glideTypingEnabled) {
                glideTypingEnabled = enabled
                prefs.edit().putBoolean(PREF_GLIDE_TYPING_ENABLED, enabled).apply()
            }
        },
        onToggleChineseAutoPair = { enabled ->
            if (enabled != chineseAutoPair) {
                chineseAutoPair = enabled
                prefs.edit().putBoolean(PREF_CHINESE_AUTO_PAIR, enabled).apply()
            }
        },
        onToggleFloatingMode = { enabled ->
            if (enabled != floatingMode) {
                floatingMode = enabled
                prefs.edit().putBoolean(PREF_FLOATING_MODE, enabled).apply()
            }
        },
        onUpdateFuzzyConfig = { updated ->
            if (updated != fuzzyConfig) {
                fuzzyConfig = updated
                prefs.edit().putString(PREF_FUZZY_PINYIN_CONFIG, updated.toPrefString()).apply()
            }
        },
        onToggleCloudSuggestions = { enabled ->
            if (enabled != cloudSuggestionsEnabled) {
                cloudSuggestionsEnabled = enabled
                prefs.edit().putBoolean(PREF_CLOUD_SUGGESTIONS_ENABLED, enabled).apply()
            }
        },
        onSelectCloudProvider = { providerId ->
            val clean = CloudProvider.fromId(providerId).id
            if (clean != cloudProvider) {
                cloudProvider = clean
                prefs.edit().putString(PREF_CLOUD_PROVIDER, clean).apply()
            }
        },
        onToggleCloudWifiOnly = { enabled ->
            if (enabled != cloudWifiOnly) {
                cloudWifiOnly = enabled
                prefs.edit().putBoolean(PREF_CLOUD_WIFI_ONLY, enabled).apply()
            }
        },
        onToggleLlmSuggestEnabled = { enabled ->
            if (enabled != llmSuggestEnabled) {
                llmSuggestEnabled = enabled
                prefs.edit()
                    .putBoolean(PREF_LLM_SUGGEST_ENABLED, enabled)
                    .putLong(PREF_API_RESET_EPOCH, nextApiResetEpoch())
                    .apply()
            }
        },
        onUpdateLlmSuggestBaseUrl = { raw ->
            val clamped = raw.take(256)
            if (clamped != llmSuggestBaseUrl) {
                llmSuggestBaseUrl = clamped
                llmTestResult = null
                prefs.edit()
                    .putString(PREF_LLM_SUGGEST_BASE_URL, clamped.trim())
                    .putLong(PREF_API_RESET_EPOCH, nextApiResetEpoch())
                    .apply()
            }
        },
        onUpdateLlmSuggestApiKey = { raw ->
            val clamped = raw.take(256)
            if (clamped != llmSuggestApiKey) {
                llmSuggestApiKey = clamped
                llmTestResult = null
                prefs.edit()
                    .putString(PREF_LLM_SUGGEST_API_KEY, clamped.trim())
                    .putLong(PREF_API_RESET_EPOCH, nextApiResetEpoch())
                    .apply()
            }
        },
        onUpdateLlmSuggestModel = { raw ->
            val clamped = raw.take(128)
            if (clamped != llmSuggestModel) {
                llmSuggestModel = clamped
                llmTestResult = null
                prefs.edit()
                    .putString(PREF_LLM_SUGGEST_MODEL, clamped.trim())
                    .putLong(PREF_API_RESET_EPOCH, nextApiResetEpoch())
                    .apply()
            }
        },
        onSelectLlmPreset = { baseUrl, model ->
            llmSuggestBaseUrl = baseUrl
            llmSuggestModel = model
            llmTestResult = null
            prefs.edit()
                .putString(PREF_LLM_SUGGEST_BASE_URL, baseUrl)
                .putString(PREF_LLM_SUGGEST_MODEL, model)
                .putLong(PREF_API_RESET_EPOCH, nextApiResetEpoch())
                .apply()
        },
        onCrossFillLlmFromVoice = {
            val copiedKey = voiceApiKey.trim()
            if (copiedKey.isNotEmpty()) {
                llmSuggestApiKey = copiedKey
                val srcUrl = voiceApiBaseUrl.trim()
                val lowerUrl = srcUrl.lowercase(Locale.ROOT)
                val canReuseUrl = srcUrl.isNotEmpty() &&
                    LlmNextWordEngine.normalizeChatCompletionsUrl(srcUrl) != null &&
                    !lowerUrl.contains(":8000")
                if (canReuseUrl) {
                    llmSuggestBaseUrl = srcUrl
                    when {
                        lowerUrl.contains("siliconflow") -> {
                            llmSuggestModel = "Qwen/Qwen2.5-7B-Instruct"
                        }
                        lowerUrl.contains("groq.com") -> {
                            llmSuggestModel = "llama-3.1-8b-instant"
                        }
                        lowerUrl.contains("openai.com") -> {
                            llmSuggestModel = "gpt-4o-mini"
                        }
                        lowerUrl.contains("generativelanguage.googleapis.com") -> {
                            llmSuggestModel = "gemini-2.0-flash-lite"
                        }
                    }
                }
                llmTestResult = null
                prefs.edit()
                    .putString(PREF_LLM_SUGGEST_API_KEY, llmSuggestApiKey)
                    .putString(PREF_LLM_SUGGEST_BASE_URL, llmSuggestBaseUrl.trim())
                    .putString(PREF_LLM_SUGGEST_MODEL, llmSuggestModel.trim())
                    .putLong(PREF_API_RESET_EPOCH, nextApiResetEpoch())
                    .apply()
                Toast.makeText(
                    selfActivity,
                    "已复用语音 API 配置",
                    Toast.LENGTH_SHORT
                ).show()
            }
        },
        onTestLlmConnection = {
            if (!llmTestBusy) {
                llmTestJob?.cancel()
                llmTestBusy = true
                llmTestResult = null
                val cfg = LlmSuggestConfig(
                    enabled = true,
                    baseUrl = llmSuggestBaseUrl.trim(),
                    apiKey = llmSuggestApiKey.trim(),
                    model = llmSuggestModel.trim()
                )
                llmTestJob = scope.launch {
                    try {
                        val res = llmTestEngine.testConnection(context, cfg)
                        llmTestResult = res
                        if (res.first) {
                            prefs.edit()
                                .putLong(PREF_API_RESET_EPOCH, nextApiResetEpoch())
                                .apply()
                        }
                    } finally {
                        llmTestBusy = false
                    }
                }
            }
        },
        onToggleFlickUpEnabled = { enabled ->
            if (enabled != flickUpEnabled) {
                flickUpEnabled = enabled
                prefs.edit().putBoolean(PREF_FLICK_UP_ENABLED, enabled).apply()
            }
        },
        onToggleFlickDownUppercase = { enabled ->
            if (enabled != flickDownUppercase) {
                flickDownUppercase = enabled
                prefs.edit().putBoolean(PREF_FLICK_DOWN_UPPERCASE, enabled).apply()
            }
        },
        onToggleSmartDigitPunct = { enabled ->
            if (enabled != smartDigitPunct) {
                smartDigitPunct = enabled
                prefs.edit().putBoolean(PREF_SMART_DIGIT_PUNCT, enabled).apply()
            }
        },
        onUpdateT9PunctOrder = { updated ->
            val clean = updated.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(10)
            val resolved = if (clean.isNotEmpty()) clean else DEFAULT_T9_IDLE_PUNCTUATIONS
            if (resolved != t9PunctOrder) {
                t9PunctOrder = resolved
                prefs.edit().putString(PREF_T9_PUNCT_ORDER, resolved.joinToString(",")).apply()
            }
        },
        onSelectFancyTextStyle = { styleId ->
            val clean = FancyTextStyle.fromId(styleId).id
            if (clean != fancyTextStyleId) {
                fancyTextStyleId = clean
                prefs.edit().putString(PREF_FANCY_TEXT_STYLE, clean).apply()
            }
        },
        onToggleEnglishLetterMode = { enabled ->
            if (enabled != englishLetterMode) {
                englishLetterMode = enabled
                prefs.edit().putBoolean(PREF_ENGLISH_LETTER_MODE, enabled).apply()
            }
        },
        onToggleTwoRowCandidateMode = { enabled ->
            if (enabled != twoRowCandidateMode) {
                twoRowCandidateMode = enabled
                prefs.edit().putBoolean(PREF_TWO_ROW_CANDIDATES, enabled).apply()
            }
        },
        onUpdateToolbarOrder = { updated ->
            val normalized = resolveFullToolbarOrder(updated)
            if (normalized != toolbarOrder) {
                toolbarOrder = normalized
                val csv = normalized.joinToString(",")
                prefs.edit()
                    .putString(NeximeInputMethodService.PREF_TOOLBAR_ORDER, csv)
                    .putString(PREF_LEGACY_TOOLBAR_ORDER_ALIAS, csv)
                    .apply()
            }
        },
        onUpdateHiddenToolbarTools = { hidden ->
            hiddenToolbarTools = hidden
            prefs.edit().putStringSet(NeximeInputMethodService.PREF_HIDDEN_TOOLBAR_TOOLS, hidden).apply()
        },
        onSelectTranslateDirection = { dirId ->
            val normalized = normalizeTranslateDirectionPref(dirId)
            if (normalized != translateDirectionId) {
                translateDirectionId = normalized
                prefs.edit()
                    .putString(PREF_TRANSLATE_DIRECTION, normalized)
                    .putString(PREF_INLINE_TRANSLATE_DIRECTION_ALIAS, normalized)
                    .apply()
            }
        },
        onAddQuickPhrase = { category, title, content ->
            val added = quickPhraseStore.addPhrase(
                category = category,
                title = title,
                content = content,
                pinned = false,
                onPersisted = {
                    val ep = nextQuickPhrasesEpoch()
                    lastSelfQuickPhrasesEpoch.set(ep)
                    prefs.edit().putLong(PREF_QUICK_PHRASES_EPOCH, ep).apply()
                }
            )
            if (added != null) {
                quickPhrases = quickPhraseStore.getAll()
            }
        },
        onUpdateQuickPhrase = { id, category, title, content ->
            if (
                quickPhraseStore.updatePhrase(
                    id = id,
                    content = content,
                    title = title,
                    category = category,
                    onPersisted = {
                        val ep = nextQuickPhrasesEpoch()
                        lastSelfQuickPhrasesEpoch.set(ep)
                        prefs.edit().putLong(PREF_QUICK_PHRASES_EPOCH, ep).apply()
                    }
                )
            ) {
                quickPhrases = quickPhraseStore.getAll()
            }
        },
        onToggleQuickPhrasePin = { id ->
            if (
                quickPhraseStore.togglePin(
                    id = id,
                    onPersisted = {
                        val ep = nextQuickPhrasesEpoch()
                        lastSelfQuickPhrasesEpoch.set(ep)
                        prefs.edit().putLong(PREF_QUICK_PHRASES_EPOCH, ep).apply()
                    }
                )
            ) {
                quickPhrases = quickPhraseStore.getAll()
            }
        },
        onRemoveQuickPhrase = { id ->
            if (
                quickPhraseStore.removePhrase(
                    id = id,
                    onPersisted = {
                        val ep = nextQuickPhrasesEpoch()
                        lastSelfQuickPhrasesEpoch.set(ep)
                        prefs.edit().putLong(PREF_QUICK_PHRASES_EPOCH, ep).apply()
                    }
                )
            ) {
                quickPhrases = quickPhraseStore.getAll()
            }
        },
        onResetQuickPhrases = {
            quickPhraseStore.resetToDefaults(
                onPersisted = {
                    val ep = nextQuickPhrasesEpoch()
                    lastSelfQuickPhrasesEpoch.set(ep)
                    prefs.edit().putLong(PREF_QUICK_PHRASES_EPOCH, ep).apply()
                }
            )
            quickPhrases = quickPhraseStore.getAll()
            Toast.makeText(
                selfActivity,
                "已恢复默认常用语列表",
                Toast.LENGTH_SHORT
            ).show()
        },
        onAddShortcut = { shortcut, expansion ->
            val cleanKey = shortcut.trim().lowercase(Locale.ROOT)
            val cleanExp = expansion.trim()
            if (cleanKey.isNotEmpty() && cleanExp.isNotEmpty()) {
                lifecycleScope.launch(Dispatchers.IO) {
                    shortcutsDict.addShortcutBlocking(cleanKey, cleanExp)
                    val nextEpoch = prefs.getLongCompat(PREF_SHORTCUTS_EPOCH, 0L) + 1L
                    lastSelfShortcutsEpoch.set(nextEpoch)
                    prefs.edit().putLong(PREF_SHORTCUTS_EPOCH, nextEpoch).apply()
                    val updated = UserLearningDictionary.readUserShortcutsIo(appContext)
                    withContext(Dispatchers.Main) {
                        userShortcuts = updated
                    }
                }
            }
        },
        onRemoveShortcut = { shortcut ->
            lifecycleScope.launch(Dispatchers.IO) {
                shortcutsDict.removeShortcutBlocking(shortcut)
                val nextEpoch = prefs.getLongCompat(PREF_SHORTCUTS_EPOCH, 0L) + 1L
                lastSelfShortcutsEpoch.set(nextEpoch)
                prefs.edit().putLong(PREF_SHORTCUTS_EPOCH, nextEpoch).apply()
                val updated = UserLearningDictionary.readUserShortcutsIo(appContext)
                withContext(Dispatchers.Main) {
                    userShortcuts = updated
                }
            }
        },
        onUnblockWord = { word ->
            blockedWords = blockedWords.filterNot { it == word }
            lifecycleScope.launch(Dispatchers.IO) {
                shortcutsDict.unblockWordBlocking(word)
                val nextEpoch = prefs.getLongCompat(PREF_SHORTCUTS_EPOCH, 0L) + 1L
                lastSelfShortcutsEpoch.set(nextEpoch)
                prefs.edit().putLong(PREF_SHORTCUTS_EPOCH, nextEpoch).apply()
                val updated = UserLearningDictionary.readBlockedWordsIo(appContext).sorted()
                withContext(Dispatchers.Main) {
                    blockedWords = updated
                }
            }
        },
        onRequestScreenshotPermission = {
            val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.READ_MEDIA_IMAGES
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }
            screenshotPermLauncher.launch(perm)
        },
        onToggleVoiceContinuous = { enabled ->
            if (enabled != voiceContinuous) {
                voiceContinuous = enabled
                prefs.edit().putBoolean(PREF_VOICE_CONTINUOUS, enabled).apply()
            }
        },
        onUpdateBottomPaddingDp = { dp ->
            val clamped = dp.coerceIn(0, 96)
            if (clamped != bottomPaddingDp) {
                bottomPaddingDp = clamped
                prefs.edit().putInt(NeximeInputMethodService.PREF_BOTTOM_PADDING_DP, clamped).apply()
            }
        },
        onToggleRespectNavBarInset = { enabled ->
            if (enabled != respectNavBarInset) {
                respectNavBarInset = enabled
                prefs.edit().putBoolean(NeximeInputMethodService.PREF_RESPECT_NAV_BAR_INSET, enabled).apply()
            }
        },
        onUpdateKeyboardHeightPercent = { percent ->
            val clamped = percent.coerceIn(75, 130)
            if (clamped != keyboardHeightPercent) {
                keyboardHeightPercent = clamped
                prefs.edit().putInt(NeximeInputMethodService.PREF_KEYBOARD_HEIGHT_PERCENT, clamped).apply()
            }
        },
        onUpdateKeyboardWidthPercent = { percent ->
            val clamped = percent.coerceIn(72, 100)
            if (clamped != keyboardWidthPercent) {
                keyboardWidthPercent = clamped
                prefs.edit().putInt(NeximeInputMethodService.PREF_KEYBOARD_WIDTH_PERCENT, clamped).apply()
            }
        },
        onUpdateKeyboardOffsetXDp = { offsetDp ->
            val clamped = offsetDp.coerceIn(-80, 80)
            if (clamped != keyboardOffsetXDp) {
                keyboardOffsetXDp = clamped
                prefs.edit().putInt(NeximeInputMethodService.PREF_KEYBOARD_OFFSET_X_DP, clamped).apply()
            }
        },
        onResetKeyboardDimensions = {
            bottomPaddingDp = NeximeInputMethodService.DEFAULT_BOTTOM_PADDING_DP
            respectNavBarInset = true
            keyboardHeightPercent = 100
            keyboardWidthPercent = 100
            keyboardOffsetXDp = 0
            oneHandedMode = "off"
            floatingMode = false
            prefs.edit()
                .putInt(NeximeInputMethodService.PREF_BOTTOM_PADDING_DP, NeximeInputMethodService.DEFAULT_BOTTOM_PADDING_DP)
                .putBoolean(NeximeInputMethodService.PREF_RESPECT_NAV_BAR_INSET, true)
                .putInt(NeximeInputMethodService.PREF_KEYBOARD_HEIGHT_PERCENT, 100)
                .putInt(NeximeInputMethodService.PREF_KEYBOARD_WIDTH_PERCENT, 100)
                .putInt(NeximeInputMethodService.PREF_KEYBOARD_OFFSET_X_DP, 0)
                .putString(NeximeInputMethodService.PREF_ONE_HANDED_MODE, "off")
                .putBoolean(PREF_FLOATING_MODE, false)
                .putInt(NeximeInputMethodService.PREF_FLOATING_OFFSET_X_DP, 0)
                .putInt(NeximeInputMethodService.PREF_FLOATING_OFFSET_Y_DP, 0)
                .remove(PREF_FLOATING_NORM_X)
                .remove(PREF_FLOATING_NORM_Y)
                .apply()
        },
        onSelectOneHandedMode = { mode ->
            val normalized = if (mode == "left" || mode == "right") mode else "off"
            if (normalized != oneHandedMode) {
                oneHandedMode = normalized
                prefs.edit().putString(NeximeInputMethodService.PREF_ONE_HANDED_MODE, normalized).apply()
            }
        },
        onSelectThemeMode = { mode ->
            if (mode != themeMode) {
                themeMode = mode
                prefs.edit().putString(NeximeInputMethodService.PREF_THEME_MODE, mode).apply()
            }
        },
        onToggleNumberRow = { enabled ->
            if (enabled != showNumberRow) {
                showNumberRow = enabled
                prefs.edit().putBoolean(NeximeInputMethodService.PREF_SHOW_NUMBER_ROW, enabled).apply()
            }
        },
        onToggleShuangpinHints = { enabled ->
            if (enabled != showShuangpinHints) {
                showShuangpinHints = enabled
                prefs.edit().putBoolean(NeximeInputMethodService.PREF_SHOW_SHUANGPIN_HINTS, enabled).apply()
            }
        },
        onSetHideJapanese = { hide ->
            if (hide != hideJapaneseInput) {
                hideJapaneseInput = hide
                prefs.edit().putBoolean(NeximeInputMethodService.PREF_HIDE_JAPANESE, hide).apply()
            }
        },
        onToggleInlineComposing = { enabled ->
            if (enabled != inlineComposing) {
                inlineComposing = enabled
                prefs.edit().putBoolean(NeximeInputMethodService.PREF_INLINE_COMPOSING, enabled).apply()
            }
        },
        onToggleHaptic = { enabled ->
            if (enabled != hapticEnabled) {
                hapticEnabled = enabled
                prefs.edit().putBoolean(NeximeInputMethodService.PREF_HAPTIC_ENABLED, enabled).apply()
            }
        },
        onToggleTypo = { enabled ->
            if (enabled != typoTolerant) {
                typoTolerant = enabled
                prefs.edit().putBoolean(NeximeInputMethodService.PREF_TYPO_TOLERANT, enabled).apply()
            }
        },
        onRequestMicPermission = {
            if (hasMicPermission) {
                AndroidVoiceInputController.openAppPermissionSettings(selfActivity)
            } else {
                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        },
        onSelectVoiceLanguageMode = { mode ->
            val normalized = VoiceInputLogic.normalizeLanguageModePref(mode)
            if (normalized != voiceLanguageMode) {
                voiceLanguageMode = normalized
                prefs.edit().putString(NeximeInputMethodService.PREF_VOICE_LANGUAGE_MODE, normalized).apply()
            }
        },
        onToggleVoicePreferOnDevice = { enabled ->
            if (enabled != voicePreferOnDevice) {
                voicePreferOnDevice = enabled
                prefs.edit().putBoolean(NeximeInputMethodService.PREF_VOICE_PREFER_ON_DEVICE, enabled).apply()
            }
        },
        onOpenVoiceSystemSettings = {
            AndroidVoiceInputController.openVoiceInputSettings(selfActivity)
        },
        onSelectVoiceBackendMode = { mode ->
            val normalized = VoiceAsrConfig.normalizeBackendMode(mode)
            if (normalized != voiceBackendMode) {
                voiceBackendMode = normalized
                val editor = prefs.edit()
                    .putString(PREF_VOICE_BACKEND_MODE, normalized)
                    .putLong(PREF_API_RESET_EPOCH, nextApiResetEpoch())
                if (normalized == VoiceAsrConfig.BACKEND_API && voiceApiBaseUrl.isBlank()) {
                    voiceApiBaseUrl = VoiceAsrConfig.DEFAULT_BASE_URL
                    editor.putString(PREF_VOICE_API_BASE_URL, VoiceAsrConfig.DEFAULT_BASE_URL)
                    if (voiceApiModel.isBlank()) {
                        voiceApiModel = VoiceAsrConfig.DEFAULT_MODEL
                        editor.putString(PREF_VOICE_API_MODEL, VoiceAsrConfig.DEFAULT_MODEL)
                    }
                }
                editor.apply()
            }
        },
        onSelectVoiceApiFormat = { format ->
            val normalized = VoiceAsrConfig.normalizeApiFormat(format)
            if (normalized != voiceApiFormat) {
                voiceApiFormat = normalized
                voiceTestResult = null
                prefs.edit()
                    .putString(PREF_VOICE_API_FORMAT, normalized)
                    .putLong(PREF_API_RESET_EPOCH, nextApiResetEpoch())
                    .apply()
            }
        },
        onUpdateVoiceApiBaseUrl = { raw ->
            val clamped = raw.take(320)
            if (clamped != voiceApiBaseUrl) {
                voiceApiBaseUrl = clamped
                voiceTestResult = null
                prefs.edit()
                    .putString(PREF_VOICE_API_BASE_URL, clamped.trim())
                    .putLong(PREF_API_RESET_EPOCH, nextApiResetEpoch())
                    .apply()
            }
        },
        onUpdateVoiceApiKey = { raw ->
            val clamped = raw.take(256)
            if (clamped != voiceApiKey) {
                voiceApiKey = clamped
                voiceTestResult = null
                val cleanKey = clamped.trim()
                val editor = prefs.edit()
                    .putString(PREF_VOICE_API_KEY, cleanKey)
                    .putLong(PREF_API_RESET_EPOCH, nextApiResetEpoch())
                // Prevent placeholder trap: if Base URL was blank while pasting an API key,
                // immediately materialize the matching provider URL!
                if (cleanKey.isNotEmpty() && voiceApiBaseUrl.isBlank()) {
                    val inferredUrl = VoiceAsrConfig.inferProviderBaseUrl(
                        apiKey = cleanKey,
                        model = voiceApiModel,
                        apiFormat = voiceApiFormat
                    )
                    voiceApiBaseUrl = inferredUrl
                    editor.putString(PREF_VOICE_API_BASE_URL, inferredUrl)
                }
                if (cleanKey.isNotEmpty() && voiceBackendMode == VoiceAsrConfig.BACKEND_SYSTEM) {
                    voiceBackendMode = VoiceAsrConfig.BACKEND_AUTO
                    editor.putString(PREF_VOICE_BACKEND_MODE, VoiceAsrConfig.BACKEND_AUTO)
                }
                editor.apply()
            }
        },
        onUpdateVoiceApiModel = { raw ->
            val clamped = raw.take(128)
            if (clamped != voiceApiModel) {
                voiceApiModel = clamped
                voiceTestResult = null
                prefs.edit()
                    .putString(PREF_VOICE_API_MODEL, clamped.trim())
                    .putLong(PREF_API_RESET_EPOCH, nextApiResetEpoch())
                    .apply()
            }
        },
        onUpdateVoiceApiPrompt = { raw ->
            val clamped = raw.take(200)
            if (clamped != voiceApiPrompt) {
                voiceApiPrompt = clamped
                prefs.edit().putString(PREF_VOICE_API_PROMPT, clamped.trim()).apply()
            }
        },
        onSelectVoiceAsrPreset = { format, baseUrl, model ->
            val normFmt = VoiceAsrConfig.normalizeApiFormat(format)
            voiceApiFormat = normFmt
            voiceApiBaseUrl = baseUrl
            voiceApiModel = model
            voiceTestResult = null
            if (voiceBackendMode == VoiceAsrConfig.BACKEND_SYSTEM) {
                voiceBackendMode = VoiceAsrConfig.BACKEND_AUTO
            }
            prefs.edit()
                .putString(PREF_VOICE_BACKEND_MODE, voiceBackendMode)
                .putString(PREF_VOICE_API_FORMAT, normFmt)
                .putString(PREF_VOICE_API_BASE_URL, baseUrl)
                .putString(PREF_VOICE_API_MODEL, model)
                .putLong(PREF_API_RESET_EPOCH, nextApiResetEpoch())
                .apply()
        },
        onCrossFillVoiceFromLlm = {
            val copiedKey = llmSuggestApiKey.trim()
            if (copiedKey.isNotEmpty()) {
                voiceApiKey = copiedKey
                val srcUrl = llmSuggestBaseUrl.trim()
                val lowerUrl = srcUrl.lowercase(Locale.ROOT)
                if (isKnownTextOnlyLlmHost(lowerUrl)) {
                    if (voiceBackendMode == VoiceAsrConfig.BACKEND_SYSTEM) {
                        voiceBackendMode = VoiceAsrConfig.BACKEND_AUTO
                    }
                    val guidance = "已复制 API Key；检测到当前 LLM 服务商不支持 Whisper 语音接口，请单独填写支持语音识别的 API 地址（如 SiliconFlow / Groq / OpenAI）"
                    voiceTestResult = false to guidance
                    prefs.edit()
                        .putString(PREF_VOICE_BACKEND_MODE, voiceBackendMode)
                        .putString(PREF_VOICE_API_KEY, voiceApiKey)
                        .putLong(PREF_API_RESET_EPOCH, nextApiResetEpoch())
                        .apply()
                    Toast.makeText(
                        selfActivity,
                        guidance,
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    when {
                        lowerUrl.contains("siliconflow") -> {
                            voiceApiFormat = VoiceAsrConfig.FORMAT_WHISPER
                            voiceApiBaseUrl = srcUrl
                            voiceApiModel = VoiceAsrConfig.DEFAULT_MODEL
                        }
                        lowerUrl.contains("groq.com") -> {
                            voiceApiFormat = VoiceAsrConfig.FORMAT_WHISPER
                            voiceApiBaseUrl = srcUrl
                            voiceApiModel = "whisper-large-v3-turbo"
                        }
                        lowerUrl.contains("openai.com") -> {
                            voiceApiFormat = VoiceAsrConfig.FORMAT_WHISPER
                            voiceApiBaseUrl = srcUrl
                            voiceApiModel = "whisper-1"
                        }
                        lowerUrl.contains("generativelanguage.googleapis.com") -> {
                            voiceApiFormat = VoiceAsrConfig.FORMAT_CHAT_AUDIO
                            voiceApiBaseUrl = srcUrl
                            voiceApiModel = "gemini-2.0-flash"
                        }
                        srcUrl.isNotBlank() &&
                            CustomAsrVoiceEngine.normalizeAsrEndpointUrl(srcUrl, voiceApiFormat) != null -> {
                            voiceApiBaseUrl = srcUrl
                        }
                    }
                    if (voiceBackendMode == VoiceAsrConfig.BACKEND_SYSTEM) {
                        voiceBackendMode = VoiceAsrConfig.BACKEND_AUTO
                    }
                    voiceTestResult = null
                    prefs.edit()
                        .putString(PREF_VOICE_BACKEND_MODE, voiceBackendMode)
                        .putString(PREF_VOICE_API_FORMAT, voiceApiFormat)
                        .putString(PREF_VOICE_API_KEY, voiceApiKey)
                        .putString(PREF_VOICE_API_BASE_URL, voiceApiBaseUrl.trim())
                        .putString(PREF_VOICE_API_MODEL, voiceApiModel.trim())
                        .putLong(PREF_API_RESET_EPOCH, nextApiResetEpoch())
                        .apply()
                    Toast.makeText(
                        selfActivity,
                        "已从通用 LLM 同步密钥与兼容接口",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        },
        onTestVoiceApiConnection = {
            if (!voiceTestBusy) {
                voiceTestJob?.cancel()
                voiceTestBusy = true
                voiceTestResult = null
                val cfg = VoiceAsrConfig(
                    backendMode = VoiceAsrConfig.BACKEND_API,
                    apiFormat = voiceApiFormat,
                    baseUrl = voiceApiBaseUrl.trim(),
                    apiKey = voiceApiKey.trim(),
                    model = voiceApiModel.trim(),
                    prompt = voiceApiPrompt.trim()
                )
                voiceTestJob = scope.launch {
                    try {
                        val res = withContext(Dispatchers.IO) {
                            voiceTestEngine.testConnection(cfg)
                        }
                        voiceTestResult = res
                        if (res.first) {
                            prefs.edit()
                                .putLong(PREF_API_RESET_EPOCH, nextApiResetEpoch())
                                .apply()
                        }
                    } finally {
                        voiceTestBusy = false
                    }
                }
            }
        },
        onImportExternalDict = {
            if (!isDictBusy) {
                externalDictPicker.launch(arrayOf("*/*"))
            }
        },
        personalDictionaryMigration = personalDictionaryMigration,
        onClearExternalDict = {
            if (!isDictBusy) {
                isDictBusy = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            runCatching { ExternalDictImporter.clearExternalWords(userDictTarget) }
                        }
                        val nextEpoch = prefs.getLongCompat(NeximeInputMethodService.PREF_EXTERNAL_DICT_EPOCH, 0L) + 1L
                        prefs.edit().putLong(NeximeInputMethodService.PREF_EXTERNAL_DICT_EPOCH, nextEpoch).apply()
                        dictImportStatus = "已清空外部导入词库"
                        refreshDictCountsAsync()
                    } finally {
                        isDictBusy = false
                    }
                }
            }
        },
        onClearUserDict = {
            scope.launch {
                withContext(Dispatchers.IO) {
                    if (userDictTarget.exists() && userDictTarget.length() > 0L) {
                        runCatching { shortcutsDict.clearAll(includeShortcuts = false) }
                        runCatching {
                            SQLiteDatabase.openDatabase(
                                userDictTarget.absolutePath,
                                null,
                                SQLiteDatabase.OPEN_READWRITE
                            ).use { db ->
                                db.execSQL("DELETE FROM user_bigrams")
                            }
                        }
                    }
                }
                val nextEpoch = prefs.getLongCompat(NeximeInputMethodService.PREF_USER_DICT_EPOCH, 0L) + 1L
                prefs.edit().putLong(NeximeInputMethodService.PREF_USER_DICT_EPOCH, nextEpoch).apply()
                refreshDictCountsAsync()
                Toast.makeText(
                    selfActivity,
                    "已清空个人自学习词频",
                    Toast.LENGTH_SHORT
                ).show()
            }
        },
        onImportGguf = {
            if (!isGgufBusy) {
                ggufPicker.launch(arrayOf("*/*"))
            }
        },
        onDownloadGgufPreset = { preset ->
            if (!isGgufBusy) {
                startGgufDownload(
                    downloadId = preset.id,
                    url = preset.url,
                    slot = preset.slot,
                    targetFileName = preset.targetFileName,
                    labelZh = preset.titleZh,
                    labelEn = preset.titleEn,
                    labelJa = preset.titleJa
                )
            }
        },
        onDownloadGgufUrl = { customUrl ->
            if (!isGgufBusy) {
                val trimmed = customUrl.trim()
                val slot = GgufModelDownloader.inferSlotFromUrl(trimmed)
                val targetName = GgufModelCatalog.sanitizeGgufFileName(trimmed, slot)
                startGgufDownload(
                    downloadId = "custom_url",
                    url = trimmed,
                    slot = slot,
                    targetFileName = targetName,
                    labelZh = if (slot == GgufModelSlot.CHIBOARD) "驰笔整句 GGUF" else "自定义 GGUF 模型",
                    labelEn = if (slot == GgufModelSlot.CHIBOARD) "Chiboard GGUF" else "Custom GGUF model",
                    labelJa = if (slot == GgufModelSlot.CHIBOARD) "Chiboard GGUF" else "カスタム GGUF モデル"
                )
            }
        },
        onCancelGgufDownload = {
            ggufDownloadCancelFlag?.set(true)
            val lang = NeximeUiLocale.currentLang(selfActivity)
            importStatus = NeximeUiLocale.tr(lang, "正在取消下载...", "Cancelling download...", "ダウンロードをキャンセル中...")
        },
        onSelectGgufModel = { model ->
            if (!isGgufBusy) {
                val prefKey = if (model.slot == GgufModelSlot.CHIBOARD) {
                    NeximeInputMethodService.PREF_SELECTED_CHIBOARD_GGUF_FILE
                } else {
                    NeximeInputMethodService.PREF_SELECTED_GGUF_FILE
                }
                val nextEpoch = prefs.getLongCompat(NeximeInputMethodService.PREF_MODEL_EPOCH, 0L) + 1L
                prefs.edit()
                    .putString(prefKey, model.fileName)
                    .putLong(NeximeInputMethodService.PREF_MODEL_EPOCH, nextEpoch)
                    .apply()
                if (model.slot == GgufModelSlot.CHIBOARD) {
                    selectedChiboardGgufFile = model.fileName
                } else {
                    selectedMainGgufFile = model.fileName
                }
                val lang = NeximeUiLocale.currentLang(selfActivity)
                importStatus = NeximeUiLocale.tr(
                    lang,
                    "已切换并启用：${model.displayTitle(lang)}（${model.sizeMb} MB）",
                    "Selected & activated: ${model.displayTitle(lang)} (${model.sizeMb} MB)",
                    "切り替え・有効化済み：${model.displayTitle(lang)}（${model.sizeMb} MB）"
                )
                scope.launch { refreshGgufInventorySuspend() }
            }
        },
        onDeleteGgufModel = { model ->
            if (!isGgufBusy) {
                isGgufBusy = true
                scope.launch {
                    try {
                        val deleted = withContext(Dispatchers.IO) {
                            synchronized(SettingsActivity.ggufIoLock) {
                                val f = File(modelsDir, model.fileName)
                                f.exists() && f.isFile && runCatching { f.delete() }.getOrDefault(false)
                            }
                        }
                        if (deleted) {
                            val editor = prefs.edit()
                            if (model.slot == GgufModelSlot.CHIBOARD && selectedChiboardGgufFile == model.fileName) {
                                editor.remove(NeximeInputMethodService.PREF_SELECTED_CHIBOARD_GGUF_FILE)
                                selectedChiboardGgufFile = null
                            } else if (model.slot == GgufModelSlot.PINYIN_MAIN && selectedMainGgufFile == model.fileName) {
                                editor.remove(NeximeInputMethodService.PREF_SELECTED_GGUF_FILE)
                                selectedMainGgufFile = null
                            }
                            val nextEpoch = prefs.getLongCompat(NeximeInputMethodService.PREF_MODEL_EPOCH, 0L) + 1L
                            editor.putLong(NeximeInputMethodService.PREF_MODEL_EPOCH, nextEpoch).apply()
                            refreshGgufInventorySuspend()
                            val lang = NeximeUiLocale.currentLang(selfActivity)
                            importStatus = NeximeUiLocale.tr(
                                lang,
                                "已删除模型文件：${model.fileName}",
                                "Deleted model file: ${model.fileName}",
                                "モデルファイルを削除しました：${model.fileName}"
                            )
                        }
                    } finally {
                        isGgufBusy = false
                    }
                }
            }
        }
    )
}

private fun SettingsHostState.startGgufDownload(
    downloadId: String,
    url: String,
    slot: GgufModelSlot,
    targetFileName: String,
    labelZh: String,
    labelEn: String,
    labelJa: String
) {
    if (BuildConfig.OFFLINE) return
    val lang = NeximeUiLocale.currentLang(activity)
    isGgufBusy = true
    activeGgufDownloadId = downloadId
    ggufDownloadProgress = 0f
    val cancelFlag = java.util.concurrent.atomic.AtomicBoolean(false)
    ggufDownloadCancelFlag = cancelFlag
    importStatus = NeximeUiLocale.tr(
        lang,
        "正在连接并下载 $labelZh...",
        "Connecting to download $labelEn...",
        "$labelJa に接続してダウンロード中..."
    )

    scope.launch {
        try {
            val destTarget = File(modelsDir, targetFileName)
            val (result, sqliteOkAfter, inventoryAfter) = withContext(Dispatchers.IO) {
                val res = synchronized(SettingsActivity.ggufIoLock) {
                    GgufModelDownloader.downloadGguf(
                        urlString = url,
                        targetFile = destTarget,
                        cancelled = cancelFlag
                    ) { downloadedBytes, totalBytes ->
                        mainHandler.post {
                            if (!cancelFlag.get()) {
                                val dlMb = downloadedBytes / (1024L * 1024L)
                                if (totalBytes > 0L) {
                                    val totalMb = (totalBytes / (1024L * 1024L)).coerceAtLeast(1L)
                                    val frac = (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                                    ggufDownloadProgress = frac
                                    val pct = (frac * 100f).toInt()
                                    importStatus = NeximeUiLocale.tr(
                                        lang,
                                        "正在下载 $labelZh：${dlMb} / ${totalMb} MB (${pct}%)",
                                        "Downloading $labelEn: ${dlMb} / ${totalMb} MB (${pct}%)",
                                        "$labelJa をダウンロード中：${dlMb} / ${totalMb} MB (${pct}%)"
                                    )
                                } else {
                                    ggufDownloadProgress = null
                                    importStatus = NeximeUiLocale.tr(
                                        lang,
                                        "正在下载 $labelZh：${dlMb} MB...",
                                        "Downloading $labelEn: ${dlMb} MB...",
                                        "$labelJa をダウンロード中：${dlMb} MB..."
                                    )
                                }
                            }
                        }
                    }
                }
                val sqOk = sqliteTarget.exists() && sqliteTarget.length() >= SettingsActivity.MIN_VALID_SQLITE_BYTES
                val nextMainPref = if (res is GgufDownloadResult.Success && slot == GgufModelSlot.PINYIN_MAIN) {
                    targetFileName
                } else {
                    prefs.getString(NeximeInputMethodService.PREF_SELECTED_GGUF_FILE, selectedMainGgufFile)
                }
                val nextCbPref = if (res is GgufDownloadResult.Success && slot == GgufModelSlot.CHIBOARD) {
                    targetFileName
                } else {
                    prefs.getString(NeximeInputMethodService.PREF_SELECTED_CHIBOARD_GGUF_FILE, selectedChiboardGgufFile)
                }
                val inv = GgufModelCatalog.scanInstalledModels(modelsDir, nextMainPref, nextCbPref)
                Triple(res, sqOk, inv)
            }
            when (result) {
                is GgufDownloadResult.Success -> {
                    val prefKey = if (slot == GgufModelSlot.CHIBOARD) {
                        NeximeInputMethodService.PREF_SELECTED_CHIBOARD_GGUF_FILE
                    } else {
                        NeximeInputMethodService.PREF_SELECTED_GGUF_FILE
                    }
                    val nextEpoch = prefs.getLongCompat(NeximeInputMethodService.PREF_MODEL_EPOCH, 0L) + 1L
                    prefs.edit()
                        .putString(prefKey, targetFileName)
                        .putLong(NeximeInputMethodService.PREF_MODEL_EPOCH, nextEpoch)
                        .apply()
                    applyGgufInventory(sqliteOkAfter, inventoryAfter)
                    val mb = (result.bytesWritten / (1024L * 1024L)).toInt()
                    importStatus = NeximeUiLocale.tr(
                        lang,
                        "$labelZh 下载完成并已启用（${mb} MB）",
                        "$labelEn downloaded & activated (${mb} MB)",
                        "$labelJa のダウンロード完了・有効化済み（${mb} MB）"
                    )
                }
                is GgufDownloadResult.Cancelled -> {
                    applyGgufInventory(sqliteOkAfter, inventoryAfter)
                    importStatus = NeximeUiLocale.tr(lang, "已取消下载", "Download cancelled", "ダウンロードをキャンセルしました")
                }
                is GgufDownloadResult.Failure -> {
                    applyGgufInventory(sqliteOkAfter, inventoryAfter)
                    importStatus = result.message(lang)
                }
            }
        } finally {
            ggufDownloadCancelFlag = null
            ggufDownloadProgress = null
            activeGgufDownloadId = null
            isGgufBusy = false
        }
    }
}
