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

internal fun NeximeInputMethodService.triggerPostVoiceLlmContinuationIfEligible() {
    if (
        overlayPanel != NeximeOverlayPanel.NONE ||
        rawInput.isNotEmpty() ||
        lastVoiceCommittedExact.isEmpty() ||
        !canUseLlmNextWord()
    ) {
        return
    }
    val ctx = resolveEffectiveContext().ifBlank { lastVoiceCommittedExact }
    if (ctx.trim().length >= 2) {
        val nwGen = nextWordGenCounter.incrementAndGet()
        scheduleLlmNextWordSuggestions(nwGen = nwGen, surroundingContext = ctx, isEnglish = englishMode)
    }
}

internal fun NeximeInputMethodService.isInlineTranslateCapturing(): Boolean =
    inlineTranslateActive && !isPrivacyHardened && isUserUnlocked()

internal fun NeximeInputMethodService.clearInlineTranslateBuffers() {
    inlineTranslateJob?.cancel()
    inlineTranslateJob = null
    inlineTranslateGenCounter.incrementAndGet()
    inlineTranslateSourceText = ""
    inlineTranslateResultText = ""
    inlineTranslateLoading = false
    inlineTranslateOfflineFallback = false
    inlineTranslateErrorMessage = null
}

internal fun NeximeInputMethodService.closeInlineTranslate() {
    inlineTranslateActive = false
    clearInlineTranslateBuffers()
}

internal fun NeximeInputMethodService.scheduleInlineTranslation(overrideText: String? = null, debounceMs: Long = 220L) {
    inlineTranslateJob?.cancel()
    inlineTranslateJob = null
    inlineTranslateErrorMessage = null
    val tGen = inlineTranslateGenCounter.incrementAndGet()
    if (!isInlineTranslateCapturing()) {
        inlineTranslateLoading = false
        inlineTranslateResultText = ""
        inlineTranslateOfflineFallback = false
        return
    }
    val textToTranslate = (overrideText ?: inlineTranslateSourceText).trim()
    if (textToTranslate.isEmpty()) {
        inlineTranslateLoading = false
        inlineTranslateResultText = ""
        inlineTranslateOfflineFallback = false
        return
    }
    val dirSnapshot = inlineTranslateDirection
    val wifiOnlySnapshot = cloudWifiOnly
    val appCtx = applicationContext
    val llmCfgSnapshot = LlmSuggestConfig(
        enabled = llmSuggestEnabled,
        baseUrl = llmSuggestBaseUrl,
        apiKey = llmSuggestApiKey,
        model = llmSuggestModel
    ).takeIf { !isPrivacyHardened && !noSuggestionsFlag && it.isConfigured }
    inlineTranslateLoading = true
    inlineTranslateJob = mainScope.launch {
        if (debounceMs > 0L) {
            delay(debounceMs)
        }
        if (inlineTranslateGenCounter.get() != tGen ||
            !isInlineTranslateCapturing()
        ) {
            return@launch
        }
        val result = runCatching {
            inlineTranslationEngine.translate(
                context = appCtx,
                text = textToTranslate,
                direction = dirSnapshot,
                wifiOnly = wifiOnlySnapshot,
                llmConfig = llmCfgSnapshot
            )
        }.getOrNull()
        if (inlineTranslateGenCounter.get() != tGen ||
            !inlineTranslateActive ||
            isPrivacyHardened
        ) {
            return@launch
        }
        inlineTranslateLoading = false
        if (result != null && result.translated.isNotEmpty()) {
            val shouldNormZh = dirSnapshot == TranslateDirection.EN_TO_ZH ||
                (dirSnapshot == TranslateDirection.AUTO_ZH_EN && containsCjkIdeograph(result.translated))
            inlineTranslateResultText = if (shouldNormZh) {
                ChineseScriptConverter.normalizeText(result.translated, traditionalChinese)
            } else {
                result.translated
            }
            inlineTranslateOfflineFallback = result.fromOfflineFallback
            inlineTranslateErrorMessage = null
        } else {
            inlineTranslateResultText = ""
            inlineTranslateOfflineFallback = false
            inlineTranslateErrorMessage = getString(result?.errorRes ?: R.string.service_translation_network)
        }
    }
}

internal fun NeximeInputMethodService.appendToInlineTranslateSource(chunk: String) {
    if (chunk.isEmpty()) return
    inlineTranslateSourceText = (inlineTranslateSourceText + chunk).takeLast(500)
    scheduleInlineTranslation(inlineTranslateSourceText, debounceMs = 220L)
}

