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

    @Test
    fun inputLanguage_persistsRecentOrderAndSkipsHiddenJapanese() {
        val recent = decodeRecentInputLanguages("en,ja,zh", hideJapanese = false)
        assertEquals(
            listOf(NeximeInputLanguage.ENGLISH, NeximeInputLanguage.JAPANESE, NeximeInputLanguage.CHINESE),
            recent
        )
        assertEquals("en,ja,zh", encodeRecentInputLanguages(recent))
        assertEquals(
            listOf(NeximeInputLanguage.ENGLISH, NeximeInputLanguage.CHINESE),
            decodeRecentInputLanguages("en,ja,nope,zh", hideJapanese = true)
        )
        assertEquals(
            NeximeInputLanguage.ENGLISH,
            coerceVisibleInputLanguage(NeximeInputLanguage.JAPANESE, recent, hideJapanese = true)
        )
        assertEquals(
            listOf(NeximeInputLanguage.CHINESE, NeximeInputLanguage.ENGLISH),
            promoteRecentInputLanguage(recent, NeximeInputLanguage.CHINESE, hideJapanese = true)
        )
    }

    @Test
    fun inputLanguage_rotatesThroughRecentLanguagesUntilTheBurstEnds() {
        val first = toggleInputLanguage(
            current = NeximeInputLanguage.CHINESE,
            recent = DEFAULT_RECENT_INPUT_LANGUAGES,
            hideJapanese = false,
            burstOrder = null,
            lastToggleElapsedMs = 0L,
            nowMs = 1_000L
        )
        assertEquals(NeximeInputLanguage.ENGLISH, first.next)
        assertEquals(
            listOf(NeximeInputLanguage.ENGLISH, NeximeInputLanguage.CHINESE, NeximeInputLanguage.JAPANESE),
            first.recent
        )

        val second = toggleInputLanguage(
            current = first.next,
            recent = first.recent,
            hideJapanese = false,
            burstOrder = first.burstOrder,
            lastToggleElapsedMs = first.lastToggleElapsedMs,
            nowMs = 1_500L
        )
        assertEquals(NeximeInputLanguage.JAPANESE, second.next)
        assertEquals(first.burstOrder, second.burstOrder)

        val afterBurst = toggleInputLanguage(
            current = second.next,
            recent = second.recent,
            hideJapanese = false,
            burstOrder = second.burstOrder,
            lastToggleElapsedMs = second.lastToggleElapsedMs,
            nowMs = second.lastToggleElapsedMs + LANGUAGE_ROTATION_BURST_MS + 1L
        )
        assertEquals(NeximeInputLanguage.ENGLISH, afterBurst.next)

        val hidden = toggleInputLanguage(
            current = NeximeInputLanguage.CHINESE,
            recent = DEFAULT_RECENT_INPUT_LANGUAGES,
            hideJapanese = true,
            burstOrder = null,
            lastToggleElapsedMs = 0L,
            nowMs = 3_000L
        )
        assertEquals(NeximeInputLanguage.ENGLISH, hidden.next)
        val hiddenBack = toggleInputLanguage(
            current = hidden.next,
            recent = hidden.recent,
            hideJapanese = true,
            burstOrder = hidden.burstOrder,
            lastToggleElapsedMs = hidden.lastToggleElapsedMs,
            nowMs = 3_200L
        )
        assertEquals(NeximeInputLanguage.CHINESE, hiddenBack.next)
        assertTrue(NeximeInputLanguage.JAPANESE !in hiddenBack.recent)
    }

    @Test
    fun globeCaption_listsUpcomingRecentLanguagesAndOmitsHiddenJapanese() {
        assertEquals(
            "中" to "En·日",
            globeLanguageCaption(
                NeximeInputLanguage.CHINESE,
                DEFAULT_RECENT_INPUT_LANGUAGES,
                hideJapanese = false
            )
        )
        assertEquals(
            "中" to "En",
            globeLanguageCaption(
                NeximeInputLanguage.CHINESE,
                DEFAULT_RECENT_INPUT_LANGUAGES,
                hideJapanese = true
            )
        )
        assertEquals(
            "中" to "日·En",
            globeLanguageCaption(
                NeximeInputLanguage.CHINESE,
                listOf(NeximeInputLanguage.JAPANESE, NeximeInputLanguage.CHINESE, NeximeInputLanguage.ENGLISH),
                hideJapanese = false
            )
        )
    }
}
