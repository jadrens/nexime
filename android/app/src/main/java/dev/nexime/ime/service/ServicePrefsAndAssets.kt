package dev.nexime.ime

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color as AndroidColor
import android.graphics.Rect as AndroidRect
import android.graphics.drawable.Icon
import android.inputmethodservice.InputMethodService
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.UserManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.InputType
import android.util.Size
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.InputMethodSubtype
import android.widget.Toast
import android.widget.inline.InlinePresentationSpec
import androidx.annotation.RequiresApi
import androidx.autofill.inline.UiVersions
import androidx.autofill.inline.common.ImageViewStyle
import androidx.autofill.inline.common.TextViewStyle
import androidx.autofill.inline.common.ViewStyle
import androidx.autofill.inline.v1.InlineSuggestionUi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.content.FileProvider
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import androidx.emoji2.bundled.BundledEmojiCompatConfig
import androidx.emoji2.text.EmojiCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import dev.nexime.ime.NeximeInputMethodService.*
import dev.nexime.ime.NeximeInputMethodService.Companion.KAOMOJI_PREF_DELIM
import dev.nexime.ime.NeximeInputMethodService.Companion.MAX_RECENT_EMOJIS
import dev.nexime.ime.NeximeInputMethodService.Companion.MAX_RECENT_KAOMOJI
import dev.nexime.ime.NeximeInputMethodService.Companion.PREFS_NAME
import dev.nexime.ime.NeximeInputMethodService.Companion.DEFAULT_BOTTOM_PADDING_DP
import dev.nexime.ime.NeximeInputMethodService.Companion.DEFAULT_INLINE_COMPOSING
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_BOTTOM_PADDING_DP
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_EXTERNAL_DICT_EPOCH
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_FLOATING_OFFSET_X_DP
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_FLOATING_OFFSET_Y_DP
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_HAPTIC_ENABLED
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_INLINE_COMPOSING
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_KEYBOARD_HEIGHT_PERCENT
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_KEYBOARD_OFFSET_X_DP
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_KEYBOARD_WIDTH_PERCENT
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_LAST_26KEY_SCHEMA_ID
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_LAST_LATEX_CATEGORY
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_MODEL_EPOCH
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_ONE_HANDED_MODE
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_PLUGIN_EPOCH
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_RECENT_LATEX_IDS
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_RESPECT_NAV_BAR_INSET
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_HIDE_JAPANESE
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_INPUT_LANGUAGE
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_RECENT_INPUT_LANGUAGES
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_SCHEMA_ID
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_SHOW_NUMBER_ROW
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_SHOW_SHUANGPIN_HINTS
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_THEME_MODE
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_TOOLBAR_ORDER
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_TRADITIONAL_CHINESE
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_TYPO_TOLERANT
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_USER_DICT_EPOCH
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_VOICE_LANGUAGE_MODE
import dev.nexime.ime.NeximeInputMethodService.Companion.PREF_VOICE_PREFER_ON_DEVICE
import dev.nexime.ime.NeximeInputMethodService.Companion.parseRecentEmojis
import dev.nexime.ime.NeximeInputMethodService.Companion.parseRecentKaomoji
import dev.nexime.ime.NeximeInputMethodService.Companion.parseToolbarOrder

internal fun NeximeInputMethodService.handleSharedPreferenceChanged(sp: SharedPreferences, key: String?) {
    reloadPreferences(sp)
    if (
        (key == PREF_MODEL_EPOCH ||
            key == NeximeInputMethodService.PREF_SELECTED_GGUF_FILE ||
            key == NeximeInputMethodService.PREF_SELECTED_CHIBOARD_GGUF_FILE) &&
        isEngineBridgeInitialized
    ) {
        initNativeEngineAsync(activeStorageContext())
    }
    if (key == PREF_USER_DICT_EPOCH && isUserDictInitialized) {
        runCatching { userDict.clearAll(includeShortcuts = false) }
        if (isAutocorrectAndNextWordInitialized) {
            runCatching { autocorrectAndNextWord.clearUserBigrams() }
        }
        reopenUserAndLexiconHelpers(activeStorageContext())
    }
    if (key == PREF_SHORTCUTS_EPOCH) {
        val incoming = sp.getLongCompat(PREF_SHORTCUTS_EPOCH, 0L)
        if (incoming == 0L || incoming != lastSelfShortcutsEpoch) {
            reopenUserAndLexiconHelpers(activeStorageContext())
        }
    }
    if (key == PREF_EXTERNAL_DICT_EPOCH) {
        reopenUserAndLexiconHelpers(activeStorageContext())
    }
    if (key == PREF_API_RESET_EPOCH) {
        llmNextWordEngine.clearCache()
        llmNextWordEngine.resetCircuitBreaker()
        inlineTranslationEngine.resetCircuitBreaker()
    }
    if (key == PREF_QUICK_PHRASES_EPOCH && isQuickPhraseStoreInitialized) {
        val incoming = sp.getLongCompat(PREF_QUICK_PHRASES_EPOCH, 0L)
        if (incoming == 0L || incoming != lastSelfQuickPhrasesEpoch) {
            mainScope.launch {
                val reloaded = withContext(Dispatchers.IO) {
                    runCatching { quickPhraseStore.reloadFromDisk() }.getOrNull()
                }
                if (reloaded != null) {
                    quickPhrases = reloaded
                }
            }
        }
    }
    if (key == PREF_PLUGIN_EPOCH && isPluginBridgeInitialized) {
        mainScope.launch {
            pluginBridge.reloadPlugins()
            if (rawInput.startsWith("/") || rawInput.startsWith("=")) {
                runTranslationPipeline()
            }
        }
    }
}

internal fun NeximeInputMethodService.reopenUserAndLexiconHelpers(storageCtx: Context = activeStorageContext()) {
    lexiconQueryJob?.cancel()
    lexiconQueryJob = null
    clearPendingInputBarrier()
    publishedExpanded = ExpandedInput.EMPTY
    currentWordStartedWithAutoShift = false
    nextWordQueryJob?.cancel()
    nextWordQueryJob = null
    llmNextWordJob?.cancel()
    llmNextWordJob = null
    nextWordGenCounter.incrementAndGet()
    val modelsDir = File(storageCtx.filesDir, "models")
    val sqliteFile = File(modelsDir, "rime_base_words.sqlite")
    val userDictFile = File(modelsDir, "user_dict.sqlite")
    val oldAuto = if (isAutocorrectAndNextWordInitialized) autocorrectAndNextWord else null
    val oldWubiEn = if (isWubiAndEnglishInitialized) wubiAndEnglish else null
    val oldUserDict = if (isUserDictInitialized) userDict else null
    userDict = AndroidUserDict(userDictFile)
    wubiAndEnglish = WubiAndEnglishEngine(sqliteFile, userDictFile)
    autocorrectAndNextWord = PhoneticAutocorrectAndNextWordEngine(sqliteFile, userDictFile)
    if (oldAuto != null || oldWubiEn != null || oldUserDict != null) {
        mainScope.launch(lexiconQueryDispatcher) {
            runCatching { oldAuto?.close() }
            runCatching { oldWubiEn?.close() }
            runCatching { oldUserDict?.close() }
        }
    }
    if (rawInput.isNotEmpty()) {
        if (isEnglishAutocompleteActive) {
            updateEnglishComposing()
        } else if (isT9Active && isPhaseZeroLexiconInitialized) {
            runT9TranslationPipeline()
        } else if (isPhaseZeroLexiconInitialized) {
            runTranslationPipeline()
        }
    }
}

