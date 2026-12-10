package dev.nexime.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class T9CorrectionReplayTest {
    private data class Sample(
        val text: String,
        val pinyin: String,
        val extra: String,
        val missing: String,
        val adjacent: String
    )

    private val samples = listOf(
        Sample("你好", "ni hao", "644426", "6446", "64456"),
        Sample("中国", "zhong guo", "946964486", "9464486", "94665486"),
        Sample("北京", "bei jing", "23455464", "234546", "2345564"),
        Sample("今天", "jin tian", "54688426", "546426", "5468425"),
        Sample("上海", "shang hai", "742764424", "7426442", "74264425"),
        Sample("明天", "ming tian", "646488426", "6464842", "64648425"),
        Sample("国家", "guo jia", "4865542", "48652", "486552"),
        Sample("公司", "gong si", "4666474", "46474", "466574")
    )

    @Test
    fun fixedSamples() {
        val lexicon = AndroidPhaseZeroLexicon(sqliteFile = null)
        try {
            lexicon.awaitBackgroundLoadForTest()
            val entries = samples.mapIndexed { index, sample ->
                AndroidPhaseZeroLexicon.T9IndexEntry(sample.text, 980_000.0 - index * 10_000, sample.pinyin.split(' '))
            }
            lexicon.setT9WordIndexForTest(entries.groupBy { T9PinyinEngine.wordToT9Digits(it.syls.joinToString("")) })
            val cases = mapOf<String, (Sample) -> String>(
                "correct" to { T9PinyinEngine.wordToT9Digits(it.pinyin) },
                "extra" to { it.extra },
                "missing" to { it.missing },
                "adjacent" to { it.adjacent }
            )
            val originalFirst = listOf("你好", "中国", "北京", "今天", "上海", "你你天", "国家", "公司")
            for ((category, input) in cases) {
                val firsts = mutableListOf<String?>()
                val ranks = samples.map { sample ->
                    val ordered = suggestions(lexicon, input(sample))
                    firsts.add(ordered.firstOrNull()?.text)
                    val rank = ordered.indexOfFirst { it.text == sample.text } + 1
                    println("T9_REPLAY $category ${input(sample)} ${sample.text} rank=$rank first=${ordered.firstOrNull()?.text}")
                    rank
                }
                println("T9_REPLAY $category top1=${ranks.count { it == 1 }}/${samples.size} top5=${ranks.count { it in 1..5 }}/${samples.size}")
                if (category == "correct") {
                    val falseChanges = firsts.zip(originalFirst).count { (after, before) -> after != before }
                    println("T9_REPLAY correct falseChanges=$falseChanges/${samples.size}")
                    assertEquals(originalFirst, firsts)
                } else {
                    assertTrue("$category did not improve Top-1", ranks.any { it == 1 })
                    assertEquals("$category Top-5", samples.size, ranks.count { it in 1..5 })
                }
            }
        } finally {
            lexicon.close()
        }
    }

    @Test
    fun correctionsMustBeatPublishedTypedFirstByMoreThanTheMargin() {
        val typed = RichCandidate("typed", "原词", score = 190.0)
        val correction = RichCandidate("fixed", "修正", score = 198.0, source = T9_CORRECTION_SOURCE)
        assertEquals(listOf(typed, correction), rankT9Suggestions(listOf(correction, typed)))
        val clearWinner = correction.copy(score = 198.1)
        assertEquals(listOf(clearWinner, typed), rankT9Suggestions(listOf(typed, clearWinner)))
        val contextualWinner = typed.copy(score = 192.0)
        assertEquals(contextualWinner, rankT9Suggestions(listOf(typed, clearWinner)) { listOf(contextualWinner) }.first())
    }

    @Test
    fun longInputAddsAnExactWholeSentenceWithoutPromotingIt() {
        val lexicon = AndroidPhaseZeroLexicon(sqliteFile = null)
        try {
            lexicon.awaitBackgroundLoadForTest()
            val pinyin = "bei jing shang hai"
            val digits = T9PinyinEngine.wordToT9Digits(pinyin)
            lexicon.setT9WordIndexForTest(
                mapOf(
                    digits to listOf(AndroidPhaseZeroLexicon.T9IndexEntry("背景商海", 500_000.0, listOf("bei", "jing", "shang", "hai"))),
                    "2345464" to listOf(AndroidPhaseZeroLexicon.T9IndexEntry("北京", 200_000.0, listOf("bei", "jing"))),
                    "74264424" to listOf(AndroidPhaseZeroLexicon.T9IndexEntry("上海", 200_000.0, listOf("shang", "hai")))
                )
            )
            val candidates = suggestions(lexicon, digits)
            assertEquals("背景商海", candidates.first().text)
            val sentence = candidates.getOrNull(1)
            assertNotNull(sentence)
            assertEquals(T9_SENTENCE_SOURCE, sentence!!.source)
            assertEquals("北京上海", sentence.text)
            assertEquals(pinyin.split(' '), sentence.matchedSyllables)
            assertEquals(digits.length, sentence.consumedRawLength)
            assertNull(sentence.prefixSyllableCount(5))
            assertEquals("北京上海", suggestions(lexicon, "2345464'74264424")
                .first { it.source == T9_SENTENCE_SOURCE }.text)
            assertTrue(suggestions(lexicon, "2'34546474264424").none { it.isT9Supplement() })
            assertTrue(suggestions(lexicon, digits, lockedSyllables = listOf("cei")).none { it.isT9Supplement() })
        } finally {
            lexicon.close()
        }
    }

    private fun suggestions(
        lexicon: AndroidPhaseZeroLexicon,
        digits: String,
        lockedSyllables: List<String> = emptyList()
    ): List<RichCandidate> {
        val (parsed, candidates) = lexicon.queryT9Sync(
            digits = digits,
            lockedSyllables = lockedSyllables,
            deferSupplementRanking = true
        )
        return rankT9Suggestions(candidates) {
            prioritizeCompleteChineseCandidates(it, parsed.candidatePinyinPaths.firstOrNull().orEmpty().size)
        }
    }
}
