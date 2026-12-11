package dev.nexime.ime

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class VoiceAsrConfig(
    val backendMode: String = BACKEND_AUTO,
    val apiFormat: String = FORMAT_WHISPER,
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = DEFAULT_MODEL,
    val prompt: String = "",
    val language: String = ""
) {
    fun normalizedBackendMode(): String = normalizeBackendMode(backendMode)
    fun normalizedApiFormat(): String = normalizeApiFormat(apiFormat)

    /**
     * Resolves the effective Base URL: if [baseUrl] was left blank (e.g., because the Settings UI
     * showed [DEFAULT_BASE_URL] as placeholder text while the user pasted their API Key), infers
     * the matching provider URL from [apiKey] / [model] whenever [apiKey] is non-blank.
     */
    fun effectiveBaseUrl(): String {
        val explicit = baseUrl.trim()
        if (explicit.isNotEmpty()) return explicit
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) return ""
        return inferProviderBaseUrl(
            apiKey = cleanKey,
            model = model.trim(),
            apiFormat = normalizedApiFormat()
        )
    }

    fun resolvedEndpointUrl(): String? =
        CustomAsrVoiceEngine.normalizeAsrEndpointUrl(effectiveBaseUrl(), normalizedApiFormat())

    fun isConfigured(): Boolean =
        resolvedEndpointUrl() != null && model.trim().isNotEmpty()

    fun shouldUseApi(systemRecognizerAvailable: Boolean): Boolean {
        return when (normalizedBackendMode()) {
            BACKEND_API -> true
            BACKEND_SYSTEM -> false
            else -> isConfigured() || (!systemRecognizerAvailable && isConfigured())
        }
    }

    companion object {
        const val BACKEND_AUTO = "auto"
        const val BACKEND_API = "api"
        const val BACKEND_SYSTEM = "system"
        const val BACKEND_EXAPI = "exapi"
        const val BACKEND_PROVIDER = "provider"

        const val FORMAT_WHISPER = "whisper"
        const val FORMAT_CHAT_AUDIO = "chat_audio"
        const val FORMAT_GRADIO_SENSEVOICE = "gradio_sensevoice"

        const val DEFAULT_BASE_URL = "https://api.siliconflow.cn/v1"
        const val DEFAULT_MODEL = "FunAudioLLM/SenseVoiceSmall"
        const val FREE_SENSEVOICE_BASE_URL = "https://funaudiollm-sensevoice.hf.space"
        const val FREE_SENSEVOICE_MODEL = "SenseVoiceSmall"

        fun freeSenseVoiceFallback(): VoiceAsrConfig = VoiceAsrConfig(
            backendMode = BACKEND_API,
            apiFormat = FORMAT_GRADIO_SENSEVOICE,
            baseUrl = FREE_SENSEVOICE_BASE_URL,
            apiKey = "",
            model = FREE_SENSEVOICE_MODEL
        )

        fun inferProviderBaseUrl(
            apiKey: String,
            model: String,
            apiFormat: String = FORMAT_WHISPER
        ): String {
            val cleanKey = apiKey.trim()
            val lowerModel = model.trim().lowercase(Locale.ROOT)
            val fmt = normalizeApiFormat(apiFormat)
            return when {
                cleanKey.startsWith("gsk_") || lowerModel.contains("whisper-large") ->
                    "https://api.groq.com/openai/v1"
                fmt == FORMAT_CHAT_AUDIO && lowerModel.contains("gemini") ->
                    "https://generativelanguage.googleapis.com/v1beta/openai"
                lowerModel == "whisper-1" || lowerModel.startsWith("gpt-4o") ->
                    "https://api.openai.com/v1"
                else -> DEFAULT_BASE_URL
            }
        }

        fun normalizeBackendMode(raw: String?): String {
            return when (raw?.trim()?.lowercase(Locale.ROOT)) {
                BACKEND_API -> BACKEND_API
                BACKEND_SYSTEM -> BACKEND_SYSTEM
                BACKEND_EXAPI -> BACKEND_EXAPI
                BACKEND_PROVIDER -> BACKEND_PROVIDER
                else -> BACKEND_AUTO
            }
        }

        fun normalizeApiFormat(raw: String?): String {
            return when (raw?.trim()?.lowercase(Locale.ROOT)) {
                FORMAT_CHAT_AUDIO -> FORMAT_CHAT_AUDIO
                FORMAT_GRADIO_SENSEVOICE -> FORMAT_GRADIO_SENSEVOICE
                else -> FORMAT_WHISPER
            }
        }
    }
}