internal fun NeximeInputMethodService.bumpQuickPhrasesEpochFromIme() {
    if (!isPrefsInitialized) return
    val next = prefs.getLongCompat(PREF_QUICK_PHRASES_EPOCH, 0L) + 1L
    lastSelfQuickPhrasesEpoch = next
    prefs.edit().putLong(PREF_QUICK_PHRASES_EPOCH, next).apply()
}

internal fun NeximeInputMethodService.applySelectedSchemaId(requestedSchemaId: String) {
    val nextSchema = if (ShuangpinDecoder.SCHEMAS.containsKey(requestedSchemaId)) {
        requestedSchemaId
    } else {
        "microsoft"
    }
    if (nextSchema != "t9") {
        lastNonT9SchemaId = nextSchema
    }
    if (isPrefsInitialized) {
        prefs.edit()
            .putString(PREF_SCHEMA_ID, nextSchema)
            .apply {
                if (nextSchema != "t9") {
                    putString(PREF_LAST_26KEY_SCHEMA_ID, nextSchema)
                }
            }
            .apply()
    }
    schemaId = nextSchema
    if (inputMode == NeximeInputMode.NORMAL && inputLanguage != NeximeInputLanguage.CHINESE) {
        clearHandwritingState()
        inputLanguage = NeximeInputLanguage.CHINESE
        userPreferredInputLanguage = NeximeInputLanguage.CHINESE
        recentInputLanguages = promoteRecentInputLanguage(
            recentInputLanguages,
            NeximeInputLanguage.CHINESE,
            hideJapaneseInput
        )
        languageBurstOrder = null
        persistPreferredInputLanguage()
    }
    val schemaDef = ShuangpinDecoder.getSchema(nextSchema)
    currentLayer = when {
        schemaDef.type == SchemaType.T9 && !englishMode && isT9CapableInputMode(inputMode) -> NeximeLayer.T9
        else -> NeximeLayer.PRIME
    }
    shiftState = NeximeShiftState.OFF
    shiftTriggeredByAutoCap = false
    lastShiftTapElapsedMs = 0L
    dismissNextWordPredictions()
    lastCommittedChineseWord = ""
    lastEnglishWord = ""
    forgetConfirmWord = null
    overlayPanel = NeximeOverlayPanel.NONE
    clearPendingInputBarrier()
    clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
}

internal fun NeximeInputMethodService.persistPreferredInputLanguage(includeLanguage: Boolean = inputMode == NeximeInputMode.NORMAL) {
    if (!isPrefsInitialized) return
    val editor = prefs.edit()
    var changed = false
    if (prefs.getBoolean(PREF_HIDE_JAPANESE, false) != hideJapaneseInput) {
        editor.putBoolean(PREF_HIDE_JAPANESE, hideJapaneseInput)
        changed = true
    }
    if (includeLanguage) {
        val languageId = userPreferredInputLanguage.id
        val recentEncoded = encodeRecentInputLanguages(recentInputLanguages)
        if (prefs.getString(PREF_INPUT_LANGUAGE, null) != languageId) {
            editor.putString(PREF_INPUT_LANGUAGE, languageId)
            changed = true
        }
        if (prefs.getString(PREF_RECENT_INPUT_LANGUAGES, null) != recentEncoded) {
            editor.putString(PREF_RECENT_INPUT_LANGUAGES, recentEncoded)
            changed = true
        }
    }
    if (changed) editor.apply()
}

internal fun migrateRemovedStrokeLayout(prefs: SharedPreferences) {
    val strokeLanguage = prefs.getString(PREF_INPUT_LANGUAGE, null) == "stroke"
    val strokeSchema = prefs.getString(PREF_SCHEMA_ID, null) == "stroke"
    val strokeLast26 = prefs.getString(PREF_LAST_26KEY_SCHEMA_ID, null) == "stroke"
    if (!strokeLanguage && !strokeSchema && !strokeLast26) return
    prefs.edit().apply {
        if (strokeLanguage) putString(PREF_INPUT_LANGUAGE, NeximeInputLanguage.CHINESE.id)
        if (strokeLanguage || strokeSchema) putString(PREF_SCHEMA_ID, "microsoft")
        if (strokeLast26) putString(PREF_LAST_26KEY_SCHEMA_ID, "microsoft")
    }.apply()
}

internal fun NeximeInputMethodService.syncPersistedInputLanguage(sp: SharedPreferences) {
    val nextHide = sp.getBoolean(PREF_HIDE_JAPANESE, false)
    if (nextHide != hideJapaneseInput) {
        languageBurstOrder = null
    }
    hideJapaneseInput = nextHide
    val decoded = decodeRecentInputLanguages(sp.getString(PREF_RECENT_INPUT_LANGUAGES, null), nextHide)
    recentInputLanguages = decoded
    val saved = parseInputLanguageId(sp.getString(PREF_INPUT_LANGUAGE, null))
    val preferred = coerceVisibleInputLanguage(saved ?: userPreferredInputLanguage, decoded, nextHide)
    userPreferredInputLanguage = preferred
    val storedRecent = sp.getString(PREF_RECENT_INPUT_LANGUAGES, null)
    val recentDirty = storedRecent != null && storedRecent != encodeRecentInputLanguages(decoded)
    val languageDirty = saved != null && saved != preferred
    if (recentDirty || languageDirty) {
        persistPreferredInputLanguage(includeLanguage = true)
    }
    val currentDisabled = inputLanguage != coerceVisibleInputLanguage(inputLanguage, decoded, nextHide)
    val shouldApply = inputMode == NeximeInputMode.NORMAL &&
        inputLanguage != preferred &&
        (saved != null || currentDisabled)
    if (!shouldApply) return
    languageBurstOrder = null
    clearHandwritingState()
    if (rawInput.isNotEmpty()) {
        commitRawBuffer()
    } else {
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
    }
    inputLanguage = preferred
    shiftState = NeximeShiftState.OFF
    shiftTriggeredByAutoCap = false
    lastShiftTapElapsedMs = 0L
    if (currentLayer != NeximeLayer.DIGIT) {
        currentLayer = if (
            usesChineseT9(preferred, inputMode, NeximeLayer.PRIME, ShuangpinDecoder.getSchema(schemaId).type)
        ) {
            NeximeLayer.T9
        } else if (currentLayer == NeximeLayer.T9) {
            NeximeLayer.PRIME
        } else {
            currentLayer
        }
    }
    if (saved == null) {
        persistPreferredInputLanguage()
    }
}