internal fun NeximeInputMethodService.undoVoiceLastUtterance(): Boolean {
    val target = lastVoiceCommittedExact.ifEmpty { voiceState.lastCommittedUtterance }
    if (target.isEmpty()) return false
    val ic = currentInputConnection ?: return false
    val before = runCatching {
        ic.getTextBeforeCursor(target.length + 4, 0)?.toString()
    }.getOrNull() ?: return false
    val deleteLen = when {
        before.endsWith(target) -> target.length
        before.endsWith("$target ") -> target.length + 1
        else -> {
            lastVoiceCommittedExact = ""
            if (isVoiceControllerInitialized) {
                voiceController.clearLastCommittedUtterance()
            }
            return false
        }
    }
    markOwnEditorMutation()
    runCatching {
        ic.beginBatchEdit()
        try {
            ic.deleteSurroundingText(deleteLen, 0)
        } finally {
            runCatching { ic.endBatchEdit() }
        }
    }
    if (rollingCtx.length >= deleteLen) {
        rollingCtx = rollingCtx.dropLast(deleteLen)
    }
    lastVoiceCommittedExact = ""
    if (isVoiceControllerInitialized) {
        voiceController.clearLastCommittedUtterance()
    }
    updateAutoShiftState()
    return true
}

internal fun NeximeInputMethodService.updateVoiceEditorComposing(partial: String) {
    val ic = currentInputConnection
    if (partial.isEmpty()) {
        val previous = voiceEditorComposing
        voiceEditorComposing = null
        if (ic != null && previous?.first === ic) {
            runCatching {
                ic.beginBatchEdit()
                try {
                    markOwnEditorMutation()
                    ic.setComposingText("", 1)
                    ic.finishComposingText()
                } finally {
                    ic.endBatchEdit()
                }
            }
        }
    } else if (ic != null && !inlineTranslateActive && !isPrivacyHardened) {
        markOwnEditorMutation()
        if (runCatching { ic.setComposingText(partial, 1) }.getOrDefault(false)) {
            voiceEditorComposing = ic to partial
        }
    }
}

internal fun NeximeInputMethodService.commitVoiceTranscript(transcript: String, languageTag: String) {
    if (transcript.isEmpty()) return
    if (spaceVoiceSession == SpaceVoiceSession.HELD) {
        pendingHoldTranscript = transcript to languageTag
        return
    }
    val ic = currentInputConnection
    val capturingTranslation = isInlineTranslateCapturing()
    if (ic == null && !capturingTranslation) {
        // System speech trampoline (VoiceSystemRecognizerActivity) may deliver onActivityResult
        // milliseconds before the underlying EditText finishes onStartInput reconnection.
        pendingDeferredVoiceTranscript = transcript to languageTag
        pendingDeferredVoiceAtMs = SystemClock.elapsedRealtime()
        return
    }
    dismissNextWordPredictions()
    clearUndoChip()
    if (rawInput.isNotEmpty()) {
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
    }
    val partial = voiceEditorComposing?.second.orEmpty()
    val before = if (isPrivacyHardened) {
        null
    } else {
        runCatching {
            ic?.getTextBeforeCursor(partial.length + 4, 0)?.toString()?.removeSuffix(partial)?.takeLast(4)
        }.getOrNull()
    }
    val normTranscript = if (
        !languageTag.startsWith("ja", ignoreCase = true) &&
        !languageTag.startsWith("ko", ignoreCase = true) &&
        !languageTag.startsWith("en", ignoreCase = true) &&
        containsCjkIdeograph(transcript)
    ) {
        ChineseScriptConverter.normalizeText(transcript, traditionalChinese)
    } else {
        transcript
    }
    val toCommit = VoiceInputLogic.prepareCommitText(normTranscript, before, languageTag)
    if (toCommit.isEmpty()) {
        updateVoiceEditorComposing("")
        return
    }
    lastCommittedChineseWord = ""
    lastEnglishWord = ""
    lastCommitWasAutoSpace = false
    if (capturingTranslation) {
        updateVoiceEditorComposing("")
        appendToInlineTranslateSource(toCommit)
        lastVoiceCommittedExact = ""
    } else {
        checkNotNull(ic)
        markOwnEditorMutation()
        val committed = runCatching { ic.commitText(toCommit, 1) }.getOrDefault(false)
        voiceEditorComposing = null
        if (!committed) {
            if (isVoiceControllerInitialized) {
                voiceController.emitState(voiceState.copy(
                    status = VoiceStatus.ERROR,
                    partialText = toCommit,
                    lastCommittedText = lastVoiceCommittedExact,
                    lastCommittedUtterance = lastVoiceCommittedExact,
                    errorHint = getString(R.string.service_voice_editor_rejected)
                ))
            }
            return
        }
        appendCommittedContext(toCommit)
        lastVoiceCommittedExact = toCommit
        if (isVoiceControllerInitialized) {
            voiceController.recordCommittedUtterance(toCommit)
        }
        if (overlayPanel == NeximeOverlayPanel.NONE && canUseLlmNextWord()) {
            val ctx = resolveEffectiveContext()
            if (ctx.trim().length >= 2) {
                val nwGen = nextWordGenCounter.incrementAndGet()
                scheduleLlmNextWordSuggestions(nwGen = nwGen, surroundingContext = ctx, isEnglish = englishMode)
            }
        }
    }
    updateAutoShiftState()
}

