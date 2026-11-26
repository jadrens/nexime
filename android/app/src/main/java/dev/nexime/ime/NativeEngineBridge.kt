package dev.nexime.ime

import android.content.ComponentCallbacks2
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicLong

data class NativeEngineConfig(
    val modelPath: String,
    val lexiconPath: String,
    val typoGraphPath: String,
    val nThreads: Int = 3,
    val nGpuLayers: Int = 0,
    val numBeams: Int = 4,
    val nCtx: Int = 320,
    val idleSleepSec: Int = 90,
    val lazyLoad: Boolean = true,
    val debounceMs: Long = 220L
)

/**
 * Structured result returned from `nexime_jni.cpp` (`Java_dev_nexime_ime_NativeEngineBridge_nativePredict`).
 */
data class NativePredictResponse(
    val ok: Boolean,
    val candidates: Array<String>,
    val segments: Array<String>,
    val latencyMs: Double,
    val error: String = ""
)

/**
 * Kotlin JNI + Coroutines bridge over shared C++ `qwen_pinyin::LlamaPinyinEngine`.
 *
 * Key mobile behaviors:
 * - **220ms pause-debounce (`Dispatchers.Default`)**: Rapid touch typing cancels the previous
 *   coroutine `Job` before waking up `llama.cpp`, keeping keystroke latency < 1ms and battery draw ~0mW.
 * - **Cooperative C++ beam cancellation**: `nativeCancelCurrent` increments an atomic request token
 *   polled by `PredictOptions::should_cancel` inside `llama_engine.cpp`.
 * - **Aggressive mobile hibernation**: `hibernate()` calls `LlamaPinyinEngine::sleep_now()` on
 *   `InputMethodService.onFinishInputView()` and `ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN`,
 *   immediately releasing ~260MB of Qwen3 GGUF weights + KV cache when the keyboard closes.
 */
class NativeEngineBridge(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) : Closeable {

    companion object {
        private const val TAG = "NeximeNativeBridge"
        private const val WARMUP_COOLDOWN_MS = 25_000L

        val isNativeLibraryLoaded: Boolean = try {
            System.loadLibrary("nexime_jni")
            true
        } catch (t: UnsatisfiedLinkError) {
            Log.w(TAG, "libnexime_jni.so not loaded (JVM unit test or stub mode): ${t.message}")
            false
        }
    }

    private val engineHandle = AtomicLong(0L)
    private var activeConfig: NativeEngineConfig = NativeEngineConfig("", "", "")
    private var predictJob: Job? = null
    private var lastWarmupElapsedMs: Long = 0L

    @Volatile
    var lastLatencyMs: Int? = null
        private set

    val isInitialized: Boolean
        get() = engineHandle.get() != 0L

    val isSleeping: Boolean
        get() {
            val ptr = engineHandle.get()
            return if (ptr == 0L || !isNativeLibraryLoaded) true else nativeIsSleeping(ptr)
        }

    fun initialize(config: NativeEngineConfig): Boolean {
        activeConfig = config
        if (!isNativeLibraryLoaded) return false
        releaseEngineOnly()
        val handle = nativeInit(
            modelPath = config.modelPath,
            lexiconPath = config.lexiconPath,
            typoGraphPath = config.typoGraphPath,
            nThreads = config.nThreads,
            nGpuLayers = config.nGpuLayers,
            numBeams = config.numBeams,
            nCtx = config.nCtx,
            idleSleepSec = config.idleSleepSec,
            lazyLoad = config.lazyLoad
        )
        engineHandle.set(handle)
        return handle != 0L
    }

    /**
     * Cancels any pending 220ms debounce timer and signals any in-flight C++ `run_beam_search`
     * to abort immediately on the next token step.
     */
    fun cancelPendingPrediction() {
        predictJob?.cancel()
        predictJob = null
        val ptr = engineHandle.get()
        if (ptr != 0L && isNativeLibraryLoaded) {
            nativeCancelCurrent(ptr)
        }
    }