internal fun NeximeInputMethodService.recordRecentEmoji(emoji: String) {
    if (isPrivacyHardened) return
    val trimmed = emoji.trim()
    if (trimmed.isEmpty()) return
    val updated = buildList(MAX_RECENT_EMOJIS) {
        add(trimmed)
        for (existing in recentEmojis) {
            if (existing != trimmed && size < MAX_RECENT_EMOJIS) {
                add(existing)
            }
        }
    }
    recentEmojis = updated
    if (isPrefsInitialized) {
        prefs.edit().putString(PREF_RECENT_EMOJIS, updated.joinToString(",")).apply()
    }
}

internal fun NeximeInputMethodService.recordRecentKaomoji(kaomoji: String) {
    if (isPrivacyHardened || !isUserUnlocked()) return
    val trimmed = kaomoji.trim()
    if (trimmed.isEmpty()) return
    val updated = buildList(MAX_RECENT_KAOMOJI) {
        add(trimmed)
        for (existing in recentKaomoji) {
            if (existing != trimmed && size < MAX_RECENT_KAOMOJI) {
                add(existing)
            }
        }
    }
    recentKaomoji = updated
    if (isPrefsInitialized) {
        prefs.edit().putString(PREF_RECENT_KAOMOJI, updated.joinToString(KAOMOJI_PREF_DELIM)).apply()
    }
}

internal fun NeximeInputMethodService.applyFancyTextIfEligible(text: String, isUtilityTool: Boolean = false): String {
    if (fancyTextStyle == FancyTextStyle.OFF) return text
    if (isUtilityTool || inputMode != NeximeInputMode.NORMAL || inlineTranslateActive) return text
    if (text.isEmpty() || text.all { it.isDigit() || it == '.' || it == '-' || it == ':' || it == '/' || it.isWhitespace() }) {
        return text
    }
    val lower = text.lowercase(Locale.ROOT)
    if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("www.") || lower.contains("@")) {
        return text
    }
    return FancyTextTransformer.transform(text, fancyTextStyle)
}

internal fun NeximeInputMethodService.resolvePreferredGgufFile(modelsDir: File): File {
    val selectedMain = if (isPrefsInitialized) {
        prefs.getString(NeximeInputMethodService.PREF_SELECTED_GGUF_FILE, null)
    } else {
        null
    }
    val selectedChiboard = if (isPrefsInitialized) {
        prefs.getString(NeximeInputMethodService.PREF_SELECTED_CHIBOARD_GGUF_FILE, null)
    } else {
        null
    }
    if (schemaId == "chiboard") {
        val cbFile = GgufModelCatalog.resolveEffectiveModelFile(
            modelsDir = modelsDir,
            slot = GgufModelSlot.CHIBOARD,
            preferredFileName = selectedChiboard
        )
        if (cbFile != null) {
            return cbFile
        }
    }
    return GgufModelCatalog.resolveEffectiveModelFile(
        modelsDir = modelsDir,
        slot = GgufModelSlot.PINYIN_MAIN,
        preferredFileName = selectedMain
    ) ?: File(modelsDir, GgufModelCatalog.LEGACY_MAIN_FILE_NAME)
}

internal fun NeximeInputMethodService.initNativeEngineAsync(storageCtx: Context = activeStorageContext()) {
    if (!isEngineBridgeInitialized || !isUserUnlocked()) return
    nativeInitJob?.cancel()
    val modelsDir = File(storageCtx.filesDir, "models")
    val ggufFile = resolvePreferredGgufFile(modelsDir)
    activeNativeModelPath = ggufFile.absolutePath
    val sqliteFile = File(modelsDir, "rime_base_words.sqlite")
    val typoGraphFile = File(modelsDir, "typo_graph.json")
    val cpuThreads = if (Runtime.getRuntime().availableProcessors() >= 8) 4 else 3
    val cfg = NativeEngineConfig(
        modelPath = ggufFile.absolutePath,
        lexiconPath = sqliteFile.absolutePath,
        typoGraphPath = typoGraphFile.absolutePath,
        nThreads = cpuThreads,
        nGpuLayers = 0,
        numBeams = 4,
        nCtx = 384,
        idleSleepSec = 90,
        lazyLoad = true,
        debounceMs = 220L
    )
    nativeInitJob = mainScope.launch {
        withContext(Dispatchers.IO) {
            if (isEngineBridgeInitialized) {
                runCatching { engineBridge.initialize(cfg) }
            }
        }
    }
}

