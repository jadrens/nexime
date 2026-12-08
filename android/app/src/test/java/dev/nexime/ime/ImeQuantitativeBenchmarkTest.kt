package dev.nexime.ime

import android.database.sqlite.SQLiteDatabase
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.Locale
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Comprehensive, honest, industrial-grade quantitative benchmark suite for NexIME Android
 * backed by the REAL production assets (`rime_base_words.sqlite.gz`, `single_chars.json.gz`,
 * `custom_phrases.json`) and REAL production engines:
 *
 * 1. English Glide Typing (150 words: Clean + Human Noisy Bezier/Tremor paths)
 * 2. Chinese Pinyin Glide Typing (100 words: Clean + Human Noisy paths; Hanzi & Pinyin-key metrics)
 * 3. English Autocorrect & Typo Tolerance (120 typos across 5 categories + 30 FP guard words)
 * 4. Chinese Input Intelligence (120 cases across 6 categories: Quanpin typos, Shuangpin,
 *    T9 + explicit `'`, 4-Char Idiom Jianpin, Places/Landmarks/Hot words, Mixed Terms & Anti-Hijack)
 * 5. Offline Handwriting 5-Stroke Recognition (30 everyday characters with noisy human strokes)
 *
 * Writes the consolidated baseline scorecard to `build/reports/nexime_quantitative_benchmark.md`
 * and prints every suite report to stdout without gating pass/fail on baseline accuracy targets.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class ImeQuantitativeBenchmarkTest : ImeBenchmarkFixtures() {

    private lateinit var runtimeEnv: BenchEnv

    @Before
    fun setUpEnv() {
        runtimeEnv = ensureInitialized()
    }

    // ==================== Benchmark 1: English Glide Typing (150 words) ====================

    @Test
    fun benchmark1_englishGlideTyping() {
        val words = ENGLISH_GLIDE_WORDS
        assertEquals("Expected exactly 150 distinct English glide words", 150, words.distinct().size)

        // Warmup JIT
        for (w in words.take(5)) {
            GlideTypingEngine.decodeEnglish(GlideTypingEngine.buildSyntheticPath(w), limit = 10)
        }

        val rng = Random(RNG_SEED)
        var cleanTop1 = 0
        var cleanTop3 = 0
        var cleanTop5 = 0
        var cleanMrrSum = 0.0
        val cleanLatNs = ArrayList<Long>(words.size)
        val cleanMisses = ArrayList<String>()

        var noisyTop1 = 0
        var noisyTop3 = 0
        var noisyTop5 = 0
        var noisyMrrSum = 0.0
        val noisyLatNs = ArrayList<Long>(words.size)
        val noisyMisses = ArrayList<String>()

        for (word in words) {
            // Clean synthetic path
            val cleanPath = GlideTypingEngine.buildSyntheticPath(word)
            val t0 = System.nanoTime()
            val cleanCands = GlideTypingEngine.decodeEnglish(cleanPath, limit = 10)
            val dtClean = System.nanoTime() - t0
            cleanLatNs.add(dtClean)

            val cleanRank = cleanCands.indexOfFirst { it.word.equals(word, ignoreCase = true) }
            if (cleanRank == 0) cleanTop1++
            if (cleanRank in 0..2) cleanTop3++
            if (cleanRank in 0..4) cleanTop5++
            if (cleanRank >= 0) cleanMrrSum += 1.0 / (cleanRank + 1)
            if (cleanRank != 0 && cleanMisses.size < 25) {
                val top3Str = cleanCands.take(3).joinToString(", ") { it.word }
                cleanMisses.add("`$word` -> [$top3Str]")
            }

            // Human noisy path (Bezier corner-rounding + endpoint offset + AR(1) tremor)
            val noisyPath = buildHumanNoisyGlidePath(
                word = word,
                rng = rng,
                jitterSigma = 0.18f,
                cornerRounding = 0.28f,
                endpointSigma = 0.14f
            )
            val t1 = System.nanoTime()
            val noisyCands = GlideTypingEngine.decodeEnglish(noisyPath, limit = 10)
            val dtNoisy = System.nanoTime() - t1
            noisyLatNs.add(dtNoisy)

            val noisyRank = noisyCands.indexOfFirst { it.word.equals(word, ignoreCase = true) }
            if (noisyRank == 0) noisyTop1++
            if (noisyRank in 0..2) noisyTop3++
            if (noisyRank in 0..4) noisyTop5++
            if (noisyRank >= 0) noisyMrrSum += 1.0 / (noisyRank + 1)
            if (noisyRank != 0 && noisyMisses.size < 25) {
                val top3Str = noisyCands.take(3).joinToString(", ") { it.word }
                noisyMisses.add("`$word` -> [$top3Str]")
            }
        }

        val cleanP50 = percentileMs(cleanLatNs, 50.0)
        val cleanP95 = percentileMs(cleanLatNs, 95.0)
        val noisyP50 = percentileMs(noisyLatNs, 50.0)
        val noisyP95 = percentileMs(noisyLatNs, 95.0)
        val cleanMrr = cleanMrrSum / words.size
        val noisyMrr = noisyMrrSum / words.size

        assertTrue("Clean p50 latency must be finite", cleanP50.isFinite() && cleanP50 >= 0.0)
        assertTrue("Noisy p95 latency must be finite", noisyP95.isFinite() && noisyP95 >= 0.0)

        val md = buildString {
            appendLine("## Benchmark 1 — English Glide Typing (150 Words)")
            appendLine()
            appendLine("- **Vocabulary loaded**: ${GlideTypingEngine.englishVocabularySize} English templates (top 15,000 `en_words`)")
            appendLine("- **Human noise model**: `jitterSigma=0.18`, `cornerRounding=0.28`, `endpointSigma=0.14`, seed=`$RNG_SEED`")
            appendLine()
            appendLine("| Path Mode | Top-1 | Top-3 | Top-5 | MRR | p50 (ms) | p95 (ms) |")
            appendLine("|---|---:|---:|---:|---:|---:|---:|")
            appendLine(
                "| Clean Path | ${pct(cleanTop1, words.size)} ($cleanTop1/${words.size}) | " +
                    "${pct(cleanTop3, words.size)} ($cleanTop3/${words.size}) | " +
                    "${pct(cleanTop5, words.size)} ($cleanTop5/${words.size}) | " +
                    "${fmt4(cleanMrr)} | ${fmt3(cleanP50)} | ${fmt3(cleanP95)} |"
            )
            appendLine(
                "| Human Noisy Path | ${pct(noisyTop1, words.size)} ($noisyTop1/${words.size}) | " +
                    "${pct(noisyTop3, words.size)} ($noisyTop3/${words.size}) | " +
                    "${pct(noisyTop5, words.size)} ($noisyTop5/${words.size}) | " +
                    "${fmt4(noisyMrr)} | ${fmt3(noisyP50)} | ${fmt3(noisyP95)} |"
            )
            appendLine()
            appendLine("### Top-1 Misses — Clean Path (up to 25, total ${words.size - cleanTop1})")
            if (cleanMisses.isEmpty()) {
                appendLine("- *(None)*")
            } else {
                cleanMisses.forEach { appendLine("- $it") }
            }
            appendLine()
            appendLine("### Top-1 Misses — Human Noisy Path (up to 25, total ${words.size - noisyTop1})")
            if (noisyMisses.isEmpty()) {
                appendLine("- *(None)*")
            } else {
                noisyMisses.forEach { appendLine("- $it") }
            }
            appendLine()
        }

        recordSection(
            key = "1_english_glide",
            summaryRow = "| 1. English Glide (150w) | Clean Top-1 ${pct(cleanTop1, words.size)}, Top-3 ${pct(cleanTop3, words.size)} / Noisy Top-1 ${pct(noisyTop1, words.size)}, Top-3 ${pct(noisyTop3, words.size)} | Noisy MRR ${fmt4(noisyMrr)} | ${fmt3(noisyP50)} / ${fmt3(noisyP95)} ms |",
            markdown = md
        )
    }

    // ==================== Benchmark 2: Chinese Pinyin Glide Typing (100 words) ====================

    @Test
    fun benchmark2_chinesePinyinGlideTyping() {
        val pairs = PINYIN_GLIDE_WORDS
        assertEquals("Expected exactly 100 distinct Pinyin glide words", 100, pairs.map { it.first to it.second }.distinct().size)

        // Warmup JIT
        for ((py, _) in pairs.take(5)) {
            GlideTypingEngine.decodePinyin(GlideTypingEngine.buildSyntheticPath(py), limit = 10)
        }

        val rng = Random(RNG_SEED + 101L)

        var cleanCombTop1 = 0
        var cleanCombTop3 = 0
        var cleanCombTop5 = 0
        var cleanCombMrr = 0.0
        var cleanHanziTop1 = 0
        var cleanHanziTop3 = 0
        var cleanPyTop1 = 0
        var cleanPyTop3 = 0
        val cleanLatNs = ArrayList<Long>(pairs.size)
        val cleanMisses = ArrayList<String>()

        var noisyCombTop1 = 0
        var noisyCombTop3 = 0
        var noisyCombTop5 = 0
        var noisyCombMrr = 0.0
        var noisyHanziTop1 = 0
        var noisyHanziTop3 = 0
        var noisyPyTop1 = 0
        var noisyPyTop3 = 0
        val noisyLatNs = ArrayList<Long>(pairs.size)
        val noisyMisses = ArrayList<String>()

        for ((py, expectedHanzi) in pairs) {
            // Clean synthetic path
            val cleanPath = GlideTypingEngine.buildSyntheticPath(py)
            val t0 = System.nanoTime()
            val cleanCands = GlideTypingEngine.decodePinyin(cleanPath, limit = 10)
            cleanLatNs.add(System.nanoTime() - t0)

            val cHanziRank = cleanCands.indexOfFirst { it.word == expectedHanzi }
            val cPyRank = cleanCands.indexOfFirst { it.pinyin.equals(py, ignoreCase = true) }
            val cCombRank = cleanCands.indexOfFirst {
                it.word == expectedHanzi || it.pinyin.equals(py, ignoreCase = true)
            }
            if (cCombRank == 0) cleanCombTop1++
            if (cCombRank in 0..2) cleanCombTop3++
            if (cCombRank in 0..4) cleanCombTop5++
            if (cCombRank >= 0) cleanCombMrr += 1.0 / (cCombRank + 1)
            if (cHanziRank == 0) cleanHanziTop1++
            if (cHanziRank in 0..2) cleanHanziTop3++
            if (cPyRank == 0) cleanPyTop1++
            if (cPyRank in 0..2) cleanPyTop3++
            if (cCombRank != 0 && cleanMisses.size < 20) {
                val top3Str = cleanCands.take(3).joinToString(", ") { "${it.word}(${it.pinyin})" }
                cleanMisses.add("`$py` / `$expectedHanzi` -> [$top3Str]")
            }

            // Human noisy path
            val noisyPath = buildHumanNoisyGlidePath(
                word = py,
                rng = rng,
                jitterSigma = 0.18f,
                cornerRounding = 0.28f,
                endpointSigma = 0.14f
            )
            val t1 = System.nanoTime()
            val noisyCands = GlideTypingEngine.decodePinyin(noisyPath, limit = 10)
            noisyLatNs.add(System.nanoTime() - t1)

            val nHanziRank = noisyCands.indexOfFirst { it.word == expectedHanzi }
            val nPyRank = noisyCands.indexOfFirst { it.pinyin.equals(py, ignoreCase = true) }
            val nCombRank = noisyCands.indexOfFirst {
                it.word == expectedHanzi || it.pinyin.equals(py, ignoreCase = true)
            }
            if (nCombRank == 0) noisyCombTop1++
            if (nCombRank in 0..2) noisyCombTop3++
            if (nCombRank in 0..4) noisyCombTop5++
            if (nCombRank >= 0) noisyCombMrr += 1.0 / (nCombRank + 1)
            if (nHanziRank == 0) noisyHanziTop1++
            if (nHanziRank in 0..2) noisyHanziTop3++
            if (nPyRank == 0) noisyPyTop1++
            if (nPyRank in 0..2) noisyPyTop3++
            if (nCombRank != 0 && noisyMisses.size < 20) {
                val top3Str = noisyCands.take(3).joinToString(", ") { "${it.word}(${it.pinyin})" }
                noisyMisses.add("`$py` / `$expectedHanzi` -> [$top3Str]")
            }
        }

        val n = pairs.size
        val cleanP50 = percentileMs(cleanLatNs, 50.0)
        val cleanP95 = percentileMs(cleanLatNs, 95.0)
        val noisyP50 = percentileMs(noisyLatNs, 50.0)
        val noisyP95 = percentileMs(noisyLatNs, 95.0)
        val cleanMrr = cleanCombMrr / n
        val noisyMrr = noisyCombMrr / n

        assertTrue("Pinyin glide p50 latency must be finite", cleanP50.isFinite() && noisyP95.isFinite())

        val md = buildString {
            appendLine("## Benchmark 2 — Chinese Pinyin Glide Typing (100 Words)")
            appendLine()
            appendLine("- **Vocabulary loaded**: ${GlideTypingEngine.pinyinVocabularySize} Pinyin templates (top 12,500 `base_words` + 400+ syllables)")
            appendLine("- **Match rule**: Combined match = `cand.word == expectedHanzi || cand.pinyin == expectedPinyin`; Hanzi-exact and Pinyin-key reported separately.")
            appendLine()
            appendLine("| Path Mode | Combined Top-1 | Combined Top-3 | Combined Top-5 | Combined MRR | Hanzi Top-1 / Top-3 | Pinyin-Key Top-1 / Top-3 | p50 / p95 (ms) |")
            appendLine("|---|---:|---:|---:|---:|---:|---:|---:|")
            appendLine(
                "| Clean Path | ${pct(cleanCombTop1, n)} ($cleanCombTop1/$n) | " +
                    "${pct(cleanCombTop3, n)} ($cleanCombTop3/$n) | " +
                    "${pct(cleanCombTop5, n)} ($cleanCombTop5/$n) | " +
                    "${fmt4(cleanMrr)} | " +
                    "${pct(cleanHanziTop1, n)} / ${pct(cleanHanziTop3, n)} | " +
                    "${pct(cleanPyTop1, n)} / ${pct(cleanPyTop3, n)} | " +
                    "${fmt3(cleanP50)} / ${fmt3(cleanP95)} |"
            )
            appendLine(
                "| Human Noisy Path | ${pct(noisyCombTop1, n)} ($noisyCombTop1/$n) | " +
                    "${pct(noisyCombTop3, n)} ($noisyCombTop3/$n) | " +
                    "${pct(noisyCombTop5, n)} ($noisyCombTop5/$n) | " +
                    "${fmt4(noisyMrr)} | " +
                    "${pct(noisyHanziTop1, n)} / ${pct(noisyHanziTop3, n)} | " +
                    "${pct(noisyPyTop1, n)} / ${pct(noisyPyTop3, n)} | " +
                    "${fmt3(noisyP50)} / ${fmt3(noisyP95)} |"
            )
            appendLine()
            appendLine("### Combined Top-1 Misses — Clean Path (up to 20, total ${n - cleanCombTop1})")
            if (cleanMisses.isEmpty()) {
                appendLine("- *(None)*")
            } else {
                cleanMisses.forEach { appendLine("- $it") }
            }
            appendLine()
            appendLine("### Combined Top-1 Misses — Human Noisy Path (up to 20, total ${n - noisyCombTop1})")
            if (noisyMisses.isEmpty()) {
                appendLine("- *(None)*")
            } else {
                noisyMisses.forEach { appendLine("- $it") }
            }
            appendLine()
        }

        recordSection(
            key = "2_pinyin_glide",
            summaryRow = "| 2. Pinyin Glide (100w) | Clean Comb Top-1 ${pct(cleanCombTop1, n)} (Hanzi ${pct(cleanHanziTop1, n)}) / Noisy Comb Top-1 ${pct(noisyCombTop1, n)} (Hanzi ${pct(noisyHanziTop1, n)}) | Noisy MRR ${fmt4(noisyMrr)} | ${fmt3(noisyP50)} / ${fmt3(noisyP95)} ms |",
            markdown = md
        )
    }

    // ==================== Benchmark 3: English Autocorrect & Typo Tolerance (120 + 30) ====================

    @Test
    fun benchmark3_englishAutocorrectAndTypoTolerance() {
        val typoCases = ENGLISH_TYPO_CASES
        val fpWords = ENGLISH_FP_GUARD_WORDS
        assertEquals("Expected exactly 120 English typo cases", 120, typoCases.size)
        assertEquals("Expected exactly 30 English FP guard words", 30, fpWords.size)

        val engine = runtimeEnv.wubiEngine
        // Warmup
        engine.queryEnglish("teh", prevWord = "", limit = 16, typoTolerant = true, suppressAutocorrect = false)
        engine.queryEnglish("world", prevWord = "", limit = 16, typoTolerant = true, suppressAutocorrect = false)

        val latNs = ArrayList<Long>(typoCases.size + fpWords.size)
        val categories = listOf(
            "Transpositions",
            "Fat-Finger Adjacent",
            "Omissions & Double-Letter",
            "Extra Insertions",
            "Contractions"
        )
        val catTotal = LinkedHashMap<String, Int>()
        val catTop1 = LinkedHashMap<String, Int>()
        val catTop3 = LinkedHashMap<String, Int>()
        val catAutoCommit = LinkedHashMap<String, Int>()
        for (c in categories) {
            catTotal[c] = 0
            catTop1[c] = 0
            catTop3[c] = 0
            catAutoCommit[c] = 0
        }

        var overallTop1 = 0
        var overallTop3 = 0
        var overallAutoCommit = 0
        val misses = ArrayList<String>()

        for (tc in typoCases) {
            val t0 = System.nanoTime()
            val cands = engine.queryEnglish(
                rawPrefix = tc.input,
                prevWord = "",
                limit = 16,
                typoTolerant = true,
                suppressAutocorrect = false
            )
            latNs.add(System.nanoTime() - t0)

            catTotal[tc.category] = catTotal.getValue(tc.category) + 1
            val rank = cands.indexOfFirst { it.text.equals(tc.expected, ignoreCase = true) }
            val top0 = cands.firstOrNull()
            val isAutoCommitTop1 = rank == 0 &&
                top0 != null &&
                (top0.source == "en_autocorrect" || top0.source == "en_contraction")

            if (rank == 0) {
                overallTop1++
                catTop1[tc.category] = catTop1.getValue(tc.category) + 1
            }
            if (rank in 0..2) {
                overallTop3++
                catTop3[tc.category] = catTop3.getValue(tc.category) + 1
            }
            if (isAutoCommitTop1) {
                overallAutoCommit++
                catAutoCommit[tc.category] = catAutoCommit.getValue(tc.category) + 1
            }
            if (rank != 0 || !isAutoCommitTop1) {
                val top3Str = cands.take(3).joinToString(", ") { "${it.text}(${it.source})" }
                val tag = if (rank == 0) "NOT_AUTO_COMMIT" else if (rank in 1..2) "RANK_${rank + 1}" else "MISS"
                misses.add("[${tc.category}][$tag] `${tc.input}` -> expected `${tc.expected}`, got [$top3Str]")
            }
        }

        // False-Positive Valid / Tech / Slang Guard (30 words)
        var fpCorrupted = 0
        val fpList = ArrayList<String>()
        for (word in fpWords) {
            val t0 = System.nanoTime()
            val cands = engine.queryEnglish(
                rawPrefix = word,
                prevWord = "",
                limit = 16,
                typoTolerant = true,
                suppressAutocorrect = false
            )
            latNs.add(System.nanoTime() - t0)

            val top0 = cands.firstOrNull()
            val corrupted = top0 == null ||
                !top0.text.equals(word, ignoreCase = true) ||
                top0.source == "en_autocorrect" ||
                top0.source == "en_contraction"
            if (corrupted) {
                fpCorrupted++
                val top3Str = cands.take(3).joinToString(", ") { "${it.text}(${it.source})" }
                fpList.add("`$word` -> corrupted to [$top3Str]")
            }
        }

        val p50 = percentileMs(latNs, 50.0)
        val p95 = percentileMs(latNs, 95.0)
        assertTrue("English autocorrect latencies must be finite", p50.isFinite() && p95.isFinite())

        val md = buildString {
            appendLine("## Benchmark 3 — English Autocorrect & Typo Tolerance (120 Typos + 30 FP Guard)")
            appendLine()
            appendLine("- **Engine**: Real `WubiAndEnglishEngine.queryEnglish(..., limit = 16, typoTolerant = true, suppressAutocorrect = false)` backed by `en_words` (${runtimeEnv.enWordsRows} rows) + SymSpell index")
            appendLine("- **Latency**: p50 = `${fmt3(p50)} ms`, p95 = `${fmt3(p95)} ms`")
            appendLine()
            appendLine("| Category | Count | Top-1 | Top-3 | Auto-Commit Eligible Top-1 |")
            appendLine("|---|---:|---:|---:|---:|")
            for (c in categories) {
                val tot = catTotal.getValue(c)
                val t1 = catTop1.getValue(c)
                val t3 = catTop3.getValue(c)
                val ac = catAutoCommit.getValue(c)
                appendLine("| $c | $tot | ${pct(t1, tot)} ($t1/$tot) | ${pct(t3, tot)} ($t3/$tot) | ${pct(ac, tot)} ($ac/$tot) |")
            }
            appendLine(
                "| **Overall Correction (120 typos)** | **120** | **${pct(overallTop1, 120)} ($overallTop1/120)** | " +
                    "**${pct(overallTop3, 120)} ($overallTop3/120)** | **${pct(overallAutoCommit, 120)} ($overallAutoCommit/120)** |"
            )
            appendLine(
                "| **False-Positive Guard (30 valid/tech/slang)** | **30** | " +
                    "Preserved: **${pct(30 - fpCorrupted, 30)} (${30 - fpCorrupted}/30)** | " +
                    "FP Corruption Rate: **${pct(fpCorrupted, 30)} ($fpCorrupted/30)** | — |"
            )
            appendLine()
            appendLine("### All Correction Misses / Non-AutoCommit (${misses.size})")
            if (misses.isEmpty()) {
                appendLine("- *(None)*")
            } else {
                misses.forEach { appendLine("- $it") }
            }
            appendLine()
            appendLine("### All False-Positive Corruptions (${fpList.size})")
            if (fpList.isEmpty()) {
                appendLine("- *(None)*")
            } else {
                fpList.forEach { appendLine("- $it") }
            }
            appendLine()
        }

        recordSection(
            key = "3_english_autocorrect",
            summaryRow = "| 3. English Autocorrect (120+30) | Top-1 ${pct(overallTop1, 120)}, Top-3 ${pct(overallTop3, 120)}, AutoCommit ${pct(overallAutoCommit, 120)} | FP Corrupt ${pct(fpCorrupted, 30)} ($fpCorrupted/30) | ${fmt3(p50)} / ${fmt3(p95)} ms |",
            markdown = md
        )
    }

    // ==================== Benchmark 4: Chinese Input Intelligence (120 cases across 6 categories) ====================

    @Test
    fun benchmark4_chineseInputIntelligence() {
        val cases = buildChineseIntelligenceCases()
        assertEquals("Expected exactly 120 Chinese intelligence cases", 120, cases.size)

        // Warmup
        queryChinesePipeline("nihao", "quanpin")
        runtimeEnv.lexicon.queryT9Sync("64426")

        val orderedCats = listOf(
            "(a) Quanpin Typos",
            "(b) Xiaohe & MS Shuangpin + Anti-Hijack",
            "(c) T9 Disambiguation + Explicit '",
            "(d) 4-Char Idiom Jianpin",
            "(e) Places, Landmarks & Hot Words",
            "(f-pos) Mixed Terms Positive",
            "(f-neg) Mixed Terms Anti-Hijack"
        )
        val catTotal = LinkedHashMap<String, Int>()
        val catTop1 = LinkedHashMap<String, Int>()
        val catTop3 = LinkedHashMap<String, Int>()
        val catLatNs = LinkedHashMap<String, ArrayList<Long>>()
        for (c in orderedCats) {
            catTotal[c] = 0
            catTop1[c] = 0
            catTop3[c] = 0
            catLatNs[c] = ArrayList()
        }

        val allLatNs = ArrayList<Long>(cases.size)
        val misses = ArrayList<String>()
        var overallTop1 = 0
        var overallTop3 = 0
        var antiHijackTotal = 0
        var antiHijackClean = 0

        for (tc in cases) {
            val t0 = System.nanoTime()
            val cands = if (tc.schemaId == "t9") {
                runtimeEnv.lexicon.queryT9Sync(digits = tc.input, maxResults = 60).second
            } else {
                queryChinesePipeline(
                    rawInput = tc.input,
                    schemaId = tc.schemaId,
                    prevChar = tc.prevChar
                )
            }
            val dt = System.nanoTime() - t0
            allLatNs.add(dt)
            catLatNs.getValue(tc.category).add(dt)
            catTotal[tc.category] = catTotal.getValue(tc.category) + 1

            val rank = cands.indexOfFirst { it.text == tc.expected }
            val hitTop1 = if (tc.expectRank2) {
                cands.getOrNull(1)?.text == tc.expected
            } else {
                rank == 0
            }
            val hitTop3 = rank in 0..2

            if (hitTop1) {
                overallTop1++
                catTop1[tc.category] = catTop1.getValue(tc.category) + 1
            }
            if (hitTop3) {
                overallTop3++
                catTop3[tc.category] = catTop3.getValue(tc.category) + 1
            }

            if (tc.isAntiHijackNegative) {
                antiHijackTotal++
                val top0 = cands.firstOrNull()
                val hijacked = top0 == null ||
                    top0.source == "smart_mixed" ||
                    top0.text.any { it in 'A'..'Z' || it in 'a'..'z' }
                if (!hijacked) {
                    antiHijackClean++
                }
            }

            if (!hitTop1) {
                val top3Str = cands.take(3).joinToString(", ") { "${it.text}(${it.source})" }
                val prevInfo = tc.prevChar?.let { " prev='$it'" }.orEmpty()
                val targetLabel = if (tc.expectRank2) "${tc.expected}@#2" else tc.expected
                misses.add("[${tc.category}] (${tc.schemaId}$prevInfo) `${tc.input}` -> expected `$targetLabel`, got [$top3Str]")
            }
        }

        val p50 = percentileMs(allLatNs, 50.0)
        val p95 = percentileMs(allLatNs, 95.0)
        assertTrue("Chinese intelligence latencies must be finite", p50.isFinite() && p95.isFinite())

        val md = buildString {
            appendLine("## Benchmark 4 — Chinese Input Intelligence (120 Cases Across 6 Categories)")
            appendLine()
            appendLine("- **Pipeline**: Production `AndroidPhaseZeroLexicon.querySync` + `PhoneticAutocorrectAndNextWordEngine.queryAutocorrect` + `NeximeMixedTermsEngine.queryMixedTerms` merged via `NeximeInputMethodService.mergeAndRankCandidates` (and `queryT9Sync` for T9).")
            appendLine("- **Overall Latency**: p50 = `${fmt3(p50)} ms`, p95 = `${fmt3(p95)} ms`")
            appendLine("- **Anti-Hijack Accuracy** (no mixed-term / ASCII hijack at #1 across ${antiHijackTotal} negative guards): **${pct(antiHijackClean, antiHijackTotal)} ($antiHijackClean/$antiHijackTotal)**")
            appendLine()
            appendLine("| Category | Count | Top-1 | Top-3 | p50 (ms) | p95 (ms) |")
            appendLine("|---|---:|---:|---:|---:|---:|")
            for (c in orderedCats) {
                val tot = catTotal.getValue(c)
                val t1 = catTop1.getValue(c)
                val t3 = catTop3.getValue(c)
                val lats = catLatNs.getValue(c)
                appendLine(
                    "| $c | $tot | ${pct(t1, tot)} ($t1/$tot) | ${pct(t3, tot)} ($t3/$tot) | " +
                        "${fmt3(percentileMs(lats, 50.0))} | ${fmt3(percentileMs(lats, 95.0))} |"
                )
            }
            appendLine(
                "| **Overall (120 cases)** | **120** | **${pct(overallTop1, 120)} ($overallTop1/120)** | " +
                    "**${pct(overallTop3, 120)} ($overallTop3/120)** | **${fmt3(p50)}** | **${fmt3(p95)}** |"
            )
            appendLine()
            appendLine("### All Top-1 Misses (${misses.size})")
            if (misses.isEmpty()) {
                appendLine("- *(None)*")
            } else {
                misses.forEach { appendLine("- $it") }
            }
            appendLine()
        }

        recordSection(
            key = "4_chinese_intelligence",
            summaryRow = "| 4. Chinese Intelligence (120c) | Top-1 ${pct(overallTop1, 120)}, Top-3 ${pct(overallTop3, 120)} | Anti-Hijack ${pct(antiHijackClean, antiHijackTotal)} ($antiHijackClean/$antiHijackTotal) | ${fmt3(p50)} / ${fmt3(p95)} ms |",
            markdown = md
        )
    }

    // ==================== Benchmark 5: Handwriting 5-Stroke Recognition (30 characters) ====================

    @Test
    fun benchmark5_handwritingFiveStrokeRecognition() {
        val cases = buildHandwritingCases()
        assertEquals("Expected exactly 30 handwriting benchmark characters", 30, cases.size)

        val lexicon = runtimeEnv.lexicon
        val rng = Random(RNG_SEED + 505L)

        // Warmup
        HandwritingStrokeRecognizer.recognize(
            strokes = renderNoisyHandwritingStrokes(cases.first().strokeSpecs, Random(42L)),
            strokeLookup = { p, l -> lexicon.lookupCharStrokes(p, l) },
            exactStrokeCountLookup = { cnt, p, l -> lexicon.lookupCharStrokesNearCount(cnt, p, l) },
            toneLookup = { ch -> lexicon.lookupCharToneReadings(ch) }
        )

        var strokeExact = 0
        var top1 = 0
        var top5 = 0
        var top10 = 0
        var mrrSum = 0.0
        val latNs = ArrayList<Long>(cases.size)
        val misses = ArrayList<String>()

        for (hc in cases) {
            val strokes = renderNoisyHandwritingStrokes(hc.strokeSpecs, rng)
            val t0 = System.nanoTime()
            val classifiedCode = HandwritingStrokeRecognizer.strokesToCode(strokes)
            val cands = HandwritingStrokeRecognizer.recognize(
                strokes = strokes,
                strokeLookup = { p, l -> lexicon.lookupCharStrokes(p, l) },
                exactStrokeCountLookup = { cnt, p, l -> lexicon.lookupCharStrokesNearCount(cnt, p, l) },
                toneLookup = { ch -> lexicon.lookupCharToneReadings(ch) }
            )
            latNs.add(System.nanoTime() - t0)

            if (classifiedCode == hc.canonicalCode) strokeExact++
            val rank = cands.indexOfFirst { it.text == hc.ch }
            if (rank == 0) top1++
            if (rank in 0..4) top5++
            if (rank in 0..9) top10++
            if (rank >= 0) mrrSum += 1.0 / (rank + 1)

            if (rank != 0) {
                val top5Str = cands.take(5).joinToString(", ") { it.text }
                val rankTag = if (rank >= 0) "rank #${rank + 1}" else "not in top ${cands.size}"
                misses.add("`${hc.ch}` (canonical=`${hc.canonicalCode}`, classified=`$classifiedCode`, $rankTag) -> [$top5Str]")
            }
        }

        val n = cases.size
        val p50 = percentileMs(latNs, 50.0)
        val p95 = percentileMs(latNs, 95.0)
        val mrr = mrrSum / n
        assertTrue("Handwriting latencies must be finite", p50.isFinite() && p95.isFinite())

        val md = buildString {
            appendLine("## Benchmark 5 — Offline Handwriting 5-Stroke Recognition (30 Characters)")
            appendLine()
            appendLine("- **Canvas**: `300x200`, Gaussian stroke jitter `sigma=3.5px`, angle jitter `±6°`, natural curvature bow")
            appendLine("- **SQLite backing**: `char_strokes` (${runtimeEnv.charStrokesRows} rows) + `char_tones`")
            appendLine()
            appendLine("| Metric | Value |")
            appendLine("|---|---:|")
            appendLine("| Stroke Sequence Exact Classification | ${pct(strokeExact, n)} ($strokeExact/$n) |")
            appendLine("| Character Top-1 | ${pct(top1, n)} ($top1/$n) |")
            appendLine("| Character Top-5 | ${pct(top5, n)} ($top5/$n) |")
            appendLine("| Character Top-10 | ${pct(top10, n)} ($top10/$n) |")
            appendLine("| MRR | ${fmt4(mrr)} |")
            appendLine("| Latency p50 / p95 | ${fmt3(p50)} / ${fmt3(p95)} ms |")
            appendLine()
            appendLine("### Top-1 Misses (${misses.size})")
            if (misses.isEmpty()) {
                appendLine("- *(None)*")
            } else {
                misses.forEach { appendLine("- $it") }
            }
            appendLine()
        }

        recordSection(
            key = "5_handwriting",
            summaryRow = "| 5. Handwriting 5-Stroke (30ch) | Top-1 ${pct(top1, n)}, Top-5 ${pct(top5, n)}, Top-10 ${pct(top10, n)} | Stroke Exact ${pct(strokeExact, n)} | ${fmt3(p50)} / ${fmt3(p95)} ms |",
            markdown = md
        )
    }

    // ==================== Production-Mirrored Chinese Query Pipeline ====================

    private fun queryChinesePipeline(
        rawInput: String,
        schemaId: String,
        prevChar: Char? = null
    ): List<RichCandidate> {
        val lexicon = runtimeEnv.lexicon
        val phonetic = runtimeEnv.phoneticEngine
        val schema = ShuangpinDecoder.getSchema(schemaId)
        val expanded = ShuangpinDecoder.expandInputBySchema(rawInput, schemaId)
        val totalSpans = expanded.spans.size.coerceAtLeast(expanded.syllables.size)
        val totalSylCount = expanded.syllables.size

        val baseCands = lexicon.querySync(
            expanded = expanded,
            rawInput = rawInput,
            schemaId = schemaId,
            limit = 60,
            typoTolerant = true
        )

        val existingTopRawWeight = when {
            baseCands.any {
                it.consumedSyllables == totalSylCount &&
                    (it.source == "lexicon_exact" || it.source == "custom_phrase")
            } -> 5000L
            baseCands.any {
                it.consumedSyllables == totalSylCount && it.source == "sentence_dag"
            } -> 200L
            else -> 0L
        }

        val autoCands = if (expanded.auxFilter == null) {
            phonetic.queryAutocorrect(
                rawInput = rawInput,
                schemaId = schemaId,
                expanded = expanded,
                existingTopRawWeight = existingTopRawWeight,
                limit = 8
            )
        } else {
            emptyList()
        }

        val hasExactBaseWord = totalSylCount > 0 && baseCands.any {
            (it.consumedSyllables == null || it.consumedSyllables == totalSylCount) &&
                (it.source == "lexicon_exact" || it.source == "custom_phrase")
        }

        val mixedCands = if (
            expanded.auxFilter == null &&
            rawInput.length in 2..24 &&
            rawInput.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '\'' }
        ) {
            NeximeMixedTermsEngine.queryMixedTerms(
                rawInput = rawInput,
                prevChar = prevChar,
                isShuangpin = schema.type == SchemaType.SHUANGPIN,
                hasExactBaseWord = hasExactBaseWord
            ) { tail ->
                lexicon.querySync(
                    expanded = ShuangpinDecoder.expandInputBySchema(tail, "quanpin"),
                    rawInput = tail,
                    schemaId = "quanpin",
                    limit = 4
                )
            }.map { it.copy(consumedSyllables = totalSpans) }
        } else {
            emptyList()
        }

        val withAuto = mergeAndRankCandidates(baseCands, autoCands, totalSpans = totalSpans)
        return mergeAndRankCandidates(withAuto, mixedCands, totalSpans = totalSpans)
    }

    /**
     * Mirrors `NeximeInputMethodService.mergeAndRankCandidates` verbatim so Benchmark 4 reflects
     * production candidate ranking without modifying `src/main`.
     */
    private fun mergeAndRankCandidates(
        primary: List<RichCandidate>,
        secondary: List<RichCandidate>,
        totalSpans: Int
    ): List<RichCandidate> {
        val byKey = LinkedHashMap<Pair<String, Boolean>, RichCandidate>(primary.size + secondary.size + 8)
        for (cand in (secondary + primary)) {
            val consumed = cand.consumedSyllables
            val isPartial = totalSpans > 1 && consumed != null && consumed in 1 until totalSpans
            val key = cand.text to isPartial
            val prev = byKey[key]
            if (prev == null) {
                byKey[key] = cand
            } else {
                val winner = if (cand.score >= prev.score) cand else prev
                val runnerUp = if (winner === cand) prev else cand
                val hasUserAndQwen = (
                    (winner.source == "qwen_daemon" && runnerUp.source.startsWith("user_dict")) ||
                        (runnerUp.source == "qwen_daemon" && winner.source.startsWith("user_dict"))
                )
                val mergedSource = when {
                    winner.source == "qwen_daemon" || runnerUp.source == "qwen_daemon" -> "qwen_daemon"
                    winner.source == "user_dict" || runnerUp.source == "user_dict" -> "user_dict"
                    winner.source == "lexicon_acg" || runnerUp.source == "lexicon_acg" -> "lexicon_acg"
                    else -> winner.source
                }
                val synergyBonus = if (hasUserAndQwen) 8.0 else 0.0
                byKey[key] = winner.copy(
                    score = maxOf(cand.score, prev.score) + synergyBonus,
                    source = mergedSource,
                    comment = winner.comment.ifEmpty { runnerUp.comment },
                    consumedSyllables = if (isPartial) {
                        winner.consumedSyllables ?: runnerUp.consumedSyllables
                    } else {
                        winner.consumedSyllables
                    },
                    toneMask = winner.toneMask or runnerUp.toneMask,
                    strokeCount = if (winner.strokeCount > 0) winner.strokeCount else runnerUp.strokeCount
                )
            }
        }
        return byKey.values.sortedByDescending { it.score }
    }


    companion object {
        @JvmStatic
        @AfterClass
        fun tearDownEnv() {
            ImeBenchmarkStore.tearDownEnv()
        }
    }
}
