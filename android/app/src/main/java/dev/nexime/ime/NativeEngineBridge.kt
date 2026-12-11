package dev.nexime.ime

import android.content.ComponentCallbacks2
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class NativeEngineConfig(
    val modelPath: String,
    val lexiconPath: String,
    val typoGraphPath: String,
    val nThreads: Int = 3,
    val nGpuLayers: Int = 0,
    val numBeams: Int = 4,
    val nCtx: Int = 384,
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
 * - **220ms pause-debounce + serialized engine lane (`limitedParallelism(1)`)**: Rapid touch typing
 *   cancels the previous coroutine `Job` before waking up `llama.cpp`, and `nativeWarmup`,
 *   `nativePredict`, and `nativeSleep` execute in strict FIFO order so background warmup can never
 *   reorder after `hibernate()`.
 * - **Pre-dispatch & cooperative C++ beam cancellation**: Monotonic request epochs captured at
 *   scheduling time abort stale warmup/predict JNI calls both before `wakeup()` and mid-beam-search.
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

    private val engineDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val lifecycleLock = Any()
    private val stateLock = Any()

    private val engineHandle = AtomicLong(0L)
    private val epochCounter = AtomicLong(0L)
    private val hibernated = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    @Volatile
    private var activeConfig: NativeEngineConfig = NativeEngineConfig("", "", "")
    private var predictJob: Job? = null
    private var warmupJob: Job? = null
    private var sleepJob: Job? = null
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

    fun initialize(config: NativeEngineConfig): Boolean = synchronized(lifecycleLock) {
        if (closed.get()) return false
        synchronized(stateLock) {
            activeConfig = config
            lastWarmupElapsedMs = 0L
            sleepJob?.cancel()
            sleepJob = null
        }
        hibernated.set(false)
        if (!isNativeLibraryLoaded) return false

        releaseEngineOnlyLocked()
        val initEpoch = epochCounter.get()
        val handle = nativeInit(
            modelPath = config.modelPath,
            lexiconPath = config.lexiconPath,
            typoGraphPath = config.typoGraphPath,
            nThreads = config.nThreads,
            nGpuLayers = config.nGpuLayers,
            numBeams = config.numBeams,
            nCtx = config.nCtx,
            idleSleepSec = config.idleSleepSec,
            lazyLoad = config.lazyLoad,
            initialEpoch = initEpoch
        )
        if (closed.get()) {
            if (handle != 0L) {
                nativeRelease(handle)
            }
            return false
        }
        engineHandle.set(handle)
        return handle != 0L
    }

    /**
     * Cancels any pending 220ms debounce timer or queued warmup and signals any in-flight C++
     * `run_beam_search` to abort immediately on the next token step.
     */
    fun cancelPendingPrediction() {
        cancelPendingInternal()
    }

    private fun cancelPendingInternal(): Long {
        val nextEpoch: Long
        synchronized(stateLock) {
            nextEpoch = epochCounter.incrementAndGet()
            predictJob?.cancel()
            predictJob = null
            warmupJob?.cancel()
            warmupJob = null
        }
        val ptr = engineHandle.get()
        if (ptr != 0L && isNativeLibraryLoaded) {
            nativeCancelCurrent(ptr, nextEpoch)
        }
        return nextEpoch
    }

    private val jianpinInitialChars = "bpmfdtnlgkhjqxrzcsyw"

    /**
     * Canonical complete Mandarin syllables (excluding bare consonant initials `m` and `n`,
     * and accepting `lue`/`nue` aliases alongside `ShuangpinDecoder.validSyllables`).
     */
    private fun isValidCompleteSyllable(syl: String): Boolean {
        if (syl.isEmpty() || syl == "m" || syl == "n") return false
        return syl == "lue" || syl == "nue" || syl in ShuangpinDecoder.validSyllables
    }

    /**
     * Normalizes standalone incomplete retroflex initials (`zh`/`ch`/`sh`) to 1-letter initials
     * (`z`/`c`/`s`) matching Qwen3's `<py:a>..<py:z>` vocabulary and `LexiconDB` abbreviation DP.
     */
    private fun normalizeQuerySyllable(syl: String): String = when (syl) {
        "zh" -> "z"
        "ch" -> "c"
        "sh" -> "s"
        else -> syl
    }

    /**
     * Schedules an asynchronous Qwen3-0.6B neural prediction with Desktop-identical
     * 220ms pause-debounce, supporting complete Pinyin/Shuangpin, odd-keystroke incomplete
     * trailing initials (`zhi'yu'ru'h`, `zhi'yu'ru'z`), Quanpin Jianpin (`c'q'm'y'g`),
     * and Shuangpin Jianpin fallback.
     *
     * Returns `true` iff a background prediction job was actually scheduled (so callers never
     * set `asyncLlmLoading = true` when pre-checks skip inference), and guarantees [onResult]
     * is invoked on `Dispatchers.Main` along every terminal path of a scheduled job.
     */
    fun schedulePrediction(
        composeGeneration: Long,
        surroundingCtx: String,
        expanded: ExpandedInput,
        schema: SchemaDefinition,
        typoTolerant: Boolean,
        onResult: (composeGen: Long, candidates: List<RichCandidate>, latencyMs: Int?) -> Unit
    ): Boolean {
        val requestEpoch = cancelPendingInternal()
        if (closed.get()) return false

        val isChiboard = schema.id == "chiboard"
        if ((!isChiboard && expanded.auxFilter != null) || expanded.syllables.isEmpty() || schema.type == SchemaType.WUBI || schema.type == SchemaType.JAPANESE) {
            return false
        }

        val syllableCount = expanded.syllables.size
        val rawSpanCount = if (expanded.spans.isNotEmpty()) expanded.spans.size else syllableCount
        val isShuangpin = schema.type == SchemaType.SHUANGPIN
        val rawCompact = expanded.inlinePreedit.replace(" ", "").replace("'", "").lowercase(Locale.ROOT)
        val allInitials = rawCompact.isNotEmpty() && rawCompact.all { jianpinInitialChars.indexOf(it) >= 0 }
        val trimmedCtx = surroundingCtx.trim()
        val hasStrongContext = trimmedCtx.codePointCount(0, trimmedCtx.length) >= 2

        val queryPy: String
        var effectiveExpectedChars = syllableCount
        var jianpinFallbackMode = false

        if (isChiboard) {
            queryPy = expanded.expandedPinyin.trim()
            if (queryPy.isEmpty()) return false
            effectiveExpectedChars = (rawCompact.length / 3).coerceAtLeast(2)
        } else if (isShuangpin) {
            if (syllableCount == 1) {
                if (rawCompact.length == 2 && allInitials) {
                    // e.g. user paused on 2-letter Jianpin `nh` / `wm` / `jt` inside Shuangpin
                    queryPy = "${rawCompact[0]}'${rawCompact[1]}"
                    effectiveExpectedChars = 2
                    jianpinFallbackMode = true
                } else if (rawCompact.length == 1 && hasStrongContext) {
                    // Single incomplete initial after strong context (e.g. `床前明月` + `g` -> `光`, `人工智能` + `u` -> `s`)
                    val normInit = normalizeQuerySyllable(expanded.syllables[0])
                    if (normInit.isEmpty() || !normInit.all { it in 'a'..'z' }) {
                        return false
                    }
                    queryPy = normInit
                    effectiveExpectedChars = 1
                } else {
                    return false
                }
            } else {
                val nonTailInvalid = expanded.syllables.dropLast(1).any { !isValidCompleteSyllable(it) }
                if (nonTailInvalid && rawCompact.length in 3..10 && allInitials) {
                    // Split per Shuangpin keystroke without merging `z`+`h` / `c`+`h` / `s`+`h`
                    val jpToks = rawCompact.map { it.toString() }
                    queryPy = jpToks.joinToString("'")
                    effectiveExpectedChars = jpToks.size
                    jianpinFallbackMode = true
                } else {
                    queryPy = expanded.syllables.joinToString("'") { normalizeQuerySyllable(it) }
                }
            }
        } else {
            // Quanpin: join DP-segmented syllables & normalized incomplete initials (`chuang'qian'ming'y'g`, `shen'z`)
            if (syllableCount == 1 &&
                (rawCompact.length == 1 || !isValidCompleteSyllable(expanded.syllables[0])) &&
                !hasStrongContext
            ) {
                return false
            }
            queryPy = expanded.syllables.joinToString("'") { normalizeQuerySyllable(it) }
        }

        if (queryPy.isEmpty()) return false

        val singleValidShuangpin = isShuangpin &&
            syllableCount == 1 &&
            isValidCompleteSyllable(expanded.syllables[0])

        val hasIncompleteSyllable = jianpinFallbackMode ||
            expanded.syllables.any { !isValidCompleteSyllable(it) }

        val ptr = engineHandle.get()
        if (ptr == 0L || !isNativeLibraryLoaded) {
            return false
        }
        val configSnapshot = activeConfig
        if (configSnapshot.modelPath.isEmpty()) {
            return false
        }

        val spansSnapshot = expanded.spans
        val shouldWarmup = isChiboard || effectiveExpectedChars >= 2 || hasStrongContext
        val debounceMs = if (isChiboard) minOf(configSnapshot.debounceMs, 140L) else configSnapshot.debounceMs

        synchronized(stateLock) {
            if (closed.get() || epochCounter.get() != requestEpoch) {
                return false
            }
            hibernated.set(false)
            sleepJob?.cancel()
            sleepJob = null

            if (shouldWarmup) {
                triggerWarmupLocked(ptr, configSnapshot.modelPath, requestEpoch)
            }

            predictJob = scope.launch(engineDispatcher) {
                var resultDelivered = false
                try {
                    if (debounceMs > 0L) {
                        delay(debounceMs)
                    }
                    ensureActive()
                    if (closed.get() || hibernated.get() || epochCounter.get() != requestEpoch) {
                        return@launch
                    }
                    if (engineHandle.get() != ptr || !isModelFileReady(configSnapshot.modelPath)) {
                        return@launch
                    }

                    val response = try {
                        nativePredict(
                            enginePtr = ptr,
                            ctx = surroundingCtx,
                            pyRaw = queryPy,
                            scheme = schema.id,
                            topK = if (isChiboard) 4 else 5,
                            useHybrid = !isChiboard,
                            typoTolerant = typoTolerant,
                            expectedEpoch = requestEpoch
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Log.e(TAG, "nativePredict failed", t)
                        null
                    }

                    ensureActive()
                    if (closed.get() || hibernated.get() || epochCounter.get() != requestEpoch) {
                        return@launch
                    }
                    if (response == null || !response.ok || response.candidates.isEmpty()) {
                        return@launch
                    }

                    val latency = response.latencyMs.toInt().coerceAtLeast(0)
                    lastLatencyMs = latency

                    val ranked = mapDaemonCandidates(
                        rawWords = response.candidates,
                        expectedChars = effectiveExpectedChars,
                        rawSpanCount = rawSpanCount,
                        spans = spansSnapshot,
                        isShuangpin = isShuangpin,
                        singleValidShuangpin = singleValidShuangpin,
                        hasStrongContext = hasStrongContext,
                        hasIncompleteSyllable = hasIncompleteSyllable,
                        jianpinFallbackMode = jianpinFallbackMode,
                        isChiboard = isChiboard
                    )

                    if (ranked.isNotEmpty()) {
                        withContext(Dispatchers.Main.immediate) {
                            if (!closed.get() && !hibernated.get() && epochCounter.get() == requestEpoch) {
                                resultDelivered = true
                                onResult(composeGeneration, ranked, latency)
                            }
                        }
                    }
                } finally {
                    if (!resultDelivered && !closed.get()) {
                        withContext(NonCancellable + Dispatchers.Main.immediate) {
                            if (!closed.get()) {
                                onResult(composeGeneration, emptyList(), null)
                            }
                        }
                    }
                }
            }
            return true
        }
    }

    private fun isModelFileReady(modelPath: String): Boolean {
        if (modelPath.isEmpty()) return false
        val f = File(modelPath)
        return f.isFile && f.length() > 0L
    }

    private fun resolveShuangpinJianpinPartialSpans(
        spans: List<SyllableSpan>,
        rawSpanCount: Int,
        charLen: Int
    ): Int? {
        if (spans.size >= 2) {
            var cumulativeKeys = 0
            for (idx in 0 until spans.size - 1) {
                val spanKeys = (spans[idx].rawEnd - spans[idx].rawStart).coerceIn(1, 2)
                cumulativeKeys += spanKeys
                if (cumulativeKeys == charLen) {
                    return idx + 1
                }
                if (cumulativeKeys > charLen) {
                    return null
                }
            }
            return null
        }
        if (charLen % 2 != 0) return null
        val spanEstimate = (charLen / 2).coerceAtLeast(1)
        return if (spanEstimate < rawSpanCount) spanEstimate else null
    }

    private fun mapDaemonCandidates(
        rawWords: Array<String>,
        expectedChars: Int,
        rawSpanCount: Int,
        spans: List<SyllableSpan>,
        isShuangpin: Boolean,
        singleValidShuangpin: Boolean,
        hasStrongContext: Boolean,
        hasIncompleteSyllable: Boolean,
        jianpinFallbackMode: Boolean,
        isChiboard: Boolean = false
    ): List<RichCandidate> {
        val out = ArrayList<RichCandidate>(rawWords.size)
        val seenWords = HashSet<String>(rawWords.size)
        for (i in rawWords.indices) {
            val word = rawWords[i].trim()
            if (word.isEmpty() || word.any { it == '\uFFFD' }) continue
            if (!isChiboard && word.any { it in 'a'..'z' || it in 'A'..'Z' }) continue
            val charLen = word.codePointCount(0, word.length)
            if (charLen == 0) continue
            if (!seenWords.add(word)) continue

            if (isChiboard) {
                out.add(
                    RichCandidate(
                        id = "chiboard_${i}_$word",
                        text = word,
                        caption = if (i == 0) CandidateCaption(R.string.service_full_sentence) else null,
                        score = 265.0 - i * 8.0,
                        source = "qwen_daemon",
                        consumedSyllables = rawSpanCount
                    )
                )
                continue
            }

            val score: Double
            val consumedSyllables: Int?

            if (expectedChars == 1) {
                if (charLen == 1) {
                    score = if (hasStrongContext && hasIncompleteSyllable) {
                        if (i == 0) 206.0 else (194.0 - i * 4.0)
                    } else {
                        if (i == 0) 196.0 else (184.0 - i * 4.0)
                    }
                    consumedSyllables = rawSpanCount
                } else if (charLen <= 3 && (!isShuangpin || hasIncompleteSyllable)) {
                    score = if (hasStrongContext && hasIncompleteSyllable) {
                        if (i == 0) 184.0 else (178.0 - i * 4.0)
                    } else {
                        val base = if (i == 0) 192.0 else (180.0 - i * 4.0)
                        base - 16.0
                    }
                    consumedSyllables = rawSpanCount
                } else {
                    continue
                }
            } else if (expectedChars >= 2) {
                val baseScore = when {
                    jianpinFallbackMode && rawSpanCount == 1 && singleValidShuangpin ->
                        if (i == 0) 174.0 else (166.0 - i * 4.0)
                    jianpinFallbackMode && rawSpanCount == 1 ->
                        if (i == 0) 186.0 else (176.0 - i * 4.0)
                    i == 0 -> 206.0
                    i == 1 -> 195.0
                    else -> 176.0 - i * 4.0
                }
                when {
                    charLen == expectedChars -> {
                        score = baseScore
                        consumedSyllables = rawSpanCount
                    }
                    charLen < expectedChars -> {
                        if (isShuangpin && jianpinFallbackMode) {
                            resolveShuangpinJianpinPartialSpans(spans, rawSpanCount, charLen)
                                ?: continue
                        }
                        // Neural (Qwen3) candidates decode the full current composing sequence;
                        // always consume all spans so committing an AI candidate never leaves stray pinyin.
                        score = baseScore - 55.0
                        consumedSyllables = rawSpanCount
                    }
                    charLen <= expectedChars + 3 -> {
                        // Keep unverified over-long continuations below exact-syllable-count candidates (<= 184.0)
                        val penalty = if (hasIncompleteSyllable) 24.0 else 34.0
                        score = (baseScore - penalty).coerceAtMost(184.0)
                        consumedSyllables = rawSpanCount
                    }
                    else -> continue
                }
            } else {
                score = if (i == 0) 205.0 else if (i == 1) 194.0 else 175.0 - i * 4.0
                consumedSyllables = rawSpanCount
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

    private fun triggerWarmupLocked(ptr: Long, modelPath: String, requestEpoch: Long) {
        if (warmupJob?.isActive == true) return
        val now = SystemClock.elapsedRealtime()
        if (lastWarmupElapsedMs != 0L && now - lastWarmupElapsedMs < WARMUP_COOLDOWN_MS) return

        warmupJob = scope.launch(engineDispatcher) {
            ensureActive()
            if (closed.get() || hibernated.get() || epochCounter.get() != requestEpoch) {
                return@launch
            }
            if (engineHandle.get() != ptr || !isModelFileReady(modelPath)) {
                return@launch
            }
            val warmed = runCatching { nativeWarmup(ptr, requestEpoch) }.getOrDefault(false)
            if (warmed) {
                synchronized(stateLock) {
                    if (!hibernated.get() && !closed.get()) {
                        lastWarmupElapsedMs = SystemClock.elapsedRealtime()
                    }
                }
            }
        }
    }

    /**
     * Immediately unloads Qwen3 GGUF weights + KV cache on the serialized engine lane.
     * Invoked from `NeximeInputMethodService.onFinishInputView()` and `onTrimMemory()`.
     */
    fun hibernate(reason: String = "ime_hidden") {
        hibernated.set(true)
        val sleepEpoch = cancelPendingInternal()
        val ptr = engineHandle.get()
        synchronized(stateLock) {
            lastWarmupElapsedMs = 0L
            sleepJob?.cancel()
            if (closed.get() || ptr == 0L || !isNativeLibraryLoaded) {
                sleepJob = null
                return
            }
            sleepJob = scope.launch(engineDispatcher) {
                if (closed.get() || !hibernated.get() || engineHandle.get() != ptr) {
                    return@launch
                }
                val slept = runCatching { nativeSleep(ptr, sleepEpoch) }.getOrDefault(false)
                Log.d(TAG, "Hibernated Qwen3 engine (reason=$reason, ok=$slept)")
            }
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

    private fun releaseEngineOnlyLocked() {
        cancelPendingInternal()
        synchronized(stateLock) {
            lastWarmupElapsedMs = 0L
            sleepJob?.cancel()
            sleepJob = null
        }
        val prev = engineHandle.getAndSet(0L)
        if (prev != 0L && isNativeLibraryLoaded) {
            nativeRelease(prev)
        }
    }

    override fun close() {
        synchronized(lifecycleLock) {
            closed.set(true)
            hibernated.set(true)
            releaseEngineOnlyLocked()
            scope.cancel()
        }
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
        lazyLoad: Boolean,
        initialEpoch: Long
    ): Long

    private external fun nativePredict(
        enginePtr: Long,
        ctx: String,
        pyRaw: String,
        scheme: String,
        topK: Int,
        useHybrid: Boolean,
        typoTolerant: Boolean,
        expectedEpoch: Long
    ): NativePredictResponse?

    private external fun nativeCancelCurrent(enginePtr: Long, minEpoch: Long)

    private external fun nativeWarmup(enginePtr: Long, expectedEpoch: Long): Boolean

    private external fun nativeSleep(enginePtr: Long, minEpoch: Long): Boolean

    private external fun nativeIsSleeping(enginePtr: Long): Boolean

    private external fun nativeRelease(enginePtr: Long)
}