typealias CustomAsrConfig = VoiceAsrConfig

data class VoiceAsrError(@androidx.annotation.StringRes val resourceId: Int, val args: List<Any> = emptyList())

data class VoiceAsrResult(
    val ok: Boolean,
    val text: String = "",
    val errorHint: String? = null,
    val latencyMs: Long = 0L,
    val httpCode: Int = 0,
    val error: VoiceAsrError? = null
) {
    internal fun localizedError(context: Context): String? =
        localizedError { id, args -> context.getString(id, *args) }

    internal fun localizedError(resolve: (Int, Array<Any>) -> String): String? =
        error?.let {
            val message = resolve(it.resourceId, it.args.toTypedArray())
            errorHint?.let { detail -> resolve(R.string.service_error_with_detail, arrayOf(message, detail)) } ?: message
        } ?: errorHint
}

typealias AsrResult = VoiceAsrResult

/**
 * Pure, JVM-testable adaptive Voice Activity Detection (VAD) tracker in normalized dB space
 * (`[-55 dBFS, -10 dBFS]` -> `[0f, 1f]`, where `+9 dB` equals `+0.20f` in `rmsNorm`).
 *
 * Solves the noisy-room ceiling deadlock by combining:
 * - Initial calibration over the first [calibrationWindowMs] (240ms) using the lower-quartile of
 *   frames capped at [calibrationMaxRms] (`0.45f`), preventing sudden `t=0ms` loud speech from
 *   inflating `noiseFloor` to `0.85f` while immediately tracking steady AC/fan/office noise (`~0.42f`).
 * - Asymmetric ambient floor tracking: fast downward smoothing (`alpha = 0.25f` when `rmsNorm < noiseFloor`)
 *   paired with very gentle upward drift (`alpha = 0.03f`) on quiet non-spike frames below [holdThreshold].
 * - Dual-threshold hysteresis:
 *   - `onsetThreshold = (noiseFloor + 0.16f).coerceIn(0.10f, 0.68f)` (~`+7.2 dB` rise over ambient floor)
 *   - `holdThreshold  = (noiseFloor + 0.09f).coerceIn(0.075f, 0.58f)` (~`+4.0 dB` hold hysteresis)
 */
class AdaptiveVadTracker(
    startTimeMs: Long = 0L,
    private val calibrationWindowMs: Long = 240L,
    private val calibrationMaxRms: Float = 0.45f,
    private val downwardAlpha: Float = 0.25f,
    private val upwardAlpha: Float = 0.03f,
    private val onsetRequiredMs: Long = 80L,
    private val trailingSilenceStopMs: Long = CustomAsrVoiceEngine.TRAILING_SILENCE_STOP_MS,
    private val initialSilenceTimeoutMs: Long = CustomAsrVoiceEngine.INITIAL_SILENCE_TIMEOUT_MS,
    private val maxRecordingDurationMs: Long = CustomAsrVoiceEngine.MAX_RECORDING_DURATION_MS
) {
    data class FrameDecision(
        val speechDetected: Boolean,
        val shouldStop: Boolean,
        val timedOutWithoutSpeech: Boolean,
        val noiseFloor: Float,
        val onsetThreshold: Float,
        val holdThreshold: Float
    )

    private val calibrationSamples = FloatArray(16)
    private var calibrationCount = 0

    var noiseFloor: Float = 0.04f
        private set

    var speechDetected: Boolean = false
        private set

    var lastSpeechMs: Long = startTimeMs
        private set

    private var consecutiveActiveMs: Long = 0L

    val onsetThreshold: Float
        get() = (noiseFloor + 0.16f).coerceIn(0.10f, 0.68f)

    val holdThreshold: Float
        get() = (noiseFloor + 0.09f).coerceIn(0.075f, 0.58f)

    fun processFrame(
        rmsNorm: Float,
        chunkMs: Long,
        elapsedMs: Long,
        nowMs: Long = elapsedMs
    ): FrameDecision {
        val clampedRms = if (rmsNorm.isNaN()) 0f else rmsNorm.coerceIn(0f, 1f)
        val safeChunkMs = chunkMs.coerceAtLeast(1L)

        // 1. Update ambient noise floor
        if (elapsedMs <= calibrationWindowMs && calibrationCount < calibrationSamples.size) {
            val capped = clampedRms.coerceAtMost(calibrationMaxRms)
            calibrationSamples[calibrationCount++] = capped
            val sorted = calibrationSamples.copyOf(calibrationCount).also { it.sort() }
            // Lower-quartile (25th percentile) rejects sudden early speech spikes while accurately
            // measuring steady ambient AC/fan/street noise.
            val qIdx = ((calibrationCount - 1) * 0.25f).toInt().coerceIn(0, calibrationCount - 1)
            noiseFloor = sorted[qIdx]
        } else if (clampedRms < noiseFloor) {
            noiseFloor += downwardAlpha * (clampedRms - noiseFloor)
        } else if (clampedRms < holdThreshold) {
            // Gentle upward adaptation only on quiet non-speech frames
            noiseFloor = (noiseFloor + upwardAlpha * (clampedRms - noiseFloor)).coerceAtMost(0.50f)
        }

        // 2. Dual-threshold hysteresis speech state machine
        val currentOnset = onsetThreshold
        val currentHold = holdThreshold

        if (!speechDetected) {
            if (clampedRms >= currentOnset) {
                consecutiveActiveMs += safeChunkMs
                lastSpeechMs = nowMs
                if (consecutiveActiveMs >= onsetRequiredMs) {
                    speechDetected = true
                }
            } else if (clampedRms < currentHold) {
                consecutiveActiveMs = 0L
            }
        } else {
            if (clampedRms >= currentHold) {
                lastSpeechMs = nowMs
            }
        }

        // 3. Auto-endpointing checks
        val trailingStop = speechDetected && (nowMs - lastSpeechMs) >= trailingSilenceStopMs
        val initialTimeout = !speechDetected && elapsedMs >= initialSilenceTimeoutMs
        val maxDurationStop = elapsedMs >= maxRecordingDurationMs

        return FrameDecision(
            speechDetected = speechDetected,
            shouldStop = trailingStop || initialTimeout || maxDurationStop,
            timedOutWithoutSpeech = initialTimeout && !speechDetected,
            noiseFloor = noiseFloor,
            onsetThreshold = currentOnset,
            holdThreshold = currentHold
        )
    }
}

