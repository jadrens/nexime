package dev.nexime.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class JapaneseRomajiEngineTest {

    @Test
    fun convertRomajiToKana_handlesStandardDigraphsSokuonMoraicNAndChoonpu() {
        assertEquals("こんにちは", JapaneseRomajiEngine.convertRomajiToKana("konnichiha").preedit)
        assertEquals("こんにちは", JapaneseRomajiEngine.convertRomajiToKana("konnnichiha").finalizedHiragana)
        assertEquals("にほんご", JapaneseRomajiEngine.convertRomajiToKana("nihongo").finalizedHiragana)
        assertEquals("とうきょう", JapaneseRomajiEngine.convertRomajiToKana("toukyou").finalizedHiragana)
        assertEquals("ちょっと", JapaneseRomajiEngine.convertRomajiToKana("chotto").finalizedHiragana)
        assertEquals("こーひー", JapaneseRomajiEngine.convertRomajiToKana("ko-hi-").finalizedHiragana)
        assertEquals("コーヒー", JapaneseRomajiEngine.hiraganaToKatakana("こーひー"))
    }

    @Test
    fun queryCandidates_returnsKanjiKanaKatakanaAndClauseConversion() {
        val nihongo = JapaneseRomajiEngine.queryCandidates("nihongo").map { it.text }
        assertEquals("日本語", nihongo.first())
        assertTrue(nihongo.contains("にほんご"))
        assertTrue(nihongo.contains("ニホンゴ"))

        val clause = JapaneseRomajiEngine.queryCandidates("kyouhanihongowobenkyousuru")
        assertEquals("今日は日本語を勉強する", clause.first().text)

        val greeting = JapaneseRomajiEngine.queryCandidates("konnichiwa")
        assertEquals("こんにちは", greeting.first().text)
    }

    @Test
    fun mozcDictAndGoogleTransliterateParser_produceKanjiCandidates() {
        JapaneseRomajiEngine.loadDictionaryFromLinesForTest(
            listOf(
                "さくら\tさくら|桜|佐倉",
                "けいざい\t経済",
                "しんじゅく\t新宿|シンジュク"
            )
        )
        assertTrue(JapaneseRomajiEngine.queryCandidates("sakura").map { it.text }.contains("桜"))
        assertEquals("経済", JapaneseRomajiEngine.queryCandidates("keizai").first().text)
        assertEquals("新宿", JapaneseRomajiEngine.queryCandidates("shinjuku").first().text)

        val cloud = CloudSuggestionEngine.parseGoogleJapaneseTransliterate(
            """[["きょうは",["今日は","きょうは"]],["さくらを",["桜を","さくらを"]],["みた",["見た","みた"]]]"""
        )
        assertEquals("今日は桜を見た", cloud.first().text)
    }

    @Test
    fun languageTap_switchesChineseAndEnglishOrReturnsFromJapanese() {
        assertEquals(NeximeInputLanguage.ENGLISH, NeximeInputLanguage.CHINESE.next())
        assertEquals(NeximeInputLanguage.CHINESE, NeximeInputLanguage.ENGLISH.next())
        assertEquals(NeximeInputLanguage.CHINESE, NeximeInputLanguage.JAPANESE.next())
        assertTrue(!ShuangpinDecoder.SCHEMAS.containsKey("japanese"))
    }
}