internal fun NeximeInputMethodService.initializeStorageBackedComponents(storageCtx: Context) {
    val modelsDir = File(storageCtx.filesDir, "models")
    val sqliteFile = File(modelsDir, "rime_base_words.sqlite")
    val singleCharsFile = File(modelsDir, "single_chars.json")
    val customPhrasesFile = File(modelsDir, "custom_phrases.json")
    val userDictFile = File(modelsDir, "user_dict.sqlite")

    if (isQuickPhraseStoreInitialized) runCatching { quickPhraseStore.close() }
    if (isClipboardStoreInitialized) runCatching { clipboardStore.close() }
    if (isAutocorrectAndNextWordInitialized) runCatching { autocorrectAndNextWord.close() }
    if (isWubiAndEnglishInitialized) runCatching { wubiAndEnglish.close() }
    if (isUserDictInitialized) runCatching { userDict.close() }
    if (isPhaseZeroLexiconInitialized) runCatching { phaseZeroLexicon.close() }

    phaseZeroLexicon = AndroidPhaseZeroLexicon(
        sqliteFile = sqliteFile,
        singleCharsFile = singleCharsFile,
        customPhrasesFile = customPhrasesFile
    )
    userDict = AndroidUserDict(userDictFile)
    wubiAndEnglish = WubiAndEnglishEngine(sqliteFile, userDictFile)
    autocorrectAndNextWord = PhoneticAutocorrectAndNextWordEngine(sqliteFile, userDictFile)
    quickPhraseStore = QuickPhraseStore(File(modelsDir, "quick_phrases.json"), { getString(it) }) {
        mainScope.launch {
            if (isQuickPhraseStoreInitialized) {
                quickPhrases = quickPhraseStore.getAll()
            }
        }
    }
    quickPhrases = quickPhraseStore.getAll()
    clipboardStore = AndroidClipboardStore(
        context = this,
        storageFile = File(modelsDir, "clipboard_history.json")
    ) { clips, suggestion ->
        mainScope.launch {
            clipboardItems = clips
            if (isPrivacyHardened) {
                clipboardSuggestion = null
                smartClipEntities = emptyList()
            } else {
                clipboardSuggestion = suggestion
                updateSmartClipEntities(suggestion)
            }
        }
    }
    clipboardStore.setRecordingPaused(isPrivacyHardened)
    refreshClipboardState(syncSystem = false)

    if (!isUserUnlocked()) return

    // Extract bundled assets asynchronously on Dispatchers.IO so Main/UI thread never blocks
    assetInitJob?.cancel()
    assetInitJob = mainScope.launch {
        val hadAssetsBefore = withContext(Dispatchers.IO) {
            ChineseScriptConverter.ensureInitialized(applicationContext)
            val stamp = File(modelsDir, NeximeAssetInstaller.BUNDLE_STAMP_NAME)
            val preExisting = stamp.exists() &&
                sqliteFile.exists() &&
                sqliteFile.length() >= 1_000_000L &&
                singleCharsFile.exists() &&
                customPhrasesFile.exists()
            NeximeAssetInstaller.ensureBundledAssetsExtracted(storageCtx)
            preExisting
        }
        if (!hadAssetsBefore) {
            val prevLex = if (isPhaseZeroLexiconInitialized) phaseZeroLexicon else null
            phaseZeroLexicon = AndroidPhaseZeroLexicon(
                sqliteFile = sqliteFile,
                singleCharsFile = singleCharsFile,
                customPhrasesFile = customPhrasesFile
            )
            prevLex?.let { runCatching { it.close() } }
            reopenUserAndLexiconHelpers(storageCtx)
            if (rawInput.isNotEmpty() && !englishMode) {
                if (isT9Active) {
                    runT9TranslationPipeline()
                } else {
                    runTranslationPipeline()
                }
            }
        }
        if (NeximeAssetInstaller.hasBundledGgufAsset(storageCtx) &&
            !NeximeAssetInstaller.isBundledGgufCurrent(storageCtx)
        ) {
            NeximeAssetInstaller.ensureBundledGgufExtractedAsync(storageCtx) {
                mainScope.launch { initNativeEngineAsync(activeStorageContext()) }
            }
        } else {
            initNativeEngineAsync(storageCtx)
        }
    }
}

internal fun NeximeInputMethodService.isSubtypeEnglish(subtype: InputMethodSubtype?): Boolean {
    if (subtype == null) return false
    val tag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) subtype.languageTag else ""
    if (tag.startsWith("en", ignoreCase = true)) return true
    @Suppress("DEPRECATION")
    return subtype.locale.startsWith("en", ignoreCase = true)
}

internal fun NeximeInputMethodService.performServiceOnCreate() {
    savedStateController.performRestore(null)
    moveLifecycleTo(Lifecycle.State.CREATED)

    // Initialize bundled EmojiCompat idempotently & non-blockingly for Android 9–11 emoji parity
    runCatching {
        if (!EmojiCompat.isConfigured()) {
            val emojiExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                Thread(r, "nexime-emoji-compat").apply { isDaemon = true }
            }
            EmojiCompat.init(BundledEmojiCompatConfig(applicationContext, emojiExecutor))
        }
    }

    val initialSubtype = runCatching {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.currentInputMethodSubtype
    }.getOrNull()
    lastSystemInputSubtype = initialSubtype
    if (initialSubtype != null) {
        val initEn = isSubtypeEnglish(initialSubtype)
        inputLanguage = if (initEn) NeximeInputLanguage.ENGLISH else NeximeInputLanguage.CHINESE
        userPreferredInputLanguage = inputLanguage
    }

    val unlocked = isUserUnlocked()
    val initialCtx = if (unlocked) this else createDeviceProtectedStorageContext()
    prefs = initialCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    migrateRemovedStrokeLayout(prefs)
    prefs.registerOnSharedPreferenceChangeListener(prefListener)
    reloadPreferences(prefs)

    engineBridge = NativeEngineBridge()
    voiceController = AndroidVoiceInputController(
        context = this,
        onStateChanged = { next ->
            voiceState = next
            updateSpaceVoiceSession(next.status)
        },
        onCommitTranscript = { transcript, langTag ->
            commitVoiceTranscript(transcript, langTag)
        },
        onReplaceLastCommitted = { previous, replacement ->
            replaceLastVoiceTranscript(previous, replacement)
        },
        onPermissionGrantedWhileHidden = {
            pendingVoiceResumeUntilMs = SystemClock.elapsedRealtime() + 15_000L
        },
        onSystemPromptStarted = {
            voiceSystemPromptProtectedUntilMs = SystemClock.elapsedRealtime() + 60_000L
        },
        onPartialComposingText = { updateVoiceEditorComposing(it) }
    )
    voiceController.setContinuousMode(voiceContinuousMode)
    voiceController.updateAsrConfig(voiceAsrConfig)
    voiceController.updateFallbackAsrConfig(voiceFallbackAsrConfig)
    voiceController.setContextHintProvider {
        if (isPrivacyHardened || noSuggestionsFlag || inputMode != NeximeInputMode.NORMAL) {
            ""
        } else {
            val before = runCatching {
                currentInputConnection?.getTextBeforeCursor(48, 0)?.toString()
            }.getOrNull().orEmpty()
            before.ifBlank { rollingCtx.takeLast(48) }
        }
    }
    voiceController.updateConfiguration(
        voiceLangMode = voiceLanguageMode,
        preferOnDevice = voicePreferOnDevice,
        englishMode = englishMode
    )
    pluginBridge = QuickJsPluginBridge(
        context = this,
        onCommitText = { text ->
            mainScope.launch { commitFinalText(text) }
        },
        onReplaceInput = { next ->
            mainScope.launch { replaceRawInput(next) }
        },
        onSelectSchema = { nextSchema ->
            mainScope.launch { applySelectedSchemaId(nextSchema) }
        },
        onOpenSettings = { section ->
            runCatching {
                startActivity(SettingsActivity.createDeepLinkIntent(this, section = section))
            }
        }
    )

    initializeStorageBackedComponents(initialCtx)

    if (!unlocked) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_USER_UNLOCKED && isUserUnlocked()) {
                    unregisterUserUnlockedReceiver()
                    if (isPrefsInitialized) {
                        runCatching { prefs.unregisterOnSharedPreferenceChangeListener(prefListener) }
                    }
                    prefs = selfService.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    migrateRemovedStrokeLayout(prefs)
                    prefs.registerOnSharedPreferenceChangeListener(prefListener)
                    reloadPreferences(prefs)
                    initializeStorageBackedComponents(selfService)
                    if (isPluginBridgeInitialized) {
                        pluginBridge.reloadPluginsAsync()
                    }
                }
            }
        }
        userUnlockedReceiver = receiver
        val filter = IntentFilter(Intent.ACTION_USER_UNLOCKED)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
        }
    }
}