/**
 * Built-in `AudioRecord` + Public/Custom HTTP ASR Engine for NexIME.
 *
 * Works independently of Google Play Services / Android `SpeechRecognizer`, making inline voice
 * dictation work reliably on Chinese Android ROMs (HyperOS / ColorOS / OriginOS / HarmonyOS) and
 * de-Googled ROMs using either free public ASR APIs (SiliconFlow SenseVoice, Groq Whisper) or
 * self-hosted / custom endpoints.
 */
class CustomAsrVoiceEngine(
    private val context: Context? = null
) {

    private val recordingActive = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)
    @Volatile
    private var activeThread: Thread? = null
    @Volatile
    internal var activeConnection: HttpURLConnection? = null
    @Volatile
    internal var lastFailedWavBytes: ByteArray? = null
    @Volatile
    internal var lastFailedWavAtMs: Long = 0L

    fun isRunning(): Boolean = recordingActive.get() || activeThread?.isAlive == true

    fun hasRetryableAudio(): Boolean {
        val wav = lastFailedWavBytes ?: return false
        if (wav.size <= MIN_RETRYABLE_WAV_BYTES) return false
        val savedAt = lastFailedWavAtMs
        if (savedAt <= 0L || System.currentTimeMillis() - savedAt > RETRYABLE_AUDIO_TTL_MS) {
            clearRetryableAudio()
            return false
        }
        return true
    }

    fun clearRetryableAudio() {
        lastFailedWavBytes = null
        lastFailedWavAtMs = 0L
    }

    /**
     * Signals the active recording loop to stop capturing and immediately transcribe what was spoken.
     */
    fun stopRecordingAndTranscribe() {
        recordingActive.set(false)
    }

    /**
     * Aborts both active recording and any in-flight HTTP transcription request without invoking callbacks.
     */
    fun cancel() {
        cancelRequested.set(true)
        recordingActive.set(false)
        runCatching { activeConnection?.disconnect() }
        activeConnection = null
        runCatching { activeThread?.interrupt() }
        activeThread = null
    }

    /**
     * Alias for [startRecordingAndTranscribe] with explicit `onRecordingReady` callback support.
     */
    fun startSession(
        config: VoiceAsrConfig,
        languageTag: String,
        contextHint: String = "",
        onRmsLevel: (Float) -> Unit = {},
        onRecordingReady: () -> Unit = {},
        onTranscribingStarted: () -> Unit = {},
        onComplete: (VoiceAsrResult) -> Unit
    ) {
        startRecordingAndTranscribe(
            config = config,
            languageTag = languageTag,
            contextHint = contextHint,
            onRmsLevel = onRmsLevel,
            onRecordingStarted = {},
            onTranscribingStarted = onTranscribingStarted,
            onComplete = onComplete,
            onRecordingReady = onRecordingReady
        )
    }

    /**
     * Captures 16kHz 16-bit mono PCM audio from the Android microphone with real-time RMS metering
     * and adaptive silence endpointing (VAD), then sends the WAV clip to the configured ASR API.
     */
    @SuppressLint("MissingPermission")
    fun startRecordingAndTranscribe(
        config: VoiceAsrConfig,
        languageTag: String,
        contextHint: String = "",
        onRmsLevel: (Float) -> Unit,
        onRecordingStarted: () -> Unit = {},
        onTranscribingStarted: () -> Unit,
        onComplete: (VoiceAsrResult) -> Unit,
        onRecordingReady: () -> Unit = {}
    ) {
        cancel()
        cancelRequested.set(false)
        recordingActive.set(true)

        val worker = Thread({
            var audioRecord: AudioRecord? = null
            try {
                val sampleRate = SAMPLE_RATE_HZ
                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(3200)
                val bufferSize = (minBuf * 2).coerceAtLeast(6400)

                var activeSource = MediaRecorder.AudioSource.VOICE_RECOGNITION
                val initialPair = createBestAudioRecordWithSource(sampleRate, bufferSize)
                audioRecord = initialPair?.first
                if (initialPair != null) {
                    activeSource = initialPair.second
                }
                if (audioRecord == null || audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                    runCatching { audioRecord?.release() }
                    recordingActive.set(false)
                    if (!cancelRequested.get()) {
                        onComplete(VoiceAsrResult(ok = false, error = VoiceAsrError(R.string.service_mic_init_failed)))
                    }
                    return@Thread
                }

                audioRecord.startRecording()
                if (audioRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    runCatching { audioRecord.release() }
                    audioRecord = null
                    // Retry with plain MIC source if VOICE_RECOGNITION DSP failed to start
                    if (activeSource != MediaRecorder.AudioSource.MIC) {
                        val micRec = createAudioRecordForSource(
                            MediaRecorder.AudioSource.MIC,
                            sampleRate,
                            bufferSize
                        )
                        if (micRec != null && micRec.state == AudioRecord.STATE_INITIALIZED) {
                            runCatching { micRec.startRecording() }
                            if (micRec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                                audioRecord = micRec
                                activeSource = MediaRecorder.AudioSource.MIC
                            } else {
                                runCatching { micRec.release() }
                            }
                        }
                    }
                    if (audioRecord == null) {
                        recordingActive.set(false)
                        if (!cancelRequested.get()) {
                            onComplete(VoiceAsrResult(ok = false, error = VoiceAsrError(R.string.service_mic_in_use)))
                        }
                        return@Thread
                    }
                }

                onRecordingStarted()
                onRecordingReady()

                val pcmOut = ByteArrayOutputStream(sampleRate * 2 * 4)
                val shortBuf = ShortArray(640) // 40ms @ 16kHz
                val byteBuf = ByteArray(shortBuf.size * 2)
                var startMs = System.currentTimeMillis()
                var vad = AdaptiveVadTracker(startTimeMs = startMs)

                var smoothedRms = 0f
                var maxAbsSample = 0
                var attemptedMicSourceFallback = (activeSource == MediaRecorder.AudioSource.MIC)

                while (recordingActive.get() && !cancelRequested.get()) {
                    val currentRec = audioRecord ?: break
                    val readShorts = currentRec.read(shortBuf, 0, shortBuf.size)
                    if (readShorts < 0) {
                        if (!cancelRequested.get()) {
                            onComplete(VoiceAsrResult(ok = false, error = VoiceAsrError(R.string.service_mic_read_failed)))
                        }
                        return@Thread
                    }
                    if (readShorts == 0) continue

                    var sumSq = 0.0
                    for (i in 0 until readShorts) {
                        val s = shortBuf[i].toInt()
                        val absS = kotlin.math.abs(s)
                        if (absS > maxAbsSample) maxAbsSample = absS
                        sumSq += s.toDouble() * s.toDouble()
                        byteBuf[i * 2] = (s and 0xFF).toByte()
                        byteBuf[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
                    }
                    pcmOut.write(byteBuf, 0, readShorts * 2)

                    val nowMs = System.currentTimeMillis()
                    val elapsedMs = nowMs - startMs

                    // OEM HAL safety net: some Chinese ROMs return 100% digital-zero frames on
                    // VOICE_RECOGNITION while MIC works normally. Hot-swap within 480ms!
                    if (!attemptedMicSourceFallback && elapsedMs >= 480L && maxAbsSample <= 1) {
                        attemptedMicSourceFallback = true
                        runCatching { currentRec.stop() }
                        runCatching { currentRec.release() }
                        audioRecord = null
                        val micRec = createAudioRecordForSource(
                            MediaRecorder.AudioSource.MIC,
                            sampleRate,
                            bufferSize
                        )
                        if (micRec != null && micRec.state == AudioRecord.STATE_INITIALIZED) {
                            runCatching { micRec.startRecording() }
                            if (micRec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                                audioRecord = micRec
                                activeSource = MediaRecorder.AudioSource.MIC
                                pcmOut.reset()
                                startMs = System.currentTimeMillis()
                                vad = AdaptiveVadTracker(startTimeMs = startMs)
                                continue
                            } else {
                                runCatching { micRec.release() }
                            }
                        }
                        if (!cancelRequested.get()) {
                            onComplete(
                                VoiceAsrResult(
                                    ok = false,
                                    error = VoiceAsrError(R.string.service_mic_silent)
                                )
                            )
                        }
                        return@Thread
                    }

                    val rmsNorm = computeNormalizedPcmRms(sumSq, readShorts)
                    smoothedRms = VoiceInputLogic.smoothRmsLevel(smoothedRms, rmsNorm, alpha = 0.55f)
                    onRmsLevel(smoothedRms)

                    val chunkMs = (readShorts * 1000L) / sampleRate

                    val decision = vad.processFrame(
                        rmsNorm = rmsNorm,
                        chunkMs = chunkMs,
                        elapsedMs = elapsedMs,
                        nowMs = nowMs
                    )
                    if (decision.shouldStop) {
                        break
                    }
                }

                recordingActive.set(false)
                runCatching { audioRecord?.stop() }
                runCatching { audioRecord?.release() }
                audioRecord = null

                if (cancelRequested.get()) return@Thread

                val pcmBytes = pcmOut.toByteArray()
                val durationMs = (pcmBytes.size * 1000L) / (sampleRate * 2L)
                if (durationMs < MIN_AUDIO_DURATION_MS) {
                    onComplete(VoiceAsrResult(ok = false, error = VoiceAsrError(R.string.service_speech_too_short)))
                    return@Thread
                }
                if (maxAbsSample <= 1) {
                    onComplete(
                        VoiceAsrResult(
                            ok = false,
                            error = VoiceAsrError(R.string.service_mic_silent)
                        )
                    )
                    return@Thread
                }
                if (!vad.speechDetected && durationMs >= INITIAL_SILENCE_TIMEOUT_MS - 300L) {
                    onComplete(VoiceAsrResult(ok = false, error = VoiceAsrError(R.string.service_no_speech)))
                    return@Thread
                }

                onTranscribingStarted()

                val wavBytes = encodePcm16ToWav(pcmBytes, sampleRate = sampleRate)
                val mergedPrompt = buildEffectivePrompt(config.prompt, contextHint)
                val result = transcribeWavBlocking(
                    config = config,
                    wavBytes = wavBytes,
                    languageTag = languageTag,
                    prompt = mergedPrompt
                )
                if (!cancelRequested.get()) {
                    onComplete(result)
                }
            } catch (e: InterruptedException) {
                // Cancelled cleanly
            } catch (e: Exception) {
                if (!cancelRequested.get()) {
                    onComplete(
                        VoiceAsrResult(
                            ok = false,
                            error = VoiceAsrError(R.string.service_voice_recognition_detail, listOf(e.message?.take(36) ?: e.javaClass.simpleName))
                        )
                    )
                }
            } finally {
                recordingActive.set(false)
                runCatching { audioRecord?.stop() }
                runCatching { audioRecord?.release() }
                activeConnection = null
            }
        }, "NeximeCustomAsrWorker").apply {
            isDaemon = true
            start()
        }
        activeThread = worker
    }

    /**
     * Re-transcribes the last failed WAV recording without requiring the user to speak again.
     */
    suspend fun retryLastTranscription(
        config: CustomAsrConfig,
        language: String = "auto",
        contextHint: String = ""
    ): AsrResult = withContext(Dispatchers.IO) {
        if (!hasRetryableAudio()) {
            return@withContext VoiceAsrResult(ok = false, error = VoiceAsrError(R.string.service_no_recording_to_retry))
        }
        val wav = lastFailedWavBytes
            ?: return@withContext VoiceAsrResult(ok = false, error = VoiceAsrError(R.string.service_no_recording_to_retry))
        val mergedPrompt = buildEffectivePrompt(config.prompt, contextHint)
        transcribeWavBlocking(
            config = config,
            wavBytes = wav,
            languageTag = language,
            prompt = mergedPrompt
        )
    }

    /**
     * Asynchronous worker-thread wrapper around [retryLastTranscription] for main-thread UI controllers.
     */
    fun retryLastTranscriptionAsync(
        config: VoiceAsrConfig,
        languageTag: String = "auto",
        contextHint: String = "",
        onTranscribingStarted: () -> Unit = {},
        onComplete: (VoiceAsrResult) -> Unit
    ) {
        if (!hasRetryableAudio()) {
            onComplete(VoiceAsrResult(ok = false, error = VoiceAsrError(R.string.service_no_recording_to_retry)))
            return
        }
        val wav = lastFailedWavBytes
        if (wav == null || wav.size <= MIN_RETRYABLE_WAV_BYTES) {
            onComplete(VoiceAsrResult(ok = false, error = VoiceAsrError(R.string.service_no_recording_to_retry)))
            return
        }
        cancel()
        cancelRequested.set(false)
        onTranscribingStarted()

        val worker = Thread({
            try {
                val mergedPrompt = buildEffectivePrompt(config.prompt, contextHint)
                val result = transcribeWavBlocking(
                    config = config,
                    wavBytes = wav,
                    languageTag = languageTag,
                    prompt = mergedPrompt
                )
                if (!cancelRequested.get()) {
                    onComplete(result)
                }
            } catch (_: InterruptedException) {
                // Cancelled cleanly
            } catch (e: Exception) {
                if (!cancelRequested.get()) {
                    onComplete(
                        VoiceAsrResult(
                            ok = false,
                            error = VoiceAsrError(R.string.service_voice_retry_detail, listOf(e.message?.take(36) ?: e.javaClass.simpleName))
                        )
                    )
                }
            } finally {
                activeConnection = null
            }
        }, "NeximeCustomAsrRetryWorker").apply {
            isDaemon = true
            start()
        }
        activeThread = worker
    }


    @SuppressLint("MissingPermission")
    private fun createBestAudioRecordWithSource(
        sampleRate: Int,
        bufferSize: Int
    ): Pair<AudioRecord, Int>? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (source in sources) {
            val rec = createAudioRecordForSource(source, sampleRate, bufferSize)
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                return rec to source
            }
            runCatching { rec?.release() }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecordForSource(
        source: Int,
        sampleRate: Int,
        bufferSize: Int
    ): AudioRecord? {
        val ctx = context
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && ctx != null) {
            val attributed = runCatching {
                val fmt = AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
                AudioRecord.Builder()
                    .setContext(ctx)
                    .setAudioSource(source)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(bufferSize)
                    .build()
            }.getOrNull()
            if (attributed != null && attributed.state == AudioRecord.STATE_INITIALIZED) {
                return attributed
            }
            runCatching { attributed?.release() }
        }
        return runCatching {
            AudioRecord(
                source,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        }.getOrNull()
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16000
        private const val MIN_AUDIO_DURATION_MS = 280L
        internal const val MIN_RETRYABLE_WAV_BYTES = 1024
        internal const val RETRYABLE_AUDIO_TTL_MS = 5 * 60_000L
        internal const val TRAILING_SILENCE_STOP_MS = 1400L
        internal const val INITIAL_SILENCE_TIMEOUT_MS = 8000L
        internal const val MAX_RECORDING_DURATION_MS = 60000L
        internal const val CONNECT_TIMEOUT_MS = 8000
        internal const val READ_TIMEOUT_MS = 25000

        // SenseVoice / FunASR special metadata tags such as <|zh|><|NEUTRAL|><|Speech|><|withitn|>
        internal val ASR_META_TAG_REGEX = Regex("<\\|[^|>]{1,24}\\|>")
        internal val HTML_RESPONSE_PREFIXES = listOf(
            "<!doctype", "<html", "<head", "<body", "<script", "<?xml"
        )

    }
}