internal fun NeximeInputMethodService.replaceLastVoiceTranscript(previous: String, replacement: String) {
    val ic = currentInputConnection ?: return
    if (replacement.isEmpty()) return
    val exactOld = lastVoiceCommittedExact
    if (exactOld.isEmpty() && previous.isEmpty()) return
    val queryLen = maxOf(exactOld.length, previous.length) + 12
    val before = runCatching {
        ic.getTextBeforeCursor(queryLen, 0)?.toString()
    }.getOrNull() ?: return
    val matchedOld = when {
        exactOld.isNotEmpty() && before.endsWith(exactOld) -> exactOld
        previous.isNotEmpty() && before.endsWith(previous) -> previous
        else -> return
    }
    val textBeforeUtterance = before.dropLast(matchedOld.length)
    val tagLower = voiceState.languageTag.lowercase(Locale.ROOT)
    val normReplacement = if (
        !tagLower.startsWith("ja") &&
        !tagLower.startsWith("ko") &&
        !tagLower.startsWith("en") &&
        containsCjkIdeograph(replacement)
    ) {
        ChineseScriptConverter.normalizeText(replacement, traditionalChinese)
    } else {
        replacement
    }
    val formattedReplacement = VoiceInputLogic.prepareCommitText(
        transcript = normReplacement,
        textBeforeCursor = textBeforeUtterance,
        languageTag = voiceState.languageTag
    )
    if (formattedReplacement.isEmpty()) return
    markOwnEditorMutation()
    runCatching {
        ic.beginBatchEdit()
        try {
            ic.deleteSurroundingText(matchedOld.length, 0)
            ic.commitText(formattedReplacement, 1)
        } finally {
            runCatching { ic.endBatchEdit() }
        }
    }
    if (rollingCtx.endsWith(matchedOld)) {
        rollingCtx = rollingCtx.dropLast(matchedOld.length)
    }
    lastVoiceCommittedExact = formattedReplacement
    if (isVoiceControllerInitialized) {
        voiceController.recordCommittedUtterance(formattedReplacement)
    }
    appendCommittedContext(formattedReplacement)
    updateAutoShiftState()
}

internal fun NeximeInputMethodService.isVoiceLifecycleProtected(): Boolean {
    val now = SystemClock.elapsedRealtime()
    if (
        pendingVoiceResumeUntilMs > now ||
        voiceAutoResumedProtectedUntilMs > now ||
        voiceSystemPromptProtectedUntilMs > now
    ) {
        return true
    }
    return isVoiceControllerInitialized &&
        (voiceController.isAwaitingPermission() || voiceController.isAwaitingSystemPrompt())
}