internal fun NeximeInputMethodService.unregisterUserUnlockedReceiver() {
    val receiver = userUnlockedReceiver ?: return
    userUnlockedReceiver = null
    runCatching { unregisterReceiver(receiver) }
}

internal fun NeximeInputMethodService.reloadPreferences(sp: SharedPreferences) {
    handwritingFullScreen = sp.getBoolean(NeximeInputMethodService.PREF_HANDWRITING_FULL_SCREEN, false)
    handwritingAutoCommitMs = sp.getInt(NeximeInputMethodService.PREF_HANDWRITING_AUTO_COMMIT_MS, 0)
    val prevSchema = schemaId
    val prevTypo = typoTolerant
    val prevTrad = traditionalChinese
    val prevFuzzy = fuzzyPinyinConfig
    val prevEnglishLetterMode = englishLetterMode
    val prevTwoRowCandidateMode = twoRowCandidateMode

    val nextSchema = sp.getString(PREF_SCHEMA_ID, "microsoft") ?: "microsoft"
    schemaId = if (ShuangpinDecoder.SCHEMAS.containsKey(nextSchema)) nextSchema else "microsoft"
    val savedLast26 = sp.getString(PREF_LAST_26KEY_SCHEMA_ID, null)
    if (!savedLast26.isNullOrEmpty() && savedLast26 != "t9" && ShuangpinDecoder.SCHEMAS.containsKey(savedLast26)) {
        lastNonT9SchemaId = savedLast26
    } else if (schemaId != "t9") {
        lastNonT9SchemaId = schemaId
    }
    if (prevSchema != schemaId) {
        val nextSchemaType = ShuangpinDecoder.getSchema(schemaId).type
        if (currentLayer != NeximeLayer.DIGIT) {
            currentLayer = if (usesChineseT9(inputLanguage, inputMode, NeximeLayer.PRIME, nextSchemaType)) {
                NeximeLayer.T9
            } else if (currentLayer == NeximeLayer.T9) {
                NeximeLayer.PRIME
            } else {
                currentLayer
            }
        }
        if (isEngineBridgeInitialized && isUserUnlocked() && (prevSchema == "chiboard" || schemaId == "chiboard")) {
            val targetPath = resolvePreferredGgufFile(File(activeStorageContext().filesDir, "models")).absolutePath
            if (targetPath != activeNativeModelPath) {
                initNativeEngineAsync()
            }
        }
    }

    typoTolerant = sp.getBoolean(PREF_TYPO_TOLERANT, true)
    hapticEnabled = sp.getBoolean(PREF_HAPTIC_ENABLED, true)
    showNumberRow = sp.getBoolean(PREF_SHOW_NUMBER_ROW, false)
    showShuangpinHints = sp.getBoolean(PREF_SHOW_SHUANGPIN_HINTS, false)
    bottomPaddingDp = sp.getInt(PREF_BOTTOM_PADDING_DP, DEFAULT_BOTTOM_PADDING_DP).coerceIn(0, 96)
    respectNavBarInset = sp.getBoolean(PREF_RESPECT_NAV_BAR_INSET, true)
    keyboardHeightPercent = sp.getInt(PREF_KEYBOARD_HEIGHT_PERCENT, 100).coerceIn(75, 130)
    keyboardWidthPercent = sp.getInt(PREF_KEYBOARD_WIDTH_PERCENT, 100).coerceIn(72, 100)
    keyboardOffsetXDp = sp.getInt(PREF_KEYBOARD_OFFSET_X_DP, 0).coerceIn(-80, 80)
    val rawOneHanded = sp.getString(PREF_ONE_HANDED_MODE, "off") ?: "off"
    oneHandedMode = if (rawOneHanded == "left" || rawOneHanded == "right") rawOneHanded else "off"
    toolbarOrder = parseToolbarOrder(
        sp.getString(PREF_TOOLBAR_ORDER, null)
            ?: sp.getString(PREF_LEGACY_TOOLBAR_ORDER_ALIAS, null)
    )
    hiddenToolbarTools = sp.getStringSet(NeximeInputMethodService.PREF_HIDDEN_TOOLBAR_TOOLS, null).orEmpty().toSet()
    voiceLanguageMode = VoiceInputLogic.normalizeLanguageModePref(
        sp.getString(PREF_VOICE_LANGUAGE_MODE, VoiceInputLogic.VOICE_LANG_MODE_AUTO)
    )
    voicePreferOnDevice = sp.getBoolean(PREF_VOICE_PREFER_ON_DEVICE, false)
    voiceAsrConfig = VoiceAsrConfig(
        backendMode = VoiceAsrConfig.normalizeBackendMode(
            sp.getString(
                PREF_VOICE_BACKEND_MODE,
                if (isUserUnlocked()) VoiceAsrConfig.BACKEND_EXAPI else VoiceAsrConfig.BACKEND_SYSTEM
            )
        ),
        apiFormat = VoiceAsrConfig.normalizeApiFormat(
            sp.getString(PREF_VOICE_API_FORMAT, VoiceAsrConfig.FORMAT_WHISPER)
        ),
        baseUrl = sp.getString(PREF_VOICE_API_BASE_URL, "")?.trim().orEmpty(),
        apiKey = sp.getString(PREF_VOICE_API_KEY, "")?.trim().orEmpty(),
        model = sp.getString(PREF_VOICE_API_MODEL, VoiceAsrConfig.DEFAULT_MODEL)
            ?.trim()
            .orEmpty(),
        prompt = sp.getString(PREF_VOICE_API_PROMPT, "")?.trim().orEmpty()
    )

    // Wave 1B 15 new shared preferences + floating offsets
    colorPreset = NeximeColorPreset.fromId(
        sp.getString(PREF_COLOR_PRESET, NeximeColorPreset.DYNAMIC.id)
    ).id
    showKeyBorders = sp.getBoolean(PREF_SHOW_KEY_BORDERS, true)
    keyPreviewPopupEnabled = sp.getBoolean(PREF_KEY_PREVIEW_POPUP, true)
    longPressDelayMs = sp.getInt(PREF_LONG_PRESS_DELAY_MS, 280).coerceIn(150, 600)
    keySoundEnabled = sp.getBoolean(PREF_KEY_SOUND_ENABLED, false)
    keySoundVolume = sp.getInt(PREF_KEY_SOUND_VOLUME, 50).coerceIn(0, 100)
    hapticIntensity = readHapticIntensity(sp)
    keyFeedbackStyle = KeyFeedbackStyle.fromId(sp.getString(PREF_KEY_FEEDBACK_STYLE, null))
    if (keySoundEnabled) KeyFeedback.preload(this)
    autoCapEnabled = sp.getBoolean(PREF_AUTO_CAP_ENABLED, true)
    doubleSpacePeriodEnabled = sp.getBoolean(PREF_DOUBLE_SPACE_PERIOD, true)
    glideTypingEnabled = sp.getBoolean(PREF_GLIDE_TYPING_ENABLED, true)
    chineseAutoPairEnabled = sp.getBoolean(PREF_CHINESE_AUTO_PAIR, true)
    floatingMode = sp.getBoolean(PREF_FLOATING_MODE, false)
    floatingOffsetXDp = sp.getInt(PREF_FLOATING_OFFSET_X_DP, 0).coerceIn(-160, 160)
    floatingOffsetYDp = sp.getInt(PREF_FLOATING_OFFSET_Y_DP, 0).coerceIn(-240, 0)
    fuzzyPinyinConfig = FuzzyPinyinConfig.fromPrefString(
        sp.getString(PREF_FUZZY_PINYIN_CONFIG, null)
    )
    voiceContinuousMode = sp.getBoolean(PREF_VOICE_CONTINUOUS, true)
    recentEmojis = parseRecentEmojis(sp.getString(PREF_RECENT_EMOJIS, null))
    cloudSuggestionsEnabled = !BuildConfig.OFFLINE && sp.getBoolean(PREF_CLOUD_SUGGESTIONS_ENABLED, true)
    cloudProvider = CloudProvider.fromId(sp.getString(PREF_CLOUD_PROVIDER, CloudProvider.AUTO.id))
    cloudWifiOnly = sp.getBoolean(PREF_CLOUD_WIFI_ONLY, false)
    if (!cloudSuggestionsEnabled) {
        cloudPinyinJob?.cancel()
        cloudPinyinJob = null
        cloudAssocJob?.cancel()
        cloudAssocJob = null
        cloudSuggestionEngine.clearCache()
        asyncCloudLoading = false
        latestAsyncCloudCandidates = emptyList()
        if (asyncCandidates.any { it.source.startsWith("cloud") }) {
            asyncCandidates = interleaveAsyncCandidates(
                cloudList = emptyList(),
                llmList = latestAsyncLlmCandidates,
                maxItems = 12
            )
        }
        if (candidates.any { it.source == "cloud_pinyin" || it.source == "cloud_assoc" }) {
            val stripped = candidates.filterNot { it.source == "cloud_pinyin" || it.source == "cloud_assoc" }
            candidates = stripped
            highlightedIndex = if (stripped.isEmpty()) 0 else highlightedIndex.coerceIn(0, stripped.lastIndex)
            if (stripped.isEmpty() && rawInput.isEmpty()) {
                showingNextWordPredictions = false
            }
        }
    }

    val prevLlmEnabled = llmSuggestEnabled
    val prevLlmBaseUrl = llmSuggestBaseUrl
    val prevLlmApiKey = llmSuggestApiKey
    val prevLlmModel = llmSuggestModel
    llmSuggestEnabled = !BuildConfig.OFFLINE && sp.getBoolean(PREF_LLM_SUGGEST_ENABLED, false)
    llmSuggestBaseUrl = sp.getString(PREF_LLM_SUGGEST_BASE_URL, LlmNextWordEngine.DEFAULT_BASE_URL)
        ?.trim()
        .orEmpty()
    llmSuggestApiKey = sp.getString(PREF_LLM_SUGGEST_API_KEY, "")?.trim().orEmpty()
    llmSuggestModel = sp.getString(PREF_LLM_SUGGEST_MODEL, LlmNextWordEngine.DEFAULT_MODEL)
        ?.trim()
        .orEmpty()
    if (
        prevLlmEnabled != llmSuggestEnabled ||
        prevLlmBaseUrl != llmSuggestBaseUrl ||
        prevLlmApiKey != llmSuggestApiKey ||
        prevLlmModel != llmSuggestModel
    ) {
        llmNextWordEngine.clearCache()
        llmNextWordEngine.resetCircuitBreaker()
        inlineTranslationEngine.resetCircuitBreaker()
    }
    if (!llmSuggestEnabled) {
        llmNextWordJob?.cancel()
        llmNextWordJob = null
        llmNextWordEngine.clearCache()
        if (rawInput.isEmpty()) {
            asyncLlmLoading = false
        }
        if (latestAsyncLlmCandidates.any { it.source == "llm_next" }) {
            latestAsyncLlmCandidates = latestAsyncLlmCandidates.filterNot { it.source == "llm_next" }
            asyncCandidates = interleaveAsyncCandidates(
                cloudList = latestAsyncCloudCandidates,
                llmList = latestAsyncLlmCandidates,
                maxItems = 12
            )
        }
        if (candidates.any { it.source == "llm_next" }) {
            val stripped = candidates.filterNot { it.source == "llm_next" }
            candidates = stripped
            highlightedIndex = if (stripped.isEmpty()) 0 else highlightedIndex.coerceIn(0, stripped.lastIndex)
            if (stripped.isEmpty() && rawInput.isEmpty()) {
                showingNextWordPredictions = false
            }
        }
    }

    // Productivity & Smart Modes 7 new shared preferences
    flickUpEnabled = sp.getBoolean(PREF_FLICK_UP_ENABLED, true)
    flickDownUppercaseEnabled = sp.getBoolean(PREF_FLICK_DOWN_UPPERCASE, true)
    smartDigitPunctEnabled = sp.getBoolean(PREF_SMART_DIGIT_PUNCT, true)
    t9IdlePunctuations = parseT9PunctOrderPref(sp.getString(PREF_T9_PUNCT_ORDER, null))
    fancyTextStyle = FancyTextStyle.fromId(sp.getString(PREF_FANCY_TEXT_STYLE, FancyTextStyle.OFF.id))
    recentKaomoji = parseRecentKaomoji(sp.getString(PREF_RECENT_KAOMOJI, null))
    recentLatexIds = sp.getString(PREF_RECENT_LATEX_IDS, null)
        ?.split(",")
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() && LatexCatalog.findById(it) != null }
        ?.distinct()
        ?.take(24)
        ?: recentLatexIds
    val savedLatexCat = sp.getString(PREF_LAST_LATEX_CATEGORY, null)
    if (!savedLatexCat.isNullOrBlank()) {
        runCatching { LatexCategory.valueOf(savedLatexCat) }.getOrNull()?.let { activeLatexCategory = it }
    }
    inlineTranslateDirection = TranslateDirection.fromId(
        sp.getString(PREF_TRANSLATE_DIRECTION, null)
            ?: sp.getString(PREF_INLINE_TRANSLATE_DIRECTION_ALIAS, TranslateDirection.AUTO_ZH_EN.id)
    )
    englishLetterMode = sp.getBoolean(PREF_ENGLISH_LETTER_MODE, false)
    traditionalChinese = sp.getBoolean(PREF_TRADITIONAL_CHINESE, false)
    twoRowCandidateMode = sp.getBoolean(PREF_TWO_ROW_CANDIDATES, true)
    if (prevEnglishLetterMode != englishLetterMode && englishLetterMode) {
        if (shiftTriggeredByAutoCap) {
            shiftState = NeximeShiftState.OFF
            shiftTriggeredByAutoCap = false
            lastShiftTapElapsedMs = 0L
        }
        if (englishMode && rawInput.isNotEmpty()) {
            clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
        }
        dismissNextWordPredictions()
        clearEnglishAutocorrectUndo()
    }
    if (prevTwoRowCandidateMode != twoRowCandidateMode) {
        clearAsyncCandidatesState()
    }

    voiceFallbackAsrConfig = deriveFallbackAsrConfigFromLlm(
        llmBaseUrl = llmSuggestBaseUrl,
        llmApiKey = llmSuggestApiKey
    )

    syncPersistedInputLanguage(sp)

    if (isVoiceControllerInitialized) {
        voiceController.setContinuousMode(voiceContinuousMode)
        voiceController.updateAsrConfig(voiceAsrConfig)
        voiceController.updateFallbackAsrConfig(voiceFallbackAsrConfig)
        voiceController.updateConfiguration(
            voiceLangMode = voiceLanguageMode,
            preferOnDevice = voicePreferOnDevice,
            englishMode = englishMode
        )
    }

    val nextInline = sp.getBoolean(PREF_INLINE_COMPOSING, DEFAULT_INLINE_COMPOSING)
    if (!englishMode) {
        if (inlineComposing && !nextInline && hadInlineComposingInEditor) {
            clearEditorInlineComposing(currentInputConnection)
        } else if (!inlineComposing && nextInline && rawInput.isNotEmpty()) {
            val preedit = currentExpanded.inlinePreedit.ifEmpty { rawInput }
            markOwnEditorMutation()
            runCatching { currentInputConnection?.setComposingText(preedit, 1) }
            hadInlineComposingInEditor = true
            editorComposingSpanActive = true
            lastInlineComposingText = preedit
        }
    }
    inlineComposing = nextInline

    val rawTheme = sp.getString(PREF_THEME_MODE, "system") ?: "system"
    themeMode = if (rawTheme == "dark" || rawTheme == "light") rawTheme else "system"
    applyWindowNavigationBarStyle()

    if (rawInput.isNotEmpty()) {
        if (isEnglishAutocompleteActive && prevTypo != typoTolerant) {
            updateEnglishComposing()
        } else if (
            !englishMode &&
            (prevSchema != schemaId || prevTypo != typoTolerant || prevTrad != traditionalChinese || prevFuzzy != fuzzyPinyinConfig || prevTwoRowCandidateMode != twoRowCandidateMode) &&
            isPhaseZeroLexiconInitialized
        ) {
            if (isT9Active) {
                runT9TranslationPipeline()
            } else {
                runTranslationPipeline()
            }
        }
    }
}

