package dev.nexime.ime

import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.math.ceil
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhaseZeroSentenceReplayTest {
    @get:Rule
    val files = TemporaryFolder()

    private data class ReplayCase(val keyGroups: String, val target: String) {
        fun steps(): List<Pair<String, String>> {
            val groups = keyGroups.split(' ')
            require(groups.size == target.length && groups.all { it.isNotEmpty() }) { keyGroups }
            return buildList {
                var raw = ""
                groups.forEachIndexed { index, group ->
                    val expected = target.take(index + 1)
                    group.forEach { key ->
                        raw += key
                        add(raw to expected)
                    }
                }
            }
        }
    }

    private data class Suite(val label: String, val schema: String, val cases: List<ReplayCase>)

    private data class Metrics(
        val keys: Int,
        val top1Hits: Int,
        val top5Hits: Int,
        val transitions: Int,
        val changes: Int,
        val p95Ms: Double
    ) {
        val top1 get() = top1Hits.toDouble() / keys
        val top5 get() = top5Hits.toDouble() / keys
        val flicker get() = changes.toDouble() / transitions

        fun json() = JSONObject()
            .put("keys", keys).put("top1Hits", top1Hits).put("top5Hits", top5Hits)
            .put("transitions", transitions).put("changes", changes).put("p95Ms", p95Ms)
    }

    @Test
    fun replayProductionDictionary() {
        val assets = listOf("src/main/assets/dict", "app/src/main/assets/dict", "android/app/src/main/assets/dict")
            .map(::File).firstOrNull { it.isDirectory }
            ?: error("Missing committed Android dictionary assets")
        fun extract(name: String, compressed: Boolean = false): File = files.newFile(name).also { file ->
            File(assets, name + if (compressed) ".gz" else "").inputStream().use { asset ->
                val input = if (compressed) GZIPInputStream(asset) else asset
                input.use { stream -> file.outputStream().use { stream.copyTo(it) } }
            }
        }

        val sqlite = extract("rime_base_words.sqlite", compressed = true)
        val lexicon = AndroidPhaseZeroLexicon(
            sqliteFile = sqlite,
            singleCharsFile = extract("single_chars.json", compressed = true),
            customPhrasesFile = extract("custom_phrases.json")
        )
        val autocorrect = PhoneticAutocorrectAndNextWordEngine(sqlite, File(files.root, "user_dict.sqlite"))
        val worker = Executors.newSingleThreadExecutor()
        val results = try {
            lexicon.awaitBackgroundLoadForTest(120_000)
            assertTrue("Committed dictionary did not load",
                lexicon.hasBaseWordsTable && lexicon.singleCharsLoaded && lexicon.jianpinAndT9Loaded)
            worker.submit<Map<String, Metrics>> {
                val suites = suites()
                for (suite in suites) {
                    suite.cases.take(2).forEach { case ->
                        case.steps().forEach { (raw, _) -> candidates(suite, raw, lexicon, autocorrect) }
                    }
                }
                suites.associate { it.label to replay(it, lexicon, autocorrect) }
            }.get(5, TimeUnit.MINUTES)
        } finally {
            worker.shutdownNow()
            autocorrect.close()
            lexicon.close()
        }

        println("PHASE0 scheme         keys    Top-1    Top-5   flicker    p95 ms")
        results.forEach { (label, m) ->
            println(String.format(Locale.ROOT, "PHASE0 %-14s %4d %7.2f%% %7.2f%% %7.2f%% %9.2f",
                label, m.keys, m.top1 * 100, m.top5 * 100, m.flicker * 100, m.p95Ms))
        }

        val output = System.getenv("NEXIME_REPLAY_BASELINE_OUT")
        if (!output.isNullOrBlank()) {
            val json = JSONObject()
            results.forEach { (label, m) -> json.put(label, m.json()) }
            File(output).writeText(json.toString(2) + "\n")
        } else {
            val baseline = checkNotNull(javaClass.getResourceAsStream("/phase-zero-replay-baseline.json")) {
                "Missing phase-zero-replay-baseline.json"
            }.bufferedReader().use { JSONObject(it.readText()) }
            assertEquals(baseline.keys().asSequence().toSet(), results.keys)
            val regressions = buildList {
                results.forEach { (label, actual) ->
                    val row = baseline.getJSONObject(label)
                    val prior = Metrics(row.getInt("keys"), row.getInt("top1Hits"), row.getInt("top5Hits"),
                        row.getInt("transitions"), row.getInt("changes"), row.getDouble("p95Ms"))
                    assertEquals("$label baseline key count", prior.keys, actual.keys)
                    assertEquals("$label baseline transition count", prior.transitions, actual.transitions)
                    val latencyLimit = maxOf(prior.p95Ms * 3, prior.p95Ms + 50)
                    if ((prior.top1Hits - actual.top1Hits) * 100 > actual.keys) {
                        add("$label Top-1: ${prior.top1} -> ${actual.top1}")
                    }
                    if ((prior.top5Hits - actual.top5Hits) * 100 > actual.keys) {
                        add("$label Top-5: ${prior.top5} -> ${actual.top5}")
                    }
                    if (actual.changes > prior.changes) {
                        add("$label flicker: ${prior.flicker} -> ${actual.flicker}")
                    }
                    if (actual.p95Ms > latencyLimit) add("$label p95: ${actual.p95Ms} ms > $latencyLimit ms")
                }
            }
            assertTrue(regressions.joinToString("\n"), regressions.isEmpty())
        }
    }

    private fun replay(
        suite: Suite,
        lexicon: AndroidPhaseZeroLexicon,
        autocorrect: PhoneticAutocorrectAndNextWordEngine
    ): Metrics {
        var top1 = 0
        var top5 = 0
        var transitions = 0
        var changes = 0
        val elapsed = mutableListOf<Long>()
        for (case in suite.cases) {
            val ranking = PrefixCandidateRanking()
            var previous: String? = null
            for ((index, step) in case.steps().withIndex()) {
                val (raw, expected) = step
                val start = System.nanoTime()
                val list = ranking.rank(candidates(suite, raw, lexicon, autocorrect), raw, suite.schema, index.toLong())
                val ns = System.nanoTime() - start
                elapsed.add(ns)
                val top = list.firstOrNull()?.text
                val rank = list.take(5).indexOfFirst { it.text == expected } + 1
                if (rank == 1) top1++
                if (rank > 0) top5++
                if (index > 0) {
                    transitions++
                    if (top != previous) changes++
                }
                previous = top
                println("PHASE0_KEY ${suite.label} ${case.target} $raw expected=$expected rank=$rank first=$top ns=$ns")
            }
        }
        elapsed.sort()
        val p95Ms = elapsed[ceil(elapsed.size * 0.95).toInt() - 1] / 1_000_000.0
        return Metrics(elapsed.size, top1, top5, transitions, changes, p95Ms)
    }

    private fun candidates(
        suite: Suite,
        raw: String,
        lexicon: AndroidPhaseZeroLexicon,
        autocorrect: PhoneticAutocorrectAndNextWordEngine
    ): List<RichCandidate> {
        if (suite.schema == "t9") {
            val (parsed, hits) = lexicon.queryT9Sync(raw, lockedOptions = emptyList())
            return prioritizeCompleteChineseCandidates(hits, parsed.candidatePinyinPaths.firstOrNull().orEmpty().size)
        }
        val expanded = ShuangpinDecoder.expandInputBySchema(raw, suite.schema)
        val spans = expanded.spans.size
        val base = lexicon.querySync(expanded, rawInput = raw, schemaId = suite.schema,
            limit = if (spans <= 1) 1000 else 200)
        val existingWeight = when {
            base.any { it.consumedSyllables == spans &&
                (it.source == "lexicon_exact" || it.source == "custom_phrase") } -> 5000L
            base.any { it.consumedSyllables == spans && it.source == "sentence_dag" } -> 200L
            else -> 0L
        }
        val corrections = autocorrect.queryAutocorrect(raw, suite.schema, expanded, existingWeight, limit = 8)
        val ranked = if (corrections.isEmpty()) base else (corrections + base)
            .sortedByDescending { it.score }
            .distinctBy { it.text to (it.consumedSyllables?.let { count -> count in 1 until spans } == true) }
        return prioritizeCompleteChineseCandidates(ranked, spans)
    }

    private fun suites(): List<Suite> {
        fun cases(vararg rows: Pair<String, String>) = rows.map { (keys, text) -> ReplayCase(keys, text) }
        val quanpin = cases(
            "ni hao" to "你好", "bei jing" to "北京", "zhong guo" to "中国",
            "wo men qu gong yuan" to "我们去公园", "jin tian hen mang" to "今天很忙",
            "ming tian jian" to "明天见", "shi jian" to "时间", "shou ji" to "手机"
        )
        val shuangpin = Wave1UserSimulationFixesTest.everydayMicrosoftShuangpinExamples.map { (keys, text) ->
            ReplayCase(keys, text)
        } + cases(
            "ni ng bh wo kl mf ma" to "你能帮我开门吗",
            "wo de ub ji kl ji le" to "我的手机开机了",
            "ta hl mz ii zk fj" to "他还没吃早饭",
            "jn tm bu ys uh bj" to "今天不用上班",
            "q; ba mi fj fh zl vo zi uh" to "请把米饭放在桌子上",
            "wo mf wj uh qy kj dm y;" to "我们晚上去看电影"
        )
        val t9 = cases(
            "64 426" to "你好", "234 5464" to "北京", "94664 486" to "中国",
            "96 636 78 4664 9826" to "我们去公园", "546 8426 436 6264" to "今天很忙",
            "6464 8426 5426" to "明天见", "744 5426" to "时间", "7468 54" to "手机"
        )
        return listOf(
            Suite("quanpin", "quanpin", quanpin),
            Suite("shuangpin", "microsoft", shuangpin),
            Suite("t9", "t9", t9),
            Suite("typos", "quanpin", cases(
                "ni hap" to "你好", "shagn hai" to "上海", "zhogn guo" to "中国",
                "bei jng" to "北京", "wen tii" to "问题", "peng ypu" to "朋友"
            )),
            Suite("incomplete", "quanpin", cases(
                "ni h" to "你好", "bei jin" to "北京", "zhong g" to "中国",
                "ming t" to "明天", "sh j" to "时间", "b j" to "北京",
                "wo m" to "我们", "j t" to "今天"
            ))
        )
    }
}