internal fun NeximeInputMethodService.tryResumePendingVoiceSession() {
    if (!isVoiceControllerInitialized) return
    val now = SystemClock.elapsedRealtime()
    if (
        pendingVoiceResumeUntilMs > now &&
        VoicePermissionActivity.hasAudioPermission(this) &&
        !isPrivacyHardened
    ) {
        pendingVoiceResumeUntilMs = 0L
        // Guard against the immediately-following onStartInputView -> applyEditorInfoState call
        // in Android InputMethodService.showWindowInner(), which runs milliseconds after onWindowShown()!
        voiceAutoResumedProtectedUntilMs = now + 2_000L
        overlayPanel = NeximeOverlayPanel.VOICE
        if (isPrefsInitialized) {
            reloadPreferences(prefs)
        }
        voiceController.setContinuousMode(voiceContinuousMode)
        voiceController.updateAsrConfig(voiceAsrConfig)
        voiceController.updateFallbackAsrConfig(voiceFallbackAsrConfig)
        voiceController.updateConfiguration(
            voiceLangMode = voiceLanguageMode,
            preferOnDevice = voicePreferOnDevice,
            englishMode = englishMode
        )
        if (!voiceController.isActive()) {
            voiceController.startListening {
                (isInputViewShown || isVoiceLifecycleProtected()) && !isPrivacyHardened
            }
        }
    }
}

internal fun NeximeInputMethodService.flushPendingDeferredVoiceTranscriptIfReady() {
    val deferred = pendingDeferredVoiceTranscript ?: return
    val ageMs = SystemClock.elapsedRealtime() - pendingDeferredVoiceAtMs
    if (ageMs > 8_000L || isPrivacyHardened) {
        pendingDeferredVoiceTranscript = null
        pendingDeferredVoiceAtMs = 0L
        return
    }
    if (currentInputConnection != null) {
        pendingDeferredVoiceTranscript = null
        pendingDeferredVoiceAtMs = 0L
        voiceSystemPromptProtectedUntilMs = 0L
        commitVoiceTranscript(deferred.first, deferred.second)
    }
}

internal fun NeximeInputMethodService.currentOverlayPanelForTest(): NeximeOverlayPanel = overlayPanel

internal fun NeximeInputMethodService.markPendingVoiceResumeForTest(durationMs: Long) {
    pendingVoiceResumeUntilMs = SystemClock.elapsedRealtime() + durationMs
}

internal fun NeximeInputMethodService.commitVoiceTranscriptForTest(transcript: String, languageTag: String) {
    commitVoiceTranscript(transcript, languageTag)
}

internal fun NeximeInputMethodService.deriveFallbackAsrConfigFromLlm(
    llmBaseUrl: String,
    llmApiKey: String
): VoiceAsrConfig? {
    val key = llmApiKey.trim()
    val url = llmBaseUrl.trim()
    if (key.isEmpty() || url.isEmpty()) return null
    val lowerUrl = url.lowercase(Locale.ROOT)
    if (isKnownTextOnlyLlmHost(lowerUrl)) return null
    return when {
        lowerUrl.contains("siliconflow") -> VoiceAsrConfig(
            backendMode = VoiceAsrConfig.BACKEND_API,
            apiFormat = VoiceAsrConfig.FORMAT_WHISPER,
            baseUrl = url,
            apiKey = key,
            model = VoiceAsrConfig.DEFAULT_MODEL
        )
        lowerUrl.contains("groq.com") -> VoiceAsrConfig(
            backendMode = VoiceAsrConfig.BACKEND_API,
            apiFormat = VoiceAsrConfig.FORMAT_WHISPER,
            baseUrl = url,
            apiKey = key,
            model = "whisper-large-v3-turbo"
        )
        lowerUrl.contains("openai.com") -> VoiceAsrConfig(
            backendMode = VoiceAsrConfig.BACKEND_API,
            apiFormat = VoiceAsrConfig.FORMAT_WHISPER,
            baseUrl = url,
            apiKey = key,
            model = "whisper-1"
        )
        lowerUrl.contains("generativelanguage.googleapis.com") -> VoiceAsrConfig(
            backendMode = VoiceAsrConfig.BACKEND_API,
            apiFormat = VoiceAsrConfig.FORMAT_CHAT_AUDIO,
            baseUrl = url,
            apiKey = key,
            model = "gemini-2.0-flash"
        )
        else -> null
    }?.takeIf { it.isConfigured() }
}

internal enum class SpaceVoiceSession { NONE, HELD, FINISHING }

internal fun NeximeInputMethodService.updateSpaceVoiceSession(status: VoiceStatus) {
    if (spaceVoiceSession == SpaceVoiceSession.NONE) return
    if (status == VoiceStatus.REQUESTING_PERMISSION && spaceVoiceSession == SpaceVoiceSession.HELD) {
        return
    }
    if (status == VoiceStatus.REQUESTING_PERMISSION ||
        (spaceVoiceSession == SpaceVoiceSession.FINISHING &&
            (status == VoiceStatus.ERROR || status == VoiceStatus.UNAVAILABLE))
    ) {
        spaceVoiceSession = SpaceVoiceSession.NONE
        if (!isPrivacyHardened) overlayPanel = NeximeOverlayPanel.VOICE
    } else if (spaceVoiceSession == SpaceVoiceSession.FINISHING && status == VoiceStatus.IDLE) {
        spaceVoiceSession = SpaceVoiceSession.NONE
    }
}

