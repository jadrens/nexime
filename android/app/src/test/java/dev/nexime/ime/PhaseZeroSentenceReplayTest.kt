package dev.nexime.ime

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhaseZeroSentenceReplayTest {
    @Test
    fun replayProductionDictionary() {
        val path = System.getenv("NEXIME_SENTENCE_DICT")
        assumeTrue(!path.isNullOrEmpty())
        val dir = File(checkNotNull(path))
        val lexicon = AndroidPhaseZeroLexicon(
            sqliteFile = File(dir, "rime_base_words.sqlite"),
            singleCharsFile = File(dir, "single_chars.json"),
            customPhrasesFile = File(dir, "custom_phrases.json")
        )
        try {
            lexicon.awaitBackgroundLoadForTest(15_000)
            assertTrue(lexicon.hasBaseWordsTable && lexicon.singleCharsLoaded)
            val dev = Wave1UserSimulationFixesTest.everydayMicrosoftShuangpinExamples + listOf(
                "ni ng bh wo kl mf ma" to "你能帮我开门吗",
                "wo de ub ji kl ji le" to "我的手机开机了",
                "ta hl mz ii zk fj" to "他还没吃早饭",
                "jn tm bu ys uh bj" to "今天不用上班",
                "q; ba mi fj fh zl vo zi uh" to "请把米饭放在桌子上",
                "wo mf wj uh qy kj dm y;" to "我们晚上去看电影"
            )
            replay("dev", dev, lexicon)
            System.getenv("NEXIME_SENTENCE_HOLDOUT")?.let { report ->
                val rows = Regex("""^\| \d{2} \| (.*?) \| `([a-z; ]+)` \|""", RegexOption.MULTILINE)
                    .findAll(File(report).readText()).map { it.groupValues[2] to it.groupValues[1] }.toList()
                assertEquals(20, rows.size)
                replay("held-out", rows, lexicon)
            }
        } finally {
            lexicon.close()
        }
    }

    private fun replay(label: String, cases: List<Pair<String, String>>, lexicon: AndroidPhaseZeroLexicon) {
        val totals = Array(2) { IntArray(3) }
        for ((keys, expected) in cases) {
            val raw = keys.replace(" ", "")
            val expanded = ShuangpinDecoder.expandInputBySchema(raw, "microsoft")
            val original = lexicon.querySync(expanded, rawInput = raw, schemaId = "microsoft", limit = 200)
            val ordered = prioritizeCompleteChineseCandidates(original, expanded.spans.size)
            for ((i, list) in listOf(original, ordered).withIndex()) {
                val rank = list.indexOfFirst { it.text == expected && it.prefixSyllableCount(expanded.spans.size) == null } + 1
                if (rank == 1) totals[i][0]++
                if (rank in 1..5) totals[i][1]++
                if (list.none { it.text.codePoints().anyMatch { cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN } }) {
                    totals[i][2]++
                }
                println("PHASE0 ${label} ${if (i == 0) "score-order" else "complete-first"} $keys $expected rank=$rank top=${list.take(5).map { it.text }}")
            }
        }
        for ((i, counts) in totals.withIndex()) {
            println("PHASE0 $label ${if (i == 0) "score-order" else "complete-first"} top1=${counts[0]}/${cases.size} top5=${counts[1]}/${cases.size} noHan=${counts[2]}/${cases.size}")
        }
    }
}