internal fun NeximeInputMethodService.isEffectiveDarkTheme(): Boolean {
    if (isIncognito) return true
    return when (themeMode.lowercase(Locale.ROOT)) {
        "dark" -> true
        "light" -> false
        else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    }
}

internal fun NeximeInputMethodService.applyWindowNavigationBarStyle() {
    val win = window?.window ?: return
    val isDark = isEffectiveDarkTheme()
    val palette = resolveStaticThemePalette(
        useDark = isDark,
        colorPreset = colorPreset,
        showKeyBorders = showKeyBorders,
        isIncognito = isIncognito
    )
    val useTransparentNav = floatingMode || (oneHandedMode == "off" && keyboardWidthPercent < 100)
    runCatching {
        @Suppress("DEPRECATION")
        win.navigationBarColor = if (useTransparentNav) {
            AndroidColor.TRANSPARENT
        } else {
            palette.keyboardBg.toArgb()
        }
        WindowInsetsControllerCompat(win, win.decorView).isAppearanceLightNavigationBars = !isDark
    }
}

@RequiresApi(Build.VERSION_CODES.R)
internal fun NeximeInputMethodService.buildInlineSuggestionsRequest(uiExtras: Bundle): InlineSuggestionsRequest? {
    return runCatching {
        val isDark = isEffectiveDarkTheme()
        val palette = resolveStaticThemePalette(
            useDark = isDark,
            colorPreset = colorPreset,
            showKeyBorders = showKeyBorders,
            isIncognito = isIncognito
        )
        val chipBgIcon = Icon.createWithResource(this, R.drawable.bg_autofill_chip)
            .setTint(palette.pillKeyBg.toArgb())
        val titleArgb = palette.pillKeyContent.toArgb()
        val subtitleArgb = palette.keyHintLabel.toArgb()

        val style = InlineSuggestionUi.newStyleBuilder()
            .setSingleIconChipStyle(
                ViewStyle.Builder()
                    .setBackground(chipBgIcon)
                    .setPadding(dpToPx(8), dpToPx(4), dpToPx(8), dpToPx(4))
                    .build()
            )
            .setChipStyle(
                ViewStyle.Builder()
                    .setBackground(chipBgIcon)
                    .setPadding(dpToPx(12), dpToPx(4), dpToPx(12), dpToPx(4))
                    .build()
            )
            .setTitleStyle(
                TextViewStyle.Builder()
                    .setTextColor(titleArgb)
                    .setTextSize(13f)
                    .build()
            )
            .setSubtitleStyle(
                TextViewStyle.Builder()
                    .setTextColor(subtitleArgb)
                    .setTextSize(11f)
                    .build()
            )
            .setStartIconStyle(
                ImageViewStyle.Builder()
                    .setLayoutMargin(0, 0, dpToPx(6), 0)
                    .build()
            )
            .setEndIconStyle(
                ImageViewStyle.Builder()
                    .setLayoutMargin(dpToPx(6), 0, 0, 0)
                    .build()
            )
            .build()

        val stylesBundle = UiVersions.newStylesBuilder()
            .addStyle(style)
            .build()

        val spec = InlinePresentationSpec.Builder(
            Size(dpToPx(48), dpToPx(34)),
            Size(dpToPx(280), dpToPx(42))
        )
            .setStyle(stylesBundle)
            .build()

        InlineSuggestionsRequest.Builder(listOf(spec))
            .setMaxSuggestionCount(6)
            .setSupportedLocales(resources.configuration.locales)
            .build()
    }.getOrNull()
}