internal fun NeximeInputMethodService.handleCallbackOnSpaceVoiceHoldStart(): Boolean {
    if (BuildConfig.OFFLINE) return false
    if (!isVoiceControllerInitialized || voiceController.isActive() || voiceController.isAwaitingPermission()) return false
    if (isPrivacyHardened) {
        Toast.makeText(
            selfService,
            getString(R.string.service_private_voice_disabled),
            Toast.LENGTH_SHORT
        ).show()
        return false
    }
    if (isPrefsInitialized) {
        reloadPreferences(prefs)
    }
    forgetConfirmWord = null
    clearUndoChip()
    dismissNextWordPredictions()
    if (rawInput.isNotEmpty()) {
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
    }
    pendingHoldTranscript = null
    spaceVoiceSession = SpaceVoiceSession.HELD
    voiceController.setHoldToTalkActive(true)
    voiceController.startListening(isImeVisible = { isInputViewShown && !isPrivacyHardened })
    return true
}

internal fun NeximeInputMethodService.handleCallbackOnSpaceVoiceHoldStop(cancelled: Boolean) {
    if (!isVoiceControllerInitialized) return
    if (voiceController.isAwaitingPermission()) {
        pendingHoldTranscript = null
        spaceVoiceSession = SpaceVoiceSession.NONE
        voiceController.setHoldToTalkActive(false)
        voiceController.cancelAndReset(resetLanguageOverride = false)
        if (!isPrivacyHardened) overlayPanel = NeximeOverlayPanel.VOICE
        return
    }
    if (spaceVoiceSession != SpaceVoiceSession.HELD) return
    if (voiceController.isAwaitingSystemPrompt()) {
        spaceVoiceSession = SpaceVoiceSession.NONE
        voiceController.setHoldToTalkActive(false)
        if (cancelled) {
            pendingHoldTranscript = null
            voiceController.cancelAndReset(resetLanguageOverride = false)
        }
        return
    }
    if (cancelled) {
        pendingHoldTranscript = null
        spaceVoiceSession = SpaceVoiceSession.NONE
        voiceController.setHoldToTalkActive(false)
        voiceController.cancelAndReset(resetLanguageOverride = false)
    } else {
        spaceVoiceSession = SpaceVoiceSession.FINISHING
        voiceController.setHoldToTalkActive(false)
        val deferred = pendingHoldTranscript
        pendingHoldTranscript = null
        if (deferred != null) {
            commitVoiceTranscript(deferred.first, deferred.second)
        }
        voiceController.stopListening()
        updateSpaceVoiceSession(voiceState.status)
    }
}

internal fun NeximeInputMethodService.handleCallbackOnVoiceMicTap() {
    if (BuildConfig.OFFLINE) return
    if (!isVoiceControllerInitialized) return
    if (isPrivacyHardened) {
        Toast.makeText(
            selfService,
            getString(R.string.service_private_voice_disabled),
            Toast.LENGTH_SHORT
        ).show()
        return
    }
    if (overlayPanel == NeximeOverlayPanel.VOICE) {
        pendingVoiceResumeUntilMs = 0L
        voiceAutoResumedProtectedUntilMs = 0L
        voiceSystemPromptProtectedUntilMs = 0L
        voiceController.clearRetryableAudio()
        voiceController.cancelAndReset(resetLanguageOverride = true)
        overlayPanel = NeximeOverlayPanel.NONE
        triggerPostVoiceLlmContinuationIfEligible()
        return
    }
    if (isPrefsInitialized) {
        reloadPreferences(prefs)
    }
    forgetConfirmWord = null
    clearUndoChip()
    dismissNextWordPredictions()
    if (rawInput.isNotEmpty()) {
        clearComposeState(finishComposingInEditor = true, preserveEnglishComposingText = true)
    }
    selectionLockActive = false
    moreCandidatesExpanded = false
    singleCharFilter = false
    overlayPanel = NeximeOverlayPanel.VOICE
    voiceController.setContinuousMode(voiceContinuousMode)
    voiceController.updateAsrConfig(voiceAsrConfig)
    voiceController.updateFallbackAsrConfig(voiceFallbackAsrConfig)
    voiceController.updateConfiguration(
        voiceLangMode = voiceLanguageMode,
        preferOnDevice = voicePreferOnDevice,
        englishMode = englishMode
    )
    if (!voiceController.showRetryableStateIfAvailable()) {
        voiceController.startListening { (isInputViewShown || isVoiceLifecycleProtected()) && !isPrivacyHardened }
    }
}

