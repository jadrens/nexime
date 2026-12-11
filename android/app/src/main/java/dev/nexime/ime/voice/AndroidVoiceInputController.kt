package dev.nexime.ime

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.inputmethodservice.InputMethodService
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.inputmethod.InputMethodInfo
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.InputMethodSubtype
import android.widget.Toast
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.mutableFloatStateOf
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Main-thread-marshaled Android [SpeechRecognizer] controller for NexIME:
 * - Supports live streaming partial results (`EXTRA_PARTIAL_RESULTS = true`)
 * - Optional Android 12+ (API 31+) on-device speech recognition with automatic fallback
 *   to standard system [SpeechRecognizer] when unavailable or language pack missing
 * - Graceful degradation on ROMs without any recognition service (1-tap system Voice IME
 *   subtype switch or `Settings.ACTION_VOICE_INPUT_SETTINGS`)
 * - In-place `RECORD_AUDIO` request via translucent [VoicePermissionActivity]
 */
class AndroidVoiceInputController(
    internal val context: Context,
    private val onStateChanged: (VoiceUiState) -> Unit,
    internal val onCommitTranscript: (text: String, languageTag: String) -> Unit,
    private val onReplaceLastCommitted: (previousText: String, replacementText: String) -> Unit,
    private val onPermissionGrantedWhileHidden: () -> Unit = {},
    internal val onSystemPromptStarted: () -> Unit = {},
    internal val onPartialComposingText: ((String) -> Unit)? = null
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    internal val sessionCounter = AtomicLong(0L)
    internal val customAsrEngine = CustomAsrVoiceEngine(context)
    private var exapiEngine: PcmVoiceCapture? = null
    private var retryExapiWithSystem = false

    private var recognizer: SpeechRecognizer? = null
    private var readyWatchdogRunnable: Runnable? = null
    private var processingWatchdogRunnable: Runnable? = null
    internal var holdToTalkActive: Boolean = false
    internal val triedRecognizerKeysInSession = LinkedHashSet<String>()
    internal var awaitingSystemPrompt: Boolean = false
    internal var activeSessionId: Long = 0L
    internal var activeUsingCustomApi: Boolean = false
    internal var fallbackAttemptedInSession: Boolean = false
    internal var receivedSpeechInSession: Boolean = false
    internal var userRequestedStop: Boolean = false
    internal var hasActivePartialComposing: Boolean = false
    private var continuousRestartRunnable: Runnable? = null
    internal var destroyed: Boolean = false
    internal var asrConfig: VoiceAsrConfig = VoiceAsrConfig()
    private var fallbackAsrConfig: VoiceAsrConfig? = null
    internal var contextHintProvider: () -> String = { "" }

    @Volatile
    var continuousMode: Boolean = true
        private set

    /**
     * High-frequency (60Hz) smoothed microphone RMS level `[0f, 1f]` isolated from [VoiceUiState]
     * so waveform drawing never triggers full `NeximeUiState` / `NeximeImeRoot` recompositions.
     */
    @Volatile
    var latestRmsLevel: Float = 0f
        private set

    /**
     * Compose runtime [MutableFloatState] mirror of [latestRmsLevel] for draw-phase-only waveform
     * reads (e.g., `Canvas { val rms = liveRmsState.floatValue }`) with zero recompositions.
     */
    val liveRmsState: MutableFloatState = mutableFloatStateOf(0f)

    internal var voiceLangMode: String = VoiceInputLogic.VOICE_LANG_MODE_AUTO
    private var preferOnDevice: Boolean = false
    private var currentEnglishMode: Boolean = false
    internal var manualLanguageOverride: String? = null

    @Volatile
    internal var currentState: VoiceUiState = VoiceUiState(
        hasPermission = VoicePermissionActivity.hasAudioPermission(context),
        hasVoiceImeFallback = findVoiceImeSubtype(context) != null,
        hasActivityRecognizerFallback = VoiceSystemRecognizerActivity.isActivityRecognizerAvailable(context),
        continuousMode = continuousMode
    )

    val state: VoiceUiState
        get() = currentState

    fun isAwaitingPermission(): Boolean =
        currentState.status == VoiceStatus.REQUESTING_PERMISSION

    fun isAwaitingSystemPrompt(): Boolean =
        awaitingSystemPrompt

    fun setHoldToTalkActive(active: Boolean) {
        runOnMain {
            if (destroyed) return@runOnMain
            holdToTalkActive = active
        }
    }

    fun isActive(): Boolean =
        currentState.status == VoiceStatus.LISTENING ||
            currentState.status == VoiceStatus.PROCESSING ||
            awaitingSystemPrompt ||
            continuousRestartRunnable != null

    fun setContinuousMode(enabled: Boolean) {
        continuousMode = enabled
        runOnMain {
            if (destroyed) return@runOnMain
            if (!enabled) {
                cancelPendingContinuousRestart()
            }
            if (currentState.continuousMode != enabled) {
                emitState(currentState.copy(continuousMode = enabled))
            }
        }
    }

    fun updateAsrConfig(config: VoiceAsrConfig) {
        runOnMain {
            if (destroyed) return@runOnMain
            asrConfig = config
        }
    }

    fun updateFallbackAsrConfig(config: VoiceAsrConfig?) {
        runOnMain {
            if (destroyed) return@runOnMain
            fallbackAsrConfig = config
        }
    }

    fun setContextHintProvider(provider: () -> String) {
        contextHintProvider = provider
    }

    fun updateConfiguration(
        voiceLangMode: String,
        preferOnDevice: Boolean,
        englishMode: Boolean
    ) {
        runOnMain {
            if (destroyed) return@runOnMain
            this.voiceLangMode = VoiceInputLogic.normalizeLanguageModePref(voiceLangMode)
            this.preferOnDevice = preferOnDevice
            this.currentEnglishMode = englishMode
            val resolvedLang = VoiceInputLogic.resolveLanguageTag(
                voiceLangMode = this.voiceLangMode,
                englishMode = this.currentEnglishMode,
                manualOverrideTag = this.manualLanguageOverride
            )
            if (resolvedLang != currentState.languageTag) {
                emitState(currentState.copy(languageTag = resolvedLang))
            }
        }
    }

    fun refreshCapabilities() {
        runOnMain {
            if (destroyed) return@runOnMain
            val perm = VoicePermissionActivity.hasAudioPermission(context)
            val hasFallback = findVoiceImeSubtype(context) != null
            val hasActivityFallback = VoiceSystemRecognizerActivity.isActivityRecognizerAvailable(context)
            val resolvedLang = VoiceInputLogic.resolveLanguageTag(
                voiceLangMode = voiceLangMode,
                englishMode = currentEnglishMode,
                manualOverrideTag = manualLanguageOverride
            )
            emitState(
                currentState.copy(
                    hasPermission = perm,
                    permissionPermanentlyDenied = if (perm) false else currentState.permissionPermanentlyDenied,
                    hasVoiceImeFallback = hasFallback,
                    hasActivityRecognizerFallback = hasActivityFallback,
                    languageTag = resolvedLang,
                    continuousMode = continuousMode
                )
            )
        }
    }

    fun startOrToggleListening(isImeVisible: () -> Boolean = { true }) {
        runOnMain {
            if (destroyed) return@runOnMain
            if (continuousRestartRunnable != null || awaitingSystemPrompt) {
                cancelAndReset(resetLanguageOverride = false)
                return@runOnMain
            }
            when (currentState.status) {
                VoiceStatus.LISTENING -> stopListening()
                VoiceStatus.PROCESSING -> cancelAndReset(resetLanguageOverride = false)
                VoiceStatus.REQUESTING_PERMISSION -> Unit
                VoiceStatus.IDLE, VoiceStatus.ERROR, VoiceStatus.UNAVAILABLE -> {
                    customAsrEngine.clearRetryableAudio()
                    triedRecognizerKeysInSession.clear()
                    startListeningInternal(forceStandard = false, isImeVisible = isImeVisible)
                }
            }
        }
    }

    fun startListening(isImeVisible: () -> Boolean = { true }) {
        runOnMain {
            if (destroyed) return@runOnMain
            if (currentState.status == VoiceStatus.PROCESSING && exapiEngine != null) {
                cancelAndReset()
            }
            triedRecognizerKeysInSession.clear()
            startListeningInternal(forceStandard = false, isImeVisible = isImeVisible)
        }
    }

    fun launchSystemRecognizerDialog(isImeVisible: () -> Boolean = { true }) {
        runOnMain {
            if (destroyed) return@runOnMain
            cancelPendingContinuousRestart()
            cancelReadyWatchdog()
            clearPartialComposingIfNeeded()
            cancelExapi()
            customAsrEngine.cancel()
            destroyRecognizerLocked()
            val resolvedLang = VoiceInputLogic.resolveLanguageTag(
                voiceLangMode = voiceLangMode,
                englishMode = currentEnglishMode,
                manualOverrideTag = manualLanguageOverride
            )
            val hasFallback = findVoiceImeSubtype(context) != null
            launchSystemActivityRecognizer(
                resolvedLang = resolvedLang,
                hasFallback = hasFallback,
                isImeVisible = isImeVisible
            )
        }
    }

    fun stopListening() {
        runOnMain {
            if (destroyed) return@runOnMain
            userRequestedStop = true
            cancelPendingContinuousRestart()
            cancelReadyWatchdog()
            if (currentState.status == VoiceStatus.PROCESSING) {
                scheduleProcessingWatchdog()
                return@runOnMain
            }
            exapiEngine?.let { engine ->
                if (currentState.status == VoiceStatus.LISTENING) {
                    emitState(currentState.copy(status = VoiceStatus.PROCESSING, statusDetail = context.getString(R.string.service_recognizing_cancel)))
                    scheduleProcessingWatchdog()
                    engine.stop()
                }
                return@runOnMain
            }
            if (currentState.status == VoiceStatus.ERROR && currentState.bufferedVoiceRetry) return@runOnMain
            if (activeUsingCustomApi && currentState.status == VoiceStatus.LISTENING) {
                emitState(
                    currentState.copy(
                        status = VoiceStatus.PROCESSING,
                        rmsLevel = 0f,
                        statusDetail = context.getString(R.string.service_api_recognizing_cancel)
                    )
                )
                scheduleProcessingWatchdog()
                customAsrEngine.stopRecordingAndTranscribe()
                return@runOnMain
            }
            val rec = recognizer
            if (rec != null && currentState.status == VoiceStatus.LISTENING) {
                // Keep partial composing text intact until onResults / onError / cancelAndReset cleanly finalizes it.
                emitState(
                    currentState.copy(
                        status = VoiceStatus.PROCESSING,
                        rmsLevel = 0f,
                        statusDetail = context.getString(R.string.service_recognizing_cancel)
                    )
                )
                scheduleProcessingWatchdog()
                runCatching { rec.stopListening() }.onFailure {
                    cancelAndReset(resetLanguageOverride = false)
                }
            } else if (currentState.status != VoiceStatus.ERROR && currentState.status != VoiceStatus.UNAVAILABLE) {
                cancelAndReset(resetLanguageOverride = false)
            }
        }
    }

    fun hasRetryableAudio(): Boolean = customAsrEngine.hasRetryableAudio()

    fun clearRetryableAudio() {
        customAsrEngine.clearRetryableAudio()
    }

    fun showRetryableStateIfAvailable(): Boolean {
        if (destroyed || !customAsrEngine.hasRetryableAudio()) return false
        runOnMain {
            if (destroyed || !customAsrEngine.hasRetryableAudio()) return@runOnMain
            cancelPendingContinuousRestart()
            clearPartialComposingIfNeeded()
            val resolvedLang = VoiceInputLogic.resolveLanguageTag(
                voiceLangMode = voiceLangMode,
                englishMode = currentEnglishMode,
                manualOverrideTag = manualLanguageOverride
            )
            emitState(
                currentState.copy(
                    status = VoiceStatus.ERROR,
                    rmsLevel = 0f,
                    partialText = "",
                    languageTag = resolvedLang,
                    errorHint = context.getString(R.string.service_recording_pending),
                    isOnDevice = false,
                    isCustomApi = true,
                    hasPermission = VoicePermissionActivity.hasAudioPermission(context),
                    statusDetail = "",
                    canRetryUpload = true
                )
            )
        }
        return true
    }

    /**
     * Re-uploads the last failed WAV clip using the latest [asrConfig] without making the user speak again.
     */
    fun retryLastFailedAudio(isImeVisible: () -> Boolean = { true }) {
        runOnMain {
            if (destroyed || !customAsrEngine.hasRetryableAudio()) return@runOnMain
            cancelPendingContinuousRestart()
            clearPartialComposingIfNeeded()
            destroyRecognizerLocked()
            userRequestedStop = false

            val resolvedLang = VoiceInputLogic.resolveLanguageTag(
                voiceLangMode = voiceLangMode,
                englishMode = currentEnglishMode,
                manualOverrideTag = manualLanguageOverride
            )
            val apiLang = if (
                manualLanguageOverride == null &&
                voiceLangMode == VoiceInputLogic.VOICE_LANG_MODE_AUTO
            ) {
                "auto"
            } else {
                resolvedLang
            }
            val configSnapshot = asrConfig
            val ctxHint = runCatching { contextHintProvider() }.getOrDefault("")
            val sessionId = sessionCounter.incrementAndGet()
            activeSessionId = sessionId
            activeUsingCustomApi = true

            emitState(
                currentState.copy(
                    status = VoiceStatus.PROCESSING,
                    rmsLevel = 0f,
                    partialText = "",
                    languageTag = resolvedLang,
                    errorHint = null,
                    isOnDevice = false,
                    isCustomApi = true,
                    statusDetail = context.getString(R.string.service_api_recognizing_cancel),
                    canRetryUpload = false
                )
            )

            customAsrEngine.retryLastTranscriptionAsync(
                config = configSnapshot,
                languageTag = apiLang,
                contextHint = ctxHint,
                onComplete = { result ->
                    runOnMain {
                        if (destroyed || sessionId != activeSessionId) return@runOnMain
                        activeSessionId = 0L
                        activeUsingCustomApi = false
                        val commitPreview = VoiceInputLogic.prepareCommitText(result.text, "", resolvedLang)
                        if (result.ok && commitPreview.isNotEmpty()) {
                            emitState(
                                currentState.copy(
                                    status = VoiceStatus.IDLE,
                                    rmsLevel = 0f,
                                    partialText = "",
                                    lastCommittedText = commitPreview,
                                    lastCommittedUtterance = commitPreview,
                                    alternatives = emptyList(),
                                    errorHint = null,
                                    isOnDevice = false,
                                    isCustomApi = true,
                                    statusDetail = "",
                                    canRetryUpload = false
                                )
                            )
                            onCommitTranscript(result.text, resolvedLang)
                            scheduleContinuousRestartIfEligible(isImeVisible)
                        } else {
                            cancelPendingContinuousRestart()
                            emitState(
                                currentState.copy(
                                    status = VoiceStatus.ERROR,
                                    rmsLevel = 0f,
                                    partialText = "",
                                    errorHint = result.localizedError(context) ?: context.getString(R.string.service_retry_voice_failed),
                                    isOnDevice = false,
                                    isCustomApi = true,
                                    statusDetail = "",
                                    canRetryUpload = customAsrEngine.hasRetryableAudio()
                                )
                            )
                        }
                    }
                }
            )
        }
    }

    fun toggleLanguage(restartIfListening: Boolean = true, isImeVisible: () -> Boolean = { true }) {
        runOnMain {
            if (destroyed) return@runOnMain
            val nextTag = VoiceInputLogic.toggleLanguageTag(currentState.languageTag)
            manualLanguageOverride = nextTag
            val wasListening = currentState.status == VoiceStatus.LISTENING ||
                currentState.status == VoiceStatus.PROCESSING ||
                continuousRestartRunnable != null
            cancelPendingContinuousRestart()
            clearPartialComposingIfNeeded()
            if (wasListening) {
                cancelExapi()
                activeUsingCustomApi = false
                customAsrEngine.cancel()
                destroyRecognizerLocked()
                emitState(
                    currentState.copy(
                        languageTag = nextTag,
                        status = VoiceStatus.IDLE,
                        rmsLevel = 0f,
                        partialText = "",
                        errorHint = null
                    )
                )
                if (restartIfListening) {
                    startListeningInternal(forceStandard = false, isImeVisible = isImeVisible)
                }
            } else {
                emitState(
                    currentState.copy(
                        languageTag = nextTag,
                        errorHint = null
                    )
                )
            }
        }
    }

    fun selectAlternative(alternative: String) {
        runOnMain {
            if (destroyed || alternative.isBlank()) return@runOnMain
            val previous = currentState.lastCommittedText
            if (previous.isEmpty() || previous == alternative) return@runOnMain
            val updatedAlts = buildList {
                add(previous)
                currentState.alternatives.forEach { if (it != alternative && it != previous) add(it) }
            }.take(3)
            emitState(
                currentState.copy(
                    lastCommittedText = alternative,
                    lastCommittedUtterance = alternative,
                    alternatives = updatedAlts
                )
            )
            onReplaceLastCommitted(previous, alternative)
        }
    }

    /**
     * Records the exact text committed into the editor for the latest voice utterance (e.g.,
     * including any auto-inserted leading space) so 1-tap / Backspace undo can revert it cleanly.
     */
    fun recordCommittedUtterance(committedText: String) {
        runOnMain {
            if (destroyed) return@runOnMain
            if (currentState.lastCommittedUtterance != committedText) {
                emitState(currentState.copy(lastCommittedUtterance = committedText))
            }
        }
    }

    /**
     * Clears the last-utterance undo metadata (call when the user resumes manual typing or
     * after completing an undo).
     */
    fun clearLastCommittedUtterance() {
        runOnMain {
            if (destroyed) return@runOnMain
            if (currentState.lastCommittedUtterance.isNotEmpty()) {
                emitState(currentState.copy(lastCommittedUtterance = ""))
            }
        }
    }

    fun clearCommittedHistory() {
        runOnMain {
            if (destroyed) return@runOnMain
            if (
                currentState.lastCommittedText.isNotEmpty() ||
                currentState.lastCommittedUtterance.isNotEmpty() ||
                currentState.alternatives.isNotEmpty()
            ) {
                emitState(
                    currentState.copy(
                        lastCommittedText = "",
                        lastCommittedUtterance = "",
                        alternatives = emptyList()
                    )
                )
            }
        }
    }

    fun cancelAndReset(resetLanguageOverride: Boolean = false) {
        runOnMain {
            userRequestedStop = true
            holdToTalkActive = false
            cancelPendingContinuousRestart()
            clearPartialComposingIfNeeded()
            sessionCounter.incrementAndGet()
            activeSessionId = 0L
            activeUsingCustomApi = false
            awaitingSystemPrompt = false
            triedRecognizerKeysInSession.clear()
            fallbackAttemptedInSession = false
            receivedSpeechInSession = false
            cancelReadyWatchdog()
            cancelProcessingWatchdog()
            cancelExapi()
            if (resetLanguageOverride) retryExapiWithSystem = false
            customAsrEngine.cancel()
            VoiceSystemRecognizerActivity.clearPendingCallback()
            destroyRecognizerLocked()
            if (resetLanguageOverride) {
                manualLanguageOverride = null
            }
            val resolvedLang = VoiceInputLogic.resolveLanguageTag(
                voiceLangMode = voiceLangMode,
                englishMode = currentEnglishMode,
                manualOverrideTag = manualLanguageOverride
            )
            emitState(
                VoiceUiState(
                    status = VoiceStatus.IDLE,
                    rmsLevel = 0f,
                    partialText = "",
                    lastCommittedText = if (resetLanguageOverride) "" else currentState.lastCommittedText,
                    lastCommittedUtterance = if (resetLanguageOverride) "" else currentState.lastCommittedUtterance,
                    alternatives = if (resetLanguageOverride) emptyList() else currentState.alternatives,
                    languageTag = resolvedLang,
                    errorHint = null,
                    isOnDevice = false,
                    isCustomApi = false,
                    hasPermission = VoicePermissionActivity.hasAudioPermission(context),
                    permissionPermanentlyDenied = currentState.permissionPermanentlyDenied,
                    hasVoiceImeFallback = findVoiceImeSubtype(context) != null,
                    hasActivityRecognizerFallback = VoiceSystemRecognizerActivity.isActivityRecognizerAvailable(context),
                    continuousMode = continuousMode,
                    statusDetail = "",
                    canRetryUpload = customAsrEngine.hasRetryableAudio()
                )
            )
        }
    }

    fun destroy() {
        destroyed = true
        userRequestedStop = true
        awaitingSystemPrompt = false
        customAsrEngine.cancel()
        VoicePermissionActivity.clearPendingCallback()
        VoiceSystemRecognizerActivity.clearPendingCallback()
        runOnMain {
            cancelExapi()
            cancelPendingContinuousRestart()
            cancelReadyWatchdog()
            cancelProcessingWatchdog()
            clearPartialComposingIfNeeded()
            updateLiveRms(0f)
            sessionCounter.incrementAndGet()
            activeSessionId = 0L
            activeUsingCustomApi = false
            triedRecognizerKeysInSession.clear()
            destroyRecognizerLocked()
        }
    }

    internal fun clearPartialComposingIfNeeded() {
        if (hasActivePartialComposing) {
            hasActivePartialComposing = false
            onPartialComposingText?.invoke("")
        }
    }

    internal fun commitRecognizedTranscript(text: String, languageTag: String) {
        // InputConnection.commitText replaces the current composing span in one operation.
        hasActivePartialComposing = false
        onCommitTranscript(text, languageTag)
    }

    internal fun cancelPendingContinuousRestart() {
        val pending = continuousRestartRunnable ?: return
        continuousRestartRunnable = null
        mainHandler.removeCallbacks(pending)
    }

    internal fun cancelReadyWatchdog() {
        val pending = readyWatchdogRunnable ?: return
        readyWatchdogRunnable = null
        mainHandler.removeCallbacks(pending)
    }

    internal fun cancelProcessingWatchdog() {
        val pending = processingWatchdogRunnable ?: return
        processingWatchdogRunnable = null
        mainHandler.removeCallbacks(pending)
    }

    internal fun scheduleProcessingWatchdog() {
        cancelProcessingWatchdog()
        val sessionId = activeSessionId
        val runnable = Runnable {
            processingWatchdogRunnable = null
            if (destroyed || sessionId != activeSessionId) return@Runnable
            if (currentState.status != VoiceStatus.PROCESSING) return@Runnable
            cancelAndReset(resetLanguageOverride = false)
        }
        processingWatchdogRunnable = runnable
        mainHandler.postDelayed(runnable, PROCESSING_TIMEOUT_MS)
    }

    private fun scheduleReadyWatchdog(
        sessionId: Long,
        languageTag: String,
        isImeVisible: () -> Boolean
    ) {
        cancelReadyWatchdog()
        val runnable = Runnable {
            readyWatchdogRunnable = null
            if (destroyed || sessionId != activeSessionId) return@Runnable
            if (receivedSpeechInSession) return@Runnable
            clearPartialComposingIfNeeded()
            destroyRecognizerLocked()
            activeSessionId = 0L
            // Dead or GMS-blocked RecognitionService hung without firing onReadyForSpeech — cascade immediately!
            if (
                tryCascadeAfterPreSpeechFailure(
                    resolvedLang = languageTag,
                    lastErrorHint = context.getString(R.string.service_system_voice_timeout),
                    isImeVisible = isImeVisible
                )
            ) {
                return@Runnable
            }
            emitState(
                currentState.copy(
                    status = VoiceStatus.ERROR,
                    rmsLevel = 0f,
                    partialText = "",
                    errorHint = context.getString(R.string.service_system_voice_no_response),
                    hasActivityRecognizerFallback = VoiceSystemRecognizerActivity.isActivityRecognizerAvailable(context)
                )
            )
        }
        readyWatchdogRunnable = runnable
        mainHandler.postDelayed(runnable, READY_FOR_SPEECH_TIMEOUT_MS)
    }

    internal fun scheduleContinuousRestartIfEligible(isImeVisible: () -> Boolean) {
        if (destroyed || userRequestedStop || holdToTalkActive || !continuousMode) return
        if (!isImeVisible()) return
        cancelPendingContinuousRestart()
        val runnable = Runnable {
            continuousRestartRunnable = null
            if (destroyed || userRequestedStop || !continuousMode) return@Runnable
            if (!isImeVisible()) return@Runnable
            if (currentState.status != VoiceStatus.IDLE) return@Runnable
            triedRecognizerKeysInSession.clear()
            startListeningInternal(forceStandard = false, isImeVisible = isImeVisible)
        }
        continuousRestartRunnable = runnable
        mainHandler.postDelayed(runnable, CONTINUOUS_RESTART_DELAY_MS)
    }

    private fun resolveEffectiveFallbackApiConfig(): VoiceAsrConfig? {
        if (asrConfig.normalizedBackendMode() in setOf(VoiceAsrConfig.BACKEND_SYSTEM, VoiceAsrConfig.BACKEND_PROVIDER)) {
            return null
        }
        val primary = asrConfig.takeIf { it.isConfigured() }
        if (primary != null) return primary
        return fallbackAsrConfig?.takeIf { it.isConfigured() }
            ?: if (asrConfig.normalizedBackendMode() == VoiceAsrConfig.BACKEND_EXAPI) {
                VoiceAsrConfig.freeSenseVoiceFallback()
            } else null
    }

    internal fun tryCascadeAfterPreSpeechFailure(
        resolvedLang: String,
        lastErrorHint: String,
        isImeVisible: () -> Boolean
    ): Boolean {
        if (userRequestedStop) return false
        val hasFallback = findVoiceImeSubtype(context) != null
        val allExplicit = findAllUsableRecognitionServiceComponents(context)
        val hasUntriedStandard = isStandardRecognitionAvailable(context) &&
            KEY_DEFAULT_RECOGNIZER !in triedRecognizerKeysInSession
        val hasUntriedExplicit = allExplicit.any {
            it.flattenToShortString() !in triedRecognizerKeysInSession
        }
        if (hasUntriedStandard || hasUntriedExplicit) {
            startListeningInternal(forceStandard = true, isImeVisible = isImeVisible)
            return true
        }

        val apiFallback = resolveEffectiveFallbackApiConfig()
        if (apiFallback != null && KEY_CUSTOM_API !in triedRecognizerKeysInSession) {
            triedRecognizerKeysInSession.add(KEY_CUSTOM_API)
            startCustomApiListening(
                resolvedLang = resolvedLang,
                hasFallback = hasFallback,
                isImeVisible = isImeVisible,
                overrideConfig = apiFallback
            )
            return true
        }

        if (
            VoiceSystemRecognizerActivity.isActivityRecognizerAvailable(context) &&
            KEY_ACTIVITY_RECOGNIZER !in triedRecognizerKeysInSession
        ) {
            triedRecognizerKeysInSession.add(KEY_ACTIVITY_RECOGNIZER)
            if (
                launchSystemActivityRecognizer(
                    resolvedLang = resolvedLang,
                    hasFallback = hasFallback,
                    isImeVisible = isImeVisible
                )
            ) {
                return true
            }
        }
        return false
    }


    private fun startListeningInternal(
        forceStandard: Boolean,
        isImeVisible: () -> Boolean
    ) {
        cancelPendingContinuousRestart()
        cancelReadyWatchdog()
        clearPartialComposingIfNeeded()
        userRequestedStop = false
        if (currentState.bufferedVoiceRetry) {
            emitState(currentState.copy(status = VoiceStatus.IDLE, bufferedVoiceRetry = false, errorHint = null))
        }

        val resolvedLang = VoiceInputLogic.resolveLanguageTag(
            voiceLangMode = voiceLangMode,
            englishMode = currentEnglishMode,
            manualOverrideTag = manualLanguageOverride
        )
        val hasFallback = findVoiceImeSubtype(context) != null
        val hasActivityRecognizer = VoiceSystemRecognizerActivity.isActivityRecognizerAvailable(context)
        val canOnDevice = !forceStandard &&
            preferOnDevice &&
            isOnDeviceRecognitionAvailable(context) &&
            KEY_ON_DEVICE_RECOGNIZER !in triedRecognizerKeysInSession
        val allExplicitComponents = findAllUsableRecognitionServiceComponents(context)
        val untriedExplicitComponent = allExplicitComponents.firstOrNull {
            it.flattenToShortString() !in triedRecognizerKeysInSession
        }
        val canDefaultStandard = isStandardRecognitionAvailable(context) &&
            KEY_DEFAULT_RECOGNIZER !in triedRecognizerKeysInSession
        val canStandard = canDefaultStandard || untriedExplicitComponent != null
        if (!canOnDevice && !canStandard && !hasActivityRecognizer) retryExapiWithSystem = false

        val backendMode = asrConfig.normalizedBackendMode()
        val useExapi = backendMode in setOf(VoiceAsrConfig.BACKEND_EXAPI, VoiceAsrConfig.BACKEND_PROVIDER) && !forceStandard &&
            !retryExapiWithSystem
        val effectiveForcedOrAutoApi = when {
            asrConfig.isConfigured() -> asrConfig
            fallbackAsrConfig?.isConfigured() == true -> fallbackAsrConfig
            (backendMode == VoiceAsrConfig.BACKEND_AUTO || backendMode == VoiceAsrConfig.BACKEND_EXAPI) &&
                !canOnDevice && !canStandard ->
                VoiceAsrConfig.freeSenseVoiceFallback()
            else -> null
        }
        val useCustomApi = !retryExapiWithSystem && when (backendMode) {
            VoiceAsrConfig.BACKEND_API -> true
            VoiceAsrConfig.BACKEND_SYSTEM -> false
            VoiceAsrConfig.BACKEND_EXAPI -> !canStandard && !canOnDevice && effectiveForcedOrAutoApi != null
            VoiceAsrConfig.BACKEND_PROVIDER -> false
            else -> asrConfig.isConfigured() ||
                (!canOnDevice && !canStandard && effectiveForcedOrAutoApi != null)
        }

        if (backendMode == VoiceAsrConfig.BACKEND_API && effectiveForcedOrAutoApi == null) {
            customAsrEngine.cancel()
            destroyRecognizerLocked()
            activeUsingCustomApi = false
            emitState(
                currentState.copy(
                    status = VoiceStatus.UNAVAILABLE,
                    rmsLevel = 0f,
                    partialText = "",
                    languageTag = resolvedLang,
                    errorHint = context.getString(R.string.service_voice_config_required),
                    isOnDevice = false,
                    isCustomApi = false,
                    hasPermission = VoicePermissionActivity.hasAudioPermission(context),
                    hasVoiceImeFallback = hasFallback,
                    hasActivityRecognizerFallback = hasActivityRecognizer,
                    continuousMode = continuousMode
                )
            )
            return
        }

        if (!useExapi && !useCustomApi && !canOnDevice && !canStandard && !hasActivityRecognizer) {
            customAsrEngine.cancel()
            destroyRecognizerLocked()
            activeUsingCustomApi = false
            emitState(
                currentState.copy(
                    status = VoiceStatus.UNAVAILABLE,
                    rmsLevel = 0f,
                    partialText = "",
                    languageTag = resolvedLang,
                    errorHint = context.getString(R.string.service_system_voice_unavailable_config),
                    isOnDevice = false,
                    isCustomApi = false,
                    hasPermission = VoicePermissionActivity.hasAudioPermission(context),
                    hasVoiceImeFallback = hasFallback,
                    hasActivityRecognizerFallback = false,
                    continuousMode = continuousMode
                )
            )
            return
        }

        // If ONLY the exported ACTION_RECOGNIZE_SPEECH Activity exists (no background RecognitionService and no Custom API),
        // launch the system speech dialog directly (it manages its own mic permission or system UI).
        if (!useExapi && !useCustomApi && !canOnDevice && !canStandard && hasActivityRecognizer) {
            triedRecognizerKeysInSession.add(KEY_ACTIVITY_RECOGNIZER)
            if (
                launchSystemActivityRecognizer(
                    resolvedLang = resolvedLang,
                    hasFallback = hasFallback,
                    isImeVisible = isImeVisible
                )
            ) {
                return
            }
        }

        if (!VoicePermissionActivity.hasAudioPermission(context)) {
            customAsrEngine.cancel()
            destroyRecognizerLocked()
            activeUsingCustomApi = false
            emitState(
                currentState.copy(
                    status = VoiceStatus.REQUESTING_PERMISSION,
                    rmsLevel = 0f,
                    partialText = "",
                    languageTag = resolvedLang,
                    errorHint = context.getString(R.string.service_grant_mic),
                    isOnDevice = false,
                    isCustomApi = false,
                    hasPermission = false,
                    hasVoiceImeFallback = hasFallback,
                    hasActivityRecognizerFallback = hasActivityRecognizer,
                    continuousMode = continuousMode
                )
            )
            val permissionSessionId = sessionCounter.incrementAndGet()
            VoicePermissionActivity.requestAudioPermission(context) { granted, permanentlyDenied ->
                if (destroyed || sessionCounter.get() != permissionSessionId ||
                    currentState.status != VoiceStatus.REQUESTING_PERMISSION
                ) return@requestAudioPermission
                if (granted) {
                    emitState(
                        currentState.copy(
                            hasPermission = true,
                            permissionPermanentlyDenied = false,
                            errorHint = null
                        )
                    )
                    val imeIsShown = (context as? NeximeInputMethodService)?.isInputViewShown ?: isImeVisible()
                    if (imeIsShown && isImeVisible()) {
                        startListeningInternal(forceStandard = forceStandard, isImeVisible = isImeVisible)
                    } else {
                        emitState(currentState.copy(status = VoiceStatus.IDLE, errorHint = null))
                        onPermissionGrantedWhileHidden()
                    }
                } else {
                    emitState(
                        currentState.copy(
                            status = VoiceStatus.ERROR,
                            rmsLevel = 0f,
                            partialText = "",
                            hasPermission = false,
                            permissionPermanentlyDenied = permanentlyDenied,
                            errorHint = if (permanentlyDenied) context.getString(R.string.service_grant_mic_settings) else context.getString(R.string.keyboard_microphone_permission_required)
                        )
                    )
                }
            }
            return
        }

        if (useExapi) {
            if (isImeVisible() && (context as? NeximeInputMethodService)?.isUserUnlocked() != false) {
                startExapiListening(resolvedLang, hasFallback, hasActivityRecognizer, isImeVisible)
            }
            return
        }
        retryExapiWithSystem = false
        if (useCustomApi) {
            val chosenCfg = effectiveForcedOrAutoApi ?: asrConfig
            triedRecognizerKeysInSession.add(KEY_CUSTOM_API)
            startCustomApiListening(
                resolvedLang = resolvedLang,
                hasFallback = hasFallback,
                isImeVisible = isImeVisible,
                overrideConfig = chosenCfg
            )
            return
        }

        customAsrEngine.cancel()
        destroyRecognizerLocked()
        activeUsingCustomApi = false
        val sessionId = sessionCounter.incrementAndGet()
        activeSessionId = sessionId
        fallbackAttemptedInSession = forceStandard
        receivedSpeechInSession = false

        var usingOnDevice = false
        val createdRecognizer: SpeechRecognizer? = when {
            canOnDevice -> {
                triedRecognizerKeysInSession.add(KEY_ON_DEVICE_RECOGNIZER)
                createOnDeviceRecognizerCompat(context)?.also { usingOnDevice = true }
                    ?: createNextStandardRecognizer(context, canDefaultStandard, untriedExplicitComponent)
            }
            else -> createNextStandardRecognizer(context, canDefaultStandard, untriedExplicitComponent)
        }

        if (createdRecognizer == null) {
            if (
                tryCascadeAfterPreSpeechFailure(
                    resolvedLang = resolvedLang,
                    lastErrorHint = context.getString(R.string.service_system_voice_init_failed),
                    isImeVisible = isImeVisible
                )
            ) {
                return
            }
            emitState(
                currentState.copy(
                    status = VoiceStatus.UNAVAILABLE,
                    rmsLevel = 0f,
                    partialText = "",
                    languageTag = resolvedLang,
                    errorHint = context.getString(R.string.service_system_voice_init_failed),
                    isOnDevice = false,
                    isCustomApi = false,
                    hasPermission = true,
                    hasVoiceImeFallback = hasFallback,
                    hasActivityRecognizerFallback = hasActivityRecognizer,
                    continuousMode = continuousMode
                )
            )
            return
        }

        recognizer = createdRecognizer
        createdRecognizer.setRecognitionListener(
            createRecognitionListener(
                sessionId = sessionId,
                languageTag = resolvedLang,
                usingOnDevice = usingOnDevice,
                isImeVisible = isImeVisible
            )
        )

        val intent = buildRecognizerIntent(context, resolvedLang)
        emitState(
            currentState.copy(
                status = VoiceStatus.LISTENING,
                rmsLevel = 0.06f,
                partialText = "",
                languageTag = resolvedLang,
                errorHint = null,
                isOnDevice = usingOnDevice,
                isCustomApi = false,
                hasPermission = true,
                permissionPermanentlyDenied = false,
                hasVoiceImeFallback = hasFallback,
                hasActivityRecognizerFallback = hasActivityRecognizer,
                continuousMode = continuousMode,
                statusDetail = ""
            )
        )

        val started = runCatching {
            createdRecognizer.startListening(intent)
            true
        }.getOrDefault(false)

        if (!started) {
            destroyRecognizerLocked()
            activeSessionId = 0L
            if (
                tryCascadeAfterPreSpeechFailure(
                    resolvedLang = resolvedLang,
                    lastErrorHint = context.getString(R.string.service_system_voice_start_failed),
                    isImeVisible = isImeVisible
                )
            ) {
                return
            }
            emitState(
                currentState.copy(
                    status = VoiceStatus.ERROR,
                    rmsLevel = 0f,
                    partialText = "",
                    isOnDevice = false,
                    isCustomApi = false,
                    errorHint = context.getString(R.string.service_system_voice_start_failed_config),
                    hasActivityRecognizerFallback = hasActivityRecognizer
                )
            )
        } else {
            scheduleReadyWatchdog(
                sessionId = sessionId,
                languageTag = resolvedLang,
                isImeVisible = isImeVisible
            )
        }
    }

    internal fun destroyRecognizerLocked() {
        val rec = recognizer ?: return
        recognizer = null
        runCatching { rec.cancel() }
        runCatching { rec.destroy() }
    }

    internal fun updateLiveRms(level: Float) {
        val clamped = if (level.isNaN()) 0f else level.coerceIn(0f, 1f)
        latestRmsLevel = clamped
        liveRmsState.floatValue = clamped
    }

    internal fun emitState(next: VoiceUiState) {
        val prevStatus = currentState.status
        currentState = if (next.status == VoiceStatus.ERROR) next else next.copy(rateLimited = false)
        if (next.status != VoiceStatus.LISTENING) {
            updateLiveRms(0f)
        } else if (prevStatus != VoiceStatus.LISTENING) {
            updateLiveRms(next.rmsLevel)
        }
        onStateChanged(currentState)
    }

    private fun cancelExapi() {
        exapiEngine?.cancel()
        exapiEngine = null
    }

    private fun startExapiListening(
        resolvedLang: String,
        hasFallback: Boolean,
        hasActivityRecognizer: Boolean,
        isImeVisible: () -> Boolean
    ) {
        cancelExapi()
        customAsrEngine.cancel()
        destroyRecognizerLocked()
        activeUsingCustomApi = false
        val id = sessionCounter.incrementAndGet()
        activeSessionId = id
        val store = SpeechProviderStore(context)
        val providerSelected = asrConfig.normalizedBackendMode() == VoiceAsrConfig.BACKEND_PROVIDER
        val savedProvider = store.active()
        val provider = savedProvider.takeIf { providerSelected }
        val providerConfig by lazy {
            savedProvider?.let { selected ->
                runCatching { SpeechProviderConfig(selected, store.load(selected)) }
                    .getOrNull()?.takeIf { it.isConfigured() }
            }
        }
        val providerStream: VoiceStreamFactory = { partial, complete ->
            openProviderSpeechStream(checkNotNull(providerConfig), resolvedLang, partial, complete)
        }
        val key = ExapiVoiceSettings.readKey(context)
        val channel = context.getSharedPreferences(NeximeInputMethodService.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(ExapiVoiceSettings.CHANNEL, "").orEmpty()
        val actualChannel = AtomicReference(channel)
        val label = provider?.let { context.getString(it.settingsLabelRes) } ?: context.getString(R.string.app_name)
        val engine = PcmVoiceCapture(
            openStream = { partial, complete ->
                if (providerSelected) {
                    providerStream(partial, complete)
                } else {
                    ExapiStream(key, channel, partial, complete, onChannel = actualChannel::set)
                }
            },
            allowed = isImeVisible,
            finalTimeoutMs = if (provider == SpeechProvider.GOOGLE) 22_000 else 16_000,
            retry = { first, pcm, transport, allowed ->
                fun retryProvider(): VoiceAsrResult = try {
                    transport.replayProvider(providerStream, pcm, allowed)
                } catch (e: InterruptedException) {
                    throw e
                } catch (_: Exception) {
                    VoiceAsrResult(false)
                }
                fun retryExapi(target: String) =
                    transport.replayExapi(pcm, key, target, allowed, actualChannel::set)
                retryBufferedVoice(
                    initial = first,
                    hasAudio = pcm.isNotEmpty(),
                    usingProvider = providerSelected,
                    allowed = allowed,
                    onRetry = { runOnMain {
                        if (activeSessionId == id && exapiEngine != null && isImeVisible()) {
                            emitState(currentState.copy(status = VoiceStatus.PROCESSING,
                                statusDetail = context.getString(R.string.service_retrying), bufferedVoiceRetry = true))
                        }
                    } },
                    same = { if (providerSelected) retryProvider() else retryExapi(actualChannel.get()) },
                    alternate = { retryExapi(if (providerSelected) channel else alternateExapiChannel(actualChannel.get())) },
                    rateLimitProvider = if (!providerSelected && providerConfig != null) ::retryProvider else null
                )
            },
            onPartial = { text -> runOnMain {
                if (activeSessionId == id && exapiEngine != null && !currentState.bufferedVoiceRetry &&
                    !destroyed && isImeVisible()
                ) {
                    val partial = VoiceInputLogic.sanitizeTranscript(text, resolvedLang)
                    if (partial.isNotEmpty() && partial != currentState.partialText) {
                        emitState(currentState.copy(partialText = partial))
                        hasActivePartialComposing = true
                        onPartialComposingText?.invoke(partial)
                    }
                }
            } },
            onRms = { rms -> runOnMain {
                if (activeSessionId == id && exapiEngine != null && currentState.status == VoiceStatus.LISTENING) {
                    updateLiveRms(rms)
                }
            } },
            onComplete = { result -> runOnMain {
                if (destroyed || activeSessionId != id || exapiEngine == null) return@runOnMain
                exapiEngine = null
                if (!isImeVisible()) {
                    cancelAndReset()
                    return@runOnMain
                }
                val finalText = result.text.takeIf {
                    result.ok && VoiceInputLogic.prepareCommitText(it, "", resolvedLang).isNotEmpty()
                }
                val preview = VoiceInputLogic.prepareCommitText(finalText.orEmpty(), "", resolvedLang)
                val hint = if (result.httpCode == 429) context.getString(R.string.service_provider_voice_rate_limited, label) else context.getString(R.string.service_provider_voice_failed, label)
                if (result.httpCode == 429) Toast.makeText(context, hint, Toast.LENGTH_SHORT).show()
                if (result.ok && preview.isNotBlank()) {
                    emitState(currentState.copy(status = VoiceStatus.IDLE, partialText = "", statusDetail = "",
                        errorHint = null, bufferedVoiceRetry = false, lastCommittedText = preview))
                    commitRecognizedTranscript(result.text, resolvedLang)
                    scheduleContinuousRestartIfEligible(isImeVisible)
                } else {
                    clearPartialComposingIfNeeded()
                    retryExapiWithSystem = true
                    emitState(currentState.copy(
                        status = VoiceStatus.ERROR,
                        partialText = "",
                        statusDetail = "",
                        bufferedVoiceRetry = true,
                        rateLimited = result.httpCode == 429,
                        errorHint = result.localizedError(context) ?: if (result.ok) context.getString(R.string.service_no_speech) else hint
                    ))
                }
            } }
        )
        exapiEngine = engine
        emitState(currentState.copy(
            status = VoiceStatus.LISTENING,
            languageTag = resolvedLang,
            partialText = "",
            errorHint = null,
            isOnDevice = false,
            isCustomApi = true,
            hasPermission = true,
            hasVoiceImeFallback = hasFallback,
            hasActivityRecognizerFallback = hasActivityRecognizer,
            canRetryUpload = false,
            bufferedVoiceRetry = false,
            statusDetail = context.getString(R.string.service_provider_recognizing, label)
        ))
        engine.start()
    }

    internal fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        private const val CONTINUOUS_RESTART_DELAY_MS = 180L
        private const val READY_FOR_SPEECH_TIMEOUT_MS = 4000L
        private const val PROCESSING_TIMEOUT_MS = 12_000L
        private const val KEY_ON_DEVICE_RECOGNIZER = "__ondevice__"
        internal const val KEY_DEFAULT_RECOGNIZER = "__default__"
        private const val KEY_CUSTOM_API = "__custom_api__"
        private const val KEY_ACTIVITY_RECOGNIZER = "__activity__"
        private const val BIND_RECOGNITION_SERVICE_PERMISSION =
            "android.permission.BIND_RECOGNITION_SERVICE"

        fun applySpokenPunctuationAndCasing(
            text: String,
            locale: VoiceLocale,
            textBeforeCursor: String = ""
        ): String = VoiceInputLogic.applySpokenPunctuationAndCasing(text, locale, textBeforeCursor)

        fun isStandardRecognitionAvailable(context: Context): Boolean {
            return runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)
        }

        fun resolveDefaultConfiguredRecognizerComponent(context: Context): ComponentName? {
            return runCatching {
                val raw = Settings.Secure.getString(
                    context.contentResolver,
                    "voice_recognition_service"
                )?.trim().orEmpty()
                if (raw.isEmpty()) null else ComponentName.unflattenFromString(raw)
            }.getOrNull()
        }

        internal fun isUsableRecognitionServiceInfo(exported: Boolean, permission: String?): Boolean {
            if (!exported) return false
            return permission.isNullOrEmpty() || permission == BIND_RECOGNITION_SERVICE_PERMISSION
        }

        /**
         * Scans all installed [RecognitionService] components usable by third-party IMEs, placing
         * offline/domestic speech engines ahead of Google Speech Services so fallback on Chinese ROMs
         * immediately reaches working local/domestic recognizers when GMS is unreachable.
         */
        fun findAllUsableRecognitionServiceComponents(context: Context): List<ComponentName> {
            return runCatching {
                val pm = context.packageManager
                val services = pm.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
                val seen = LinkedHashSet<ComponentName>()
                for (ri in services) {
                    val si = ri.serviceInfo ?: continue
                    if (isUsableRecognitionServiceInfo(si.exported, si.permission)) {
                        seen.add(ComponentName(si.packageName, si.name))
                    }
                }
                seen.sortedBy { comp ->
                    val pkg = comp.packageName.lowercase(Locale.ROOT)
                    if (pkg.contains("google")) 1 else 0
                }
            }.getOrDefault(emptyList())
        }

        fun findExplicitRecognitionServiceComponent(context: Context): ComponentName? {
            return findAllUsableRecognitionServiceComponents(context).firstOrNull()
        }

        fun isOnDeviceRecognitionAvailable(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
            return runCatching {
                SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
            }.getOrDefault(false)
        }

        private fun createOnDeviceRecognizerCompat(context: Context): SpeechRecognizer? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
            return runCatching {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            }.getOrNull()
        }

        private fun buildRecognizerIntent(context: Context, languageTag: String): Intent {
            return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1600L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    putExtra(
                        RecognizerIntent.EXTRA_ENABLE_FORMATTING,
                        RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY
                    )
                }
            }
        }

        fun findVoiceImeSubtype(context: Context): Pair<InputMethodInfo, InputMethodSubtype>? {
            val imm = runCatching {
                context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            }.getOrNull() ?: return null
            val enabledImis = runCatching { imm.enabledInputMethodList }.getOrNull() ?: return null
            for (imi in enabledImis) {
                if (imi.packageName == context.packageName) continue
                val subtypes = runCatching {
                    imm.getEnabledInputMethodSubtypeList(imi, true)
                }.getOrNull().orEmpty()
                for (sub in subtypes) {
                    if (sub.mode.equals("voice", ignoreCase = true)) {
                        return imi to sub
                    }
                }
            }
            return null
        }

        fun switchToSystemVoiceIme(service: InputMethodService): Boolean {
            val match = findVoiceImeSubtype(service) ?: return false
            val (imi, subtype) = match
            return runCatching {
                service.switchInputMethod(imi.id, subtype)
                true
            }.getOrDefault(false)
        }

        fun openVoiceInputSettings(context: Context) {
            val voiceIntent = Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val opened = runCatching {
                context.startActivity(voiceIntent)
                true
            }.getOrDefault(false)
            if (!opened) {
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_SETTINGS).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                }
            }
        }

        fun openAppPermissionSettings(context: Context) {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }
    }
}
