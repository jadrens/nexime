package dev.nexime.ime

import android.database.sqlite.SQLiteDatabase
import android.graphics.Rect as AndroidRect
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.AfterClass
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random
import java.util.zip.GZIPInputStream
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * Simulated Human UI Operation & Touch Ergonomics Benchmark Suite — Part 1 (Tasks 1–5).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w360dp-h780dp-xhdpi")
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class HumanUiSimulationPart1Test : HumanUiTestHarness() {

    // =========================================================================
    // Task 1 — High-Speed 80 WPM Multi-Touch Rollover Typing
    // =========================================================================

    @Test
    fun task01_highSpeed80WpmMultiTouchRolloverTyping() {
        val callbacks = RecordingKeyboardCallbacks()
        val uiState = baseUiState(schemaId = "quanpin", englishMode = true)
        composeRule.setContent {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.BottomCenter
            ) {
                NeximeImeRoot(state = uiState, callbacks = callbacks)
            }
        }
        composeRule.waitForIdle()

        val words = listOf(
            "hello", "world", "nihao", "beijing", "typing",
            "qwerty", "android", "keyboard", "nexime", "pinyin"
        )
        val keyCenters = renderedKeyCenters('a'..'z')
        val rng = Random(20260101L)
        val jitterPx = dpPx(1.8f)

        var exactWords = 0
        var totalExpectedChars = 0
        var exactOrderChars = 0
        var droppedChars = 0
        var duplicateChars = 0
        val wordDetails = mutableListOf<String>()

        for (word in words) {
            callbacks.reset()
            totalExpectedChars += word.length

            composeRule.onRoot().performTouchInput {
                var activePrevPid: Int? = null
                var activePrevChar: Char? = null
                var nextPid = 0

                for (idx in word.indices) {
                    val ch = word[idx]
                    val baseCenter = keyCenters[ch] ?: error("Missing key center for '$ch'")
                    val touchPos = Offset(
                        baseCenter.x + nextClampedGaussian(rng, jitterPx, jitterPx * 1.5f),
                        baseCenter.y + nextClampedGaussian(rng, jitterPx, jitterPx * 1.5f)
                    )

                    if (activePrevPid != null && activePrevChar == ch) {
                        // Same physical key repeated (e.g. 'l','l' in "hello"): quick lift then re-press
                        advanceEventTime(28L)
                        up(activePrevPid)
                        activePrevPid = null
                        advanceEventTime(22L)
                    }

                    val curPid = nextPid++
                    down(curPid, touchPos)

                    if (activePrevPid != null) {
                        // True 2-thumb rollover overlap (35..60ms while BOTH thumbs are held down)
                        val overlapMs = 35L + rng.nextInt(26).toLong()
                        advanceEventTime(overlapMs)
                        up(activePrevPid)
                    }

                    // Inter-keystroke burst delay before next thumb lands
                    val interKeyMs = 45L + rng.nextInt(30).toLong()
                    advanceEventTime(interKeyMs)
                    activePrevPid = curPid
                    activePrevChar = ch
                }

                if (activePrevPid != null) {
                    advanceEventTime(35L)
                    up(activePrevPid)
                }
            }
            composeRule.waitForIdle()

            val emitted = callbacks.typedChars.joinToString("")
            val isExact = emitted == word
            if (isExact) exactWords++
            if (emitted.length < word.length) droppedChars += (word.length - emitted.length)
            if (emitted.length > word.length) duplicateChars += (emitted.length - word.length)
            val minLen = min(word.length, emitted.length)
            var matchedPositions = 0
            for (i in 0 until minLen) {
                if (word[i] == emitted[i]) matchedPositions++
            }
            exactOrderChars += matchedPositions
            wordDetails.add("`$word` -> `$emitted` (${if (isExact) "OK" else "MISMATCH"})")
        }

        val orderAccPct = if (totalExpectedChars > 0) (exactOrderChars * 100.0) / totalExpectedChars else 0.0
        val wordAccPct = (exactWords * 100.0) / words.size
        val score = ((orderAccPct / 10.0) - droppedChars * 0.4 - duplicateChars * 0.4).coerceIn(0.0, 10.0)

        recordTaskResult(
            TaskScorecard(
                taskId = 1,
                title = "High-Speed 80 WPM Multi-Touch Rollover Typing",
                summaryMetrics = String.format(
                    Locale.US,
                    "CharOrder=%.1f%% (%d/%d), Words=%d/%d, Dropped=%d, Dups=%d",
                    orderAccPct, exactOrderChars, totalExpectedChars, exactWords, words.size, droppedChars, duplicateChars
                ),
                score = score,
                details = listOf(
                    "Words tested: ${words.size} (`$totalExpectedChars` keystrokes, 35–60ms overlapping two-thumb rollover)",
                    "Exact Word Match: $exactWords/${words.size} (${fmtPct(wordAccPct)})",
                    "Exact Character Order Accuracy: $exactOrderChars/$totalExpectedChars (${fmtPct(orderAccPct)})",
                    "Dropped Keystrokes: $droppedChars | Duplicate Keystrokes: $duplicateChars",
                    "Per-word trace: ${wordDetails.joinToString(", ")}"
                )
            )
        )
        assertTrue("Expected rollover typing to emit characters", exactOrderChars > 0)
    }

    // =========================================================================
    // Task 2 — Row 1 & Row 2 Vertical Flick-Up Precision Under Human Thumb Tremor
    // =========================================================================

    @Test
    fun task02_row1AndRow2VerticalFlickUpUnderThumbTremor() {
        val callbacks = RecordingKeyboardCallbacks()
        val uiState = baseUiState(schemaId = "quanpin", englishMode = false).copy(
            flickUpEnabled = true,
            glideTypingEnabled = true
        )
        composeRule.setContent {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.BottomCenter
            ) {
                NeximeImeRoot(state = uiState, callbacks = callbacks)
            }
        }
        composeRule.waitForIdle()

        val row1Keys = listOf('q', 'w', 'e', 'r', 't', 'y', 'u', 'i', 'o', 'p')
        val row1Expected = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")
        val row2Keys = listOf('a', 's', 'd', 'f', 'g', 'h', 'j', 'k', 'l')
        val row2ExpectedZh = listOf("@", "#", "$", "_", "&", "-", "+", "（", "）")

        val keyCenters = renderedKeyCenters(row1Keys + row2Keys)
        val rng = Random(20260202L)

        var totalFlicks = 0
        var correctFlicks = 0
        var falseGlides = 0
        val failures = mutableListOf<String>()

        fun performVerticalFlick(
            ch: Char,
            expectedSym: String,
            distanceDp: Float,
            tremorAmplitudeDp: Float,
            steps: Int,
            tag: String
        ) {
            totalFlicks++
            callbacks.reset()
            val start = keyCenters[ch] ?: error("Missing key '$ch'")
            val distPx = dpPx(distanceDp)
            val ampPx = dpPx(tremorAmplitudeDp)
            val phase = rng.nextDouble() * 2.0 * PI

            composeRule.onRoot().performTouchInput {
                down(0, start)
                for (s in 1..steps) {
                    val frac = s.toFloat() / steps.toFloat()
                    val sinWobble = (sin(frac * 2.0 * PI + phase) * ampPx * 0.72).toFloat()
                    val gaussWobble = nextClampedGaussian(rng, ampPx * 0.28f, ampPx * 0.4f)
                    val dx = (sinWobble + gaussWobble).coerceIn(-ampPx, ampPx)
                    val dy = -distPx * frac
                    moveTo(0, Offset(start.x + dx, start.y + dy), delayMillis = 14L)
                }
                advanceEventTime(14L)
                up(0)
            }
            composeRule.waitForIdle()

            val firedGlide = callbacks.glidePaths.isNotEmpty()
            val firedSym = callbacks.secondarySymbols.firstOrNull()
            if (firedGlide) falseGlides++

            if (firedSym == expectedSym && !firedGlide && callbacks.typedChars.isEmpty()) {
                correctFlicks++
            } else {
                failures.add(
                    "$tag('$ch' ${distanceDp.toInt()}dp): expected=`$expectedSym`, gotSym=`$firedSym`, " +
                        "typed=${callbacks.typedChars}, falseGlide=$firedGlide"
                )
            }
        }

        // 2A. All 9 Row 2 keys (a..l): 36dp straight up with ±3.5dp thumb tremor (crossing Row 1 seam)
        var r2Ok = 0
        row2Keys.forEachIndexed { idx, ch ->
            val before = correctFlicks
            performVerticalFlick(ch, row2ExpectedZh[idx], distanceDp = 36f, tremorAmplitudeDp = 3.5f, steps = 8, tag = "R2")
            if (correctFlicks > before) r2Ok++
        }

        // 2B. All 10 Row 1 keys (q..p): standard 42dp straight up with ±3.5dp tremor
        var r1StdOk = 0
        row1Keys.forEachIndexed { idx, ch ->
            val before = correctFlicks
            performVerticalFlick(ch, row1Expected[idx], distanceDp = 42f, tremorAmplitudeDp = 3.5f, steps = 8, tag = "R1-42")
            if (correctFlicks > before) r1StdOk++
        }

        // 2C. All 10 Row 1 keys (q..p): vigorous 85dp overshoot with ±3.8dp tremor
        var r1VigOk = 0
        row1Keys.forEachIndexed { idx, ch ->
            val before = correctFlicks
            performVerticalFlick(ch, row1Expected[idx], distanceDp = 85f, tremorAmplitudeDp = 3.8f, steps = 12, tag = "R1-85")
            if (correctFlicks > before) r1VigOk++
        }

        val flickAccPct = (correctFlicks * 100.0) / totalFlicks
        val falseGlidePct = (falseGlides * 100.0) / totalFlicks
        val score = ((flickAccPct / 10.0) - (falseGlidePct * 0.15)).coerceIn(0.0, 10.0)

        val detailLines = mutableListOf(
            "Row 2 (`a..l`, 36dp across Row 1 seam, ±3.5dp wobble): $r2Ok/${row2Keys.size}",
            "Row 1 (`q..p`, 42dp standard flick, ±3.5dp wobble): $r1StdOk/${row1Keys.size}",
            "Row 1 (`q..p`, 85dp vigorous overshoot, ±3.8dp wobble): $r1VigOk/${row1Keys.size}",
            "Overall Flick Commit Accuracy: $correctFlicks/$totalFlicks (${fmtPct(flickAccPct)})",
            "False-Glide Rate: $falseGlides/$totalFlicks (${fmtPct(falseGlidePct)})"
        )
        if (failures.isNotEmpty()) {
            detailLines.add("Misfires (${failures.size}): ${failures.joinToString("; ")}")
        }

        recordTaskResult(
            TaskScorecard(
                taskId = 2,
                title = "Row 1 & Row 2 Vertical Flick-Up Precision Under Thumb Tremor",
                summaryMetrics = String.format(
                    Locale.US,
                    "FlickAcc=%.1f%% (%d/%d), FalseGlide=%.1f%% (%d/%d)",
                    flickAccPct, correctFlicks, totalFlicks, falseGlidePct, falseGlides, totalFlicks
                ),
                score = score,
                details = detailLines
            )
        )
        assertTrue("Expected vertical flick benchmark to execute all 29 trials", totalFlicks == 29)
    }

    // =========================================================================
    // Task 3 — End-to-End Human Glide Typing Through Real Compose NeximePrimeLayer
    // =========================================================================

    @Test
    fun task03_endToEndHumanGlideTypingThroughComposePrimeLayer() {
        ensureGlideEnglishVocabularyLoaded()

        val callbacks = RecordingKeyboardCallbacks()
        var uiState by mutableStateOf(
            baseUiState(schemaId = "quanpin", englishMode = true).copy(
                glideTypingEnabled = true,
                flickUpEnabled = true
            )
        )
        composeRule.setContent {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.BottomCenter
            ) {
                NeximeImeRoot(state = uiState, callbacks = callbacks)
            }
        }
        composeRule.waitForIdle()

        val keyCenters = renderedKeyCenters('a'..'z')
        val rng = Random(20260303L)
        val jitterSigmaPx = dpPx(3.5f)

        val englishWords = listOf(
            "free", "sweet", "hurt", "loop", "kite", "old",
            "edge", "hello", "world", "people", "should", "thanks"
        )
        val pinyinTargets = listOf(
            "nihao" to "你好",
            "beijing" to "北京",
            "zhongguo" to "中国",
            "shanghai" to "上海",
            "women" to "我们",
            "xiexie" to "谢谢",
            "mingtian" to "明天",
            "jintian" to "今天"
        )

        var totalWords = 0
        var glideActivated = 0
        var flickHijacked = 0
        var top1Hits = 0
        var top3Hits = 0
        val traceLines = mutableListOf<String>()

        fun runGlideTrial(swipeWord: String, expectedWord: String, isEnglish: Boolean) {
            totalWords++
            callbacks.reset()
            val trajectory = buildHumanGlideTrajectory(swipeWord, keyCenters, rng, jitterSigmaPx)
            composeRule.onRoot().performTouchInput {
                down(0, trajectory.first())
                for (i in 1 until trajectory.size) {
                    moveTo(0, trajectory[i], delayMillis = 16L)
                }
                advanceEventTime(16L)
                up(0)
            }
            composeRule.waitForIdle()

            val emittedPath = callbacks.glidePaths.lastOrNull()
            if (emittedPath == null) {
                val hijackedByFlick = callbacks.secondarySymbols.isNotEmpty()
                if (hijackedByFlick) flickHijacked++
                traceLines.add(
                    "`$swipeWord` -> NO_GLIDE (flickHijack=$hijackedByFlick, syms=${callbacks.secondarySymbols}, chars=${callbacks.typedChars})"
                )
                return
            }

            glideActivated++
            val decoded = if (isEnglish) {
                GlideTypingEngine.decodeEnglish(emittedPath, limit = 8)
            } else {
                GlideTypingEngine.decodePinyin(emittedPath, limit = 8)
            }
            val top3 = decoded.take(3).map { it.word }
            val isTop1 = decoded.firstOrNull()?.word.equals(expectedWord, ignoreCase = isEnglish)
            val isTop3 = top3.any { it.equals(expectedWord, ignoreCase = isEnglish) }
            if (isTop1) top1Hits++
            if (isTop3) top3Hits++
            traceLines.add(
                "`$swipeWord` -> pts=${emittedPath.size}, top3=$top3 (${when {
                    isTop1 -> "TOP1"
                    isTop3 -> "TOP3"
                    else -> "MISS"
                }})"
            )
        }

        // 3A. 12 English words (including vertical-start free/sweet/hurt/loop/kite/old/edge)
        for (word in englishWords) {
            runGlideTrial(swipeWord = word, expectedWord = word, isEnglish = true)
        }

        // 3B. Switch to Chinese mode (`englishMode = false`) for 8 Pinyin words
        uiState = uiState.copy(englishMode = false)
        composeRule.waitForIdle()
        for ((py, hanzi) in pinyinTargets) {
            runGlideTrial(swipeWord = py, expectedWord = hanzi, isEnglish = false)
        }

        val activationPct = (glideActivated * 100.0) / totalWords
        val hijackPct = (flickHijacked * 100.0) / totalWords
        val top1Pct = (top1Hits * 100.0) / totalWords
        val top3Pct = (top3Hits * 100.0) / totalWords
        val score = (
            (activationPct / 100.0) * 3.5 +
                (top1Pct / 100.0) * 3.5 +
                (top3Pct / 100.0) * 3.0 -
                (hijackPct / 100.0) * 2.5
            ).coerceIn(0.0, 10.0)

        recordTaskResult(
            TaskScorecard(
                taskId = 3,
                title = "End-to-End Human Glide Typing Through Real Compose NeximePrimeLayer",
                summaryMetrics = String.format(
                    Locale.US,
                    "GlideAct=%.1f%%, FlickHijack=%.1f%%, Top1=%.1f%%, Top3=%.1f%%",
                    activationPct, hijackPct, top1Pct, top3Pct
                ),
                score = score,
                details = listOf(
                    "Vocabulary loaded: English=${GlideTypingEngine.englishVocabularySize}, Pinyin=${GlideTypingEngine.pinyinVocabularySize}",
                    "UI Glide Activation: $glideActivated/$totalWords (${fmtPct(activationPct)})",
                    "Flick-Hijack Rate: $flickHijacked/$totalWords (${fmtPct(hijackPct)})",
                    "End-to-End UI-to-Word Top-1: $top1Hits/$totalWords (${fmtPct(top1Pct)}) | Top-3: $top3Hits/$totalWords (${fmtPct(top3Pct)})"
                ) + traceLines
            )
        )
        assertTrue("Expected glide benchmark to run all 20 words", totalWords == 20)
    }

    // =========================================================================
    // Task 4 — Spacebar Cursor Trackpad & Backspace Swipe-Delete Ergonomics
    // =========================================================================

    @Test
    fun task04_spacebarCursorTrackpadAndBackspaceSwipeDelete() {
        val callbacks = RecordingKeyboardCallbacks()
        val uiState = baseUiState(schemaId = "quanpin", englishMode = false)
        composeRule.setContent {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.BottomCenter
            ) {
                NeximeImeRoot(state = uiState, callbacks = callbacks)
            }
        }
        composeRule.waitForIdle()

        val checks = mutableListOf<Pair<String, Boolean>>()

        // 4A. Spacebar trackpad: drag right 52dp in 6 steps (25ms each), then left 34dp, then release
        callbacks.reset()
        val rightDistPx = dpPx(52f)
        val leftDistPx = dpPx(34f)
        composeRule.onNodeWithContentDescription("空格").performTouchInput {
            val start = center
            down(0, start)
            for (s in 1..6) {
                val frac = s / 6f
                moveTo(0, Offset(start.x + rightDistPx * frac, start.y), delayMillis = 25L)
            }
            val rightPeakX = start.x + rightDistPx
            for (s in 1..5) {
                val frac = s / 5f
                moveTo(0, Offset(rightPeakX - leftDistPx * frac, start.y), delayMillis = 25L)
            }
            advanceEventTime(25L)
            up(0)
        }
        composeRule.waitForIdle()

        val rightSteps = callbacks.cursorMoves.filter { it > 0 }.sum()
        val leftSteps = callbacks.cursorMoves.filter { it < 0 }.sumOf { -it }
        val zeroSpaceCommitted = callbacks.spaceTaps == 0
        checks.add("Spacebar trackpad right >= 2 (actual=$rightSteps)" to (rightSteps >= 2))
        checks.add("Spacebar trackpad left >= 1 (actual=$leftSteps)" to (leftSteps >= 1))
        checks.add("Spacebar trackpad commits ZERO space (spaceTaps=${callbacks.spaceTaps})" to zeroSpaceCommitted)

        // 4B. Backspace swipe-delete commit: drag left 64dp smoothly & release
        callbacks.reset()
        val bsSwipeCommitPx = dpPx(64f)
        composeRule.onNodeWithContentDescription("删除").performTouchInput {
            val start = center
            down(0, start)
            for (s in 1..8) {
                val frac = s / 8f
                moveTo(0, Offset(start.x - bsSwipeCommitPx * frac, start.y), delayMillis = 20L)
            }
            advanceEventTime(20L)
            up(0)
        }
        composeRule.waitForIdle()

        val swipeUpdatesNonZero = callbacks.backspaceSwipeSteps.any { it > 0 }
        val swipeCommitted = callbacks.backspaceSwipeCommitted == 1
        val zeroPlainBsTapOnCommit = callbacks.backspaceTaps == 0
        checks.add("Backspace swipe-left 64dp fires update > 0 (steps=${callbacks.backspaceSwipeSteps})" to swipeUpdatesNonZero)
        checks.add("Backspace swipe-left 64dp fires commit (commits=${callbacks.backspaceSwipeCommitted})" to swipeCommitted)
        checks.add("Backspace swipe-left 64dp fires ZERO plain tap (taps=${callbacks.backspaceTaps})" to zeroPlainBsTapOnCommit)

        // 4C. Backspace swipe-delete cancel: swipe left 48dp then drag back right to start & release
        callbacks.reset()
        val bsCancelPx = dpPx(48f)
        composeRule.onNodeWithContentDescription("删除").performTouchInput {
            val start = center
            down(0, start)
            for (s in 1..6) {
                val frac = s / 6f
                moveTo(0, Offset(start.x - bsCancelPx * frac, start.y), delayMillis = 20L)
            }
            val leftPeakX = start.x - bsCancelPx
            for (s in 1..6) {
                val frac = s / 6f
                moveTo(0, Offset(leftPeakX + bsCancelPx * frac, start.y), delayMillis = 20L)
            }
            advanceEventTime(20L)
            up(0)
        }
        composeRule.waitForIdle()

        val cancelActivatedThenZeroed = callbacks.backspaceSwipeSteps.any { it > 0 } &&
            callbacks.backspaceSwipeSteps.lastOrNull() == 0 &&
            callbacks.backspaceSwipeCancelled >= 1
        val zeroCommitOnCancel = callbacks.backspaceSwipeCommitted == 0 && callbacks.backspaceTaps == 0
        checks.add("Backspace swipe-cancel returns steps->0 (steps=${callbacks.backspaceSwipeSteps}, cancels=${callbacks.backspaceSwipeCancelled})" to cancelActivatedThenZeroed)
        checks.add("Backspace swipe-cancel commits ZERO delete & ZERO tap" to zeroCommitOnCancel)

        val passedCount = checks.count { it.second }
        val accPct = (passedCount * 100.0) / checks.size
        val score = (accPct / 10.0).coerceIn(0.0, 10.0)

        recordTaskResult(
            TaskScorecard(
                taskId = 4,
                title = "Spacebar Cursor Trackpad & Backspace Swipe-Delete Ergonomics",
                summaryMetrics = String.format(
                    Locale.US,
                    "GestureAcc=%.1f%% (%d/%d), SpaceR=+%d/L=-%d, BsCommit=%d, BsCancel=%d",
                    accPct, passedCount, checks.size, rightSteps, leftSteps,
                    if (swipeCommitted) 1 else 0, if (cancelActivatedThenZeroed) 1 else 0
                ),
                score = score,
                details = checks.map { (desc, ok) -> "${if (ok) "[PASS]" else "[FAIL]"} $desc" }
            )
        )
        assertTrue("Expected Task 4 ergonomics checks to run", checks.size == 8)
    }

    // =========================================================================
    // Task 5 — T9 9-Key Human Typing, Digit Flick-Up & Punctuation Rail
    // =========================================================================

    @Test
    fun task05_t9NineKeyTypingDigitFlickUpAndPunctuationRail() {
        val callbacks = RecordingKeyboardCallbacks()
        val uiState = baseUiState(schemaId = "t9", englishMode = false).copy(
            layer = NeximeLayer.PRIME,
            flickUpEnabled = true
        )
        composeRule.setContent {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.BottomCenter
            ) {
                NeximeImeRoot(state = uiState, callbacks = callbacks)
            }
        }
        composeRule.waitForIdle()

        val t9CdByDigit = mapOf(
            '2' to "2 ABC",
            '4' to "4 GHI",
            '5' to "5 JKL",
            '6' to "6 MNO"
        )
        val checks = mutableListOf<Pair<String, Boolean>>()

        // 5A. Tap T9 sequence 6, 4, 4, 2, 6 (你好)
        val targetSeq = listOf('6', '4', '4', '2', '6')
        for (digit in targetSeq) {
            val cd = t9CdByDigit[digit]!!
            composeRule.onNodeWithContentDescription(cd).performTouchInput {
                down(0, center)
                advanceEventTime(42L)
                up(0)
            }
            composeRule.waitForIdle()
        }
        val tapMatch = callbacks.t9Digits == targetSeq
        checks.add("T9 tap sequence 6-4-4-2-6 (got=${callbacks.t9Digits.joinToString("")})" to tapMatch)

        // 5B. Flick-up digit '5' (34dp upward drag -> expects "5" secondary symbol, no extra digit tap)
        val t9CountBeforeFlick = callbacks.t9Digits.size
        val flickDistPx = dpPx(34f)
        composeRule.onNodeWithContentDescription("5 JKL").performTouchInput {
            val start = center
            down(0, start)
            for (s in 1..6) {
                val frac = s / 6f
                moveTo(0, Offset(start.x, start.y - flickDistPx * frac), delayMillis = 18L)
            }
            advanceEventTime(18L)
            up(0)
        }
        composeRule.waitForIdle()

        val flickDigitOk = callbacks.secondarySymbols == listOf("5")
        val noSpuriousDigitTap = callbacks.t9Digits.size == t9CountBeforeFlick
        checks.add("T9 digit '5' 34dp flick-up emits \"5\" (got=${callbacks.secondarySymbols})" to flickDigitOk)
        checks.add("T9 digit '5' flick-up does NOT fire tap (deltaTaps=${callbacks.t9Digits.size - t9CountBeforeFlick})" to noSpuriousDigitTap)

        // 5C. Tap left punctuation rail '，' and '。' using exact leftmost rendered coordinates
        val commaPos = nodeCenterInRootLocal(hasContentDescription("，"), pickLeftmost = true)
        val periodPos = nodeCenterInRootLocal(hasContentDescription("。"), pickLeftmost = true)

        composeRule.onRoot().performTouchInput {
            down(0, commaPos)
            advanceEventTime(40L)
            up(0)
        }
        composeRule.waitForIdle()

        composeRule.onRoot().performTouchInput {
            down(0, periodPos)
            advanceEventTime(40L)
            up(0)
        }
        composeRule.waitForIdle()

        val puncCommaOk = "，" in callbacks.committedSymbols
        val puncPeriodOk = "。" in callbacks.committedSymbols
        checks.add("T9 punctuation rail tap '，' committed (got=${callbacks.committedSymbols})" to puncCommaOk)
        checks.add("T9 punctuation rail tap '。' committed (got=${callbacks.committedSymbols})" to puncPeriodOk)

        val passed = checks.count { it.second }
        val fidelityPct = (passed * 100.0) / checks.size
        val score = (fidelityPct / 10.0).coerceIn(0.0, 10.0)

        recordTaskResult(
            TaskScorecard(
                taskId = 5,
                title = "T9 9-Key Human Typing, Digit Flick-Up & Punctuation Rail",
                summaryMetrics = String.format(
                    Locale.US,
                    "Fidelity=%.1f%% (%d/%d), T9Seq=%s, Flick=%s, Rail=%s",
                    fidelityPct, passed, checks.size,
                    callbacks.t9Digits.joinToString(""),
                    callbacks.secondarySymbols.joinToString(","),
                    callbacks.committedSymbols.joinToString("")
                ),
                score = score,
                details = checks.map { (d, ok) -> "${if (ok) "[PASS]" else "[FAIL]"} $d" }
            )
        )
        assertTrue("Expected Task 5 checks to execute", checks.size == 5)
    }


    companion object {
        @JvmStatic
        @AfterClass
        fun writeBenchmarkReportAfterPart1() {
            HumanUiBenchmarkStore.writeBenchmarkReport()
        }
    }
}