    /**
     * Schedules an asynchronous Qwen3-0.6B neural prediction with Desktop-identical
     * 220ms pause-debounce and candidate scoring rules (`qwen_daemon.ts` parity).
     */
    fun schedulePrediction(
        composeGeneration: Long,
        surroundingCtx: String,
        expanded: ExpandedInput,
        schema: SchemaDefinition,
        typoTolerant: Boolean,
        onResult: (composeGen: Long, candidates: List<RichCandidate>, latencyMs: Int?) -> Unit
    ) {
        cancelPendingPrediction()

        // Match Desktop qwen_daemon.ts guardrails: skip neural inference on aux codes or 1-char Shuangpin
        if (expanded.auxFilter != null || expanded.expandedPinyin.isEmpty()) {
            return
        }
        val expectedChars = expanded.syllables.size
        val isShuangpin = schema.type == SchemaType.SHUANGPIN
        if (isShuangpin && expectedChars <= 1) {
            return
        }

        val ptr = engineHandle.get()
        if (ptr == 0L || !isNativeLibraryLoaded) {
            return
        }
        if (activeConfig.modelPath.isEmpty() || !File(activeConfig.modelPath).exists()) {
            return
        }

        if (expectedChars >= 2) {
            triggerWarmupIfNeeded(ptr)
        }

        val debounceMs = activeConfig.debounceMs
        predictJob = scope.launch {
            if (debounceMs > 0L) {
                delay(debounceMs)
            }
            ensureActive()

            val response = try {
                nativePredict(
                    enginePtr = ptr,
                    ctx = surroundingCtx,
                    pyRaw = expanded.expandedPinyin,
                    topK = 5,
                    useHybrid = true,
                    typoTolerant = typoTolerant
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.e(TAG, "nativePredict failed", t)
                null
            }

            ensureActive()
            if (response == null || !response.ok || response.candidates.isEmpty()) {
                return@launch
            }

            val latency = response.latencyMs.toInt().coerceAtLeast(0)
            lastLatencyMs = latency

            val ranked = mapDaemonCandidates(
                rawWords = response.candidates,
                expectedChars = expectedChars,
                isShuangpin = isShuangpin
            )

            if (ranked.isNotEmpty()) {
                withContext(Dispatchers.Main.immediate) {
                    onResult(composeGeneration, ranked, latency)
                }
            }
        }
    }

    private fun mapDaemonCandidates(
        rawWords: Array<String>,
        expectedChars: Int,
        isShuangpin: Boolean
    ): List<RichCandidate> {
        val out = ArrayList<RichCandidate>(rawWords.size)
        for (i in rawWords.indices) {
            val word = rawWords[i]
            if (word.isEmpty()) continue
            val charLen = word.codePointCount(0, word.length)
            if (charLen == 0) continue

            val score: Double
            val consumedSyllables: Int?

            if (expectedChars == 1) {
                if (charLen == 1) {
                    score = if (i == 0) 196.0 else (184.0 - i * 4.0)
                    consumedSyllables = 1
                } else if (!isShuangpin && charLen <= 3) {
                    val base = if (i == 0) 196.0 else (184.0 - i * 4.0)
                    score = base - 35.0
                    consumedSyllables = 1
                } else {
                    continue
                }
            } else if (expectedChars >= 2) {
                val baseScore = when (i) {
                    0 -> 205.0
                    1 -> 194.0
                    else -> 175.0 - i * 4.0
                }
                when {
                    charLen == expectedChars -> {
                        score = baseScore
                        consumedSyllables = expectedChars
                    }
                    charLen < expectedChars -> {
                        score = baseScore - 55.0
                        consumedSyllables = charLen
                    }
                    charLen <= expectedChars + 2 -> {
                        score = baseScore - 35.0
                        consumedSyllables = expectedChars
                    }
                    else -> continue
                }
            } else {
                score = if (i == 0) 205.0 else if (i == 1) 194.0 else 175.0 - i * 4.0
                consumedSyllables = null
            }

            out.add(
                RichCandidate(
                    id = "qwen_${i}_$word",
                    text = word,
                    comment = "",
                    score = score,
                    source = "qwen_daemon",
                    consumedSyllables = consumedSyllables
                )
            )
        }
        return out
    }

    private fun triggerWarmupIfNeeded(ptr: Long) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastWarmupElapsedMs < WARMUP_COOLDOWN_MS) return
        lastWarmupElapsedMs = now
        scope.launch {
            runCatching { nativeWarmup(ptr) }
        }
    }

    /**
     * Immediately unloads Qwen3 GGUF weights + KV cache on background thread.
     * Invoked from `NeximeInputMethodService.onFinishInputView()` and `onTrimMemory()`.
     */
    fun hibernate(reason: String = "ime_hidden") {
        cancelPendingPrediction()
        val ptr = engineHandle.get()
        if (ptr == 0L || !isNativeLibraryLoaded) return
        scope.launch {
            val slept = runCatching { nativeSleep(ptr) }.getOrDefault(false)
            Log.d(TAG, "Hibernated Qwen3 engine (reason=$reason, ok=$slept)")
        }
    }

    /**
     * Handles Android `ComponentCallbacks2` memory pressure signals.
     */
    fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        ) {
            hibernate(reason = "trim_memory_$level")
        }
    }

    private fun releaseEngineOnly() {
        cancelPendingPrediction()
        val prev = engineHandle.getAndSet(0L)
        if (prev != 0L && isNativeLibraryLoaded) {
            nativeRelease(prev)
        }
    }

    override fun close() {
        releaseEngineOnly()
        scope.cancel()
    }

    // =========================================================================
    // JNI External Declarations (Implemented in src/main/cpp/nexime_jni.cpp)
    // =========================================================================

    private external fun nativeInit(
        modelPath: String,
        lexiconPath: String,
        typoGraphPath: String,
        nThreads: Int,
        nGpuLayers: Int,
        numBeams: Int,
        nCtx: Int,
        idleSleepSec: Int,
        lazyLoad: Boolean
    ): Long

    private external fun nativePredict(
        enginePtr: Long,
        ctx: String,
        pyRaw: String,
        topK: Int,
        useHybrid: Boolean,
        typoTolerant: Boolean
    ): NativePredictResponse?

    private external fun nativeCancelCurrent(enginePtr: Long)

    private external fun nativeWarmup(enginePtr: Long): Boolean

    private external fun nativeSleep(enginePtr: Long): Boolean

    private external fun nativeIsSleeping(enginePtr: Long): Boolean

    private external fun nativeRelease(enginePtr: Long)
}