internal fun NeximeInputMethodService.handleCallbackOnVoiceToggleListening() {
    if (isPrivacyHardened || !isVoiceControllerInitialized) return
    if (isPrefsInitialized) {
        reloadPreferences(prefs)
    }
    voiceController.updateAsrConfig(voiceAsrConfig)
    voiceController.updateFallbackAsrConfig(voiceFallbackAsrConfig)
    voiceController.startOrToggleListening { (isInputViewShown || isVoiceLifecycleProtected()) && !isPrivacyHardened }
}

internal fun NeximeInputMethodService.handleCallbackOnVoiceToggleLanguage() {
    if (isPrivacyHardened || !isVoiceControllerInitialized) return
    voiceController.toggleLanguage(restartIfListening = true) { isInputViewShown && !isPrivacyHardened }
}

internal fun NeximeInputMethodService.handleCallbackOnVoiceSelectAlternative(text: String) {
    if (!isVoiceControllerInitialized) return
    voiceController.selectAlternative(text)
}

internal fun NeximeInputMethodService.handleCallbackOnVoiceUndoLastUtterance() {
    undoVoiceLastUtterance()
}

internal fun NeximeInputMethodService.handleCallbackOnVoiceToggleContinuous() {
    val next = !voiceContinuousMode
    voiceContinuousMode = next
    if (isPrefsInitialized) {
        prefs.edit().putBoolean(PREF_VOICE_CONTINUOUS, next).apply()
    }
    if (isVoiceControllerInitialized) {
        voiceController.setContinuousMode(next)
    }
}

internal fun NeximeInputMethodService.handleCallbackOnVoiceClose() {
    pendingVoiceResumeUntilMs = 0L
    if (isVoiceControllerInitialized) {
        voiceController.clearRetryableAudio()
        voiceController.cancelAndReset(resetLanguageOverride = true)
    }
    overlayPanel = NeximeOverlayPanel.NONE
    triggerPostVoiceLlmContinuationIfEligible()
}

internal fun NeximeInputMethodService.handleCallbackOnVoiceOpenSystemSettings() {
    if (isVoiceControllerInitialized) {
        voiceController.cancelAndReset(resetLanguageOverride = false)
    }
    AndroidVoiceInputController.openVoiceInputSettings(selfService)
}

internal fun NeximeInputMethodService.handleCallbackOnVoiceOpenAppPermissionSettings() {
    if (isVoiceControllerInitialized) {
        voiceController.cancelAndReset(resetLanguageOverride = false)
    }
    AndroidVoiceInputController.openAppPermissionSettings(selfService)
}

internal fun NeximeInputMethodService.handleCallbackOnVoiceSwitchSystemVoiceIme() {
    pendingVoiceResumeUntilMs = 0L
    voiceAutoResumedProtectedUntilMs = 0L
    voiceSystemPromptProtectedUntilMs = 0L
    if (isVoiceControllerInitialized) {
        voiceController.cancelAndReset(resetLanguageOverride = true)
    }
    overlayPanel = NeximeOverlayPanel.NONE
    if (!AndroidVoiceInputController.switchToSystemVoiceIme(selfService)) {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.showInputMethodPicker()
    }
}

internal fun NeximeInputMethodService.handleCallbackOnVoiceLaunchSystemRecognizer() {
    if (isPrivacyHardened || !isVoiceControllerInitialized) return
    overlayPanel = NeximeOverlayPanel.VOICE
    voiceController.launchSystemRecognizerDialog {
        (isInputViewShown || isVoiceLifecycleProtected()) && !isPrivacyHardened
    }
}

internal fun NeximeInputMethodService.handleCallbackOnVoiceRetryLastUpload() {
    if (!isPrivacyHardened && isVoiceControllerInitialized) {
        voiceController.retryLastFailedAudio { isInputViewShown }
    }
}