@RequiresApi(Build.VERSION_CODES.R)
internal fun NeximeInputMethodService.handleInlineSuggestionsResponse(response: InlineSuggestionsResponse): Boolean {
    val gen = inlineAutofillGenCounter.incrementAndGet()
    inlineAutofillViews = emptyList()
    val suggestions = response.inlineSuggestions.take(6)
    if (suggestions.isEmpty()) return true
    val inflated = arrayOfNulls<View>(suggestions.size)
    val chipSize = Size(ViewGroup.LayoutParams.WRAP_CONTENT, dpToPx(36))
    suggestions.forEachIndexed { idx, suggestion ->
        runCatching {
            suggestion.inflate(this, chipSize, mainExecutor) { view ->
                if (inlineAutofillGenCounter.get() != gen) return@inflate
                if (view != null) {
                    (view as? android.widget.inline.InlineContentView)?.setZOrderedOnTop(false)
                    inflated[idx] = view
                    inlineAutofillViews = inflated.filterNotNull()
                }
            }
        }
    }
    return true
}

internal fun NeximeInputMethodService.applyEditorInfoState(info: EditorInfo?, restarting: Boolean) {
    val inputType = info?.inputType ?: InputType.TYPE_CLASS_TEXT
    val imeOptions = info?.imeOptions ?: 0
    currentEditorInputType = inputType

    val profile = analyzeEditorInfo(inputType, imeOptions)

    val detectedMode = when (profile.inputMode) {
        "password", "number_pin" -> NeximeInputMode.PASSWORD
        "email" -> NeximeInputMode.EMAIL
        "uri" -> NeximeInputMode.URI
        else -> NeximeInputMode.NORMAL
    }
    inputMode = detectedMode
    digitSubMode = profile.digitSubMode ?: NeximeDigitSubMode.NUMBER_PLAIN
    incognitoNoPersonalizedLearning = profile.isIncognito
    isIncognito = profile.isIncognito
    noSuggestionsFlag = profile.noSuggestions
    allowAutoCapFlag = profile.allowAutoCap
    allowAutocorrectFlag = profile.allowAutocorrect

    val visiblePreferred = coerceVisibleInputLanguage(
        userPreferredInputLanguage,
        recentInputLanguages,
        hideJapaneseInput
    )
    if (visiblePreferred != userPreferredInputLanguage) {
        userPreferredInputLanguage = visiblePreferred
        recentInputLanguages = promoteRecentInputLanguage(
            recentInputLanguages,
            visiblePreferred,
            hideJapaneseInput
        )
        languageBurstOrder = null
        persistPreferredInputLanguage(includeLanguage = true)
    }
    inputLanguage = resolveEditorInputLanguage(detectedMode, userPreferredInputLanguage)

    val protectedVoice = !isPrivacyHardened && isVoiceLifecycleProtected()
    val restartingVoice = !isPrivacyHardened && restarting &&
        (overlayPanel == NeximeOverlayPanel.VOICE || spaceVoiceSession != SpaceVoiceSession.NONE)
    if (!restartingVoice) {
        val activeSchemaType = ShuangpinDecoder.getSchema(schemaId).type
        currentLayer = when {
            profile.startInDigitLayer -> NeximeLayer.DIGIT
            usesChineseT9(inputLanguage, detectedMode, NeximeLayer.PRIME, activeSchemaType) ->
                NeximeLayer.T9
            else -> NeximeLayer.PRIME
        }
    }
    val preserveVoicePanel = protectedVoice || (restartingVoice && overlayPanel == NeximeOverlayPanel.VOICE)
    if (isPrivacyHardened) {
        pendingVoiceResumeUntilMs = 0L
        voiceAutoResumedProtectedUntilMs = 0L
        voiceSystemPromptProtectedUntilMs = 0L
    }
    overlayPanel = if (preserveVoicePanel) NeximeOverlayPanel.VOICE else NeximeOverlayPanel.NONE
    selectionLockActive = false
    clipboardMultiSelectMode = false
    selectedClipIds = emptySet()
    forgetConfirmWord = null
    clearUndoChip()
    isBackspaceSwipeActive = false
    pendingSpaceUndo = null
    lastCommitWasAutoSpace = false
    lastSpaceTapTimeMs = 0L

    if (!restarting || isPrivacyHardened) {
        rollingCtx = ""
    }
    if (isClipboardStoreInitialized) {
        clipboardStore.setRecordingPaused(isPrivacyHardened)
    }
    if (isPrivacyHardened) {
        closeInlineTranslate()
        clipboardSuggestion = null
        smartClipEntities = emptyList()
        if (isClipboardStoreInitialized) {
            clipboardStore.stopScreenshotObserver()
        }
    } else if (detectedMode != NeximeInputMode.NORMAL) {
        closeInlineTranslate()
    }
    clearHandwritingState()

    if (isVoiceControllerInitialized) {
        if (isPrivacyHardened) {
            voiceController.clearRetryableAudio()
        }
        if (!protectedVoice && !restartingVoice) {
            spaceVoiceSession = SpaceVoiceSession.NONE
            voiceController.cancelAndReset(resetLanguageOverride = true)
        }
        voiceController.setContinuousMode(voiceContinuousMode)
        voiceController.updateAsrConfig(voiceAsrConfig)
        voiceController.updateFallbackAsrConfig(voiceFallbackAsrConfig)
        voiceController.updateConfiguration(
            voiceLangMode = voiceLanguageMode,
            preferOnDevice = voicePreferOnDevice,
            englishMode = englishMode
        )
    }
    if (!protectedVoice && !restartingVoice) lastVoiceCommittedExact = ""

    editorAction = when (profile.editorAction) {
        "SEARCH" -> NeximeEditorAction.SEARCH
        "SEND" -> NeximeEditorAction.SEND
        "GO" -> NeximeEditorAction.GO
        "NEXT" -> NeximeEditorAction.NEXT
        "PREVIOUS" -> NeximeEditorAction.PREVIOUS
        "DONE" -> NeximeEditorAction.DONE
        else -> NeximeEditorAction.ENTER
    }

    shiftState = NeximeShiftState.OFF
    shiftTriggeredByAutoCap = false
    lastShiftTapElapsedMs = 0L
    quoteDoubleOpen = true
    moreCandidatesExpanded = false
    singleCharFilter = false
    singleCharToneFilter = 0
    candidateLengthFilter = 0
    hadInlineComposingInEditor = false
    editorComposingSpanActive = false
    lastInlineComposingText = ""
    hadEnglishComposingInEditor = false
    lastEnglishWord = ""
    clearEnglishAutocorrectUndo()
    lastCommittedChineseWord = ""
    showingNextWordPredictions = false
    lastKnownSelStart = -1
    lastKnownSelEnd = -1
    clearPendingInputBarrier()
    clearComposeState(finishComposingInEditor = false)
    applyWindowNavigationBarStyle()
}
