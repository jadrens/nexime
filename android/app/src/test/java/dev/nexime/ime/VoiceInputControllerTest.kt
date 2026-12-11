package dev.nexime.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceInputControllerTest {

    @Test
    fun `normalizes and smooths RMS dB values cleanly within 0 to 1`() {
        assertEquals(0f, VoiceInputLogic.normalizeRmsDb(-2.0f), 1e-4f)
        assertEquals(0.5f, VoiceInputLogic.normalizeRmsDb(4.0f), 1e-4f)
        assertEquals(1.0f, VoiceInputLogic.normalizeRmsDb(10.0f), 1e-4f)

        // Clamping & non-finite safety
        assertEquals(0f, VoiceInputLogic.normalizeRmsDb(-25.0f), 1e-4f)
        assertEquals(1f, VoiceInputLogic.normalizeRmsDb(28.0f), 1e-4f)
        assertEquals(0f, VoiceInputLogic.normalizeRmsDb(Float.NaN), 1e-4f)
        assertEquals(0f, VoiceInputLogic.normalizeRmsDb(Float.NEGATIVE_INFINITY), 1e-4f)
        assertEquals(1f, VoiceInputLogic.normalizeRmsDb(Float.POSITIVE_INFINITY), 1e-4f)

        // Exponential smoothing stays bounded and converges toward target
        val smoothedUp = VoiceInputLogic.smoothRmsLevel(previous = 0.2f, target = 1.0f, alpha = 0.65f)
        assertEquals(0.72f, smoothedUp, 1e-4f)
        assertEquals(0f, VoiceInputLogic.smoothRmsLevel(Float.NaN, -1f), 1e-4f)
        assertEquals(1f, VoiceInputLogic.smoothRmsLevel(2f, 2f), 1e-4f)
    }

    @Test
    fun `resolves voice language tags across auto Chinese English and manual overrides`() {
        // Auto mode tracks current IME English mode
        assertEquals(
            VoiceInputLogic.VOICE_LANG_ZH_CN,
            VoiceInputLogic.resolveLanguageTag("auto", englishMode = false)
        )
        assertEquals(
            VoiceInputLogic.VOICE_LANG_EN_US,
            VoiceInputLogic.resolveLanguageTag("auto", englishMode = true)
        )
        assertEquals(
            VoiceInputLogic.VOICE_LANG_ZH_CN,
            VoiceInputLogic.resolveLanguageTag(null, englishMode = false)
        )

        // Explicit preference ignores IME English mode
        assertEquals(
            VoiceInputLogic.VOICE_LANG_ZH_CN,
            VoiceInputLogic.resolveLanguageTag("zh-CN", englishMode = true)
        )
        assertEquals(
            VoiceInputLogic.VOICE_LANG_EN_US,
            VoiceInputLogic.resolveLanguageTag("en-US", englishMode = false)
        )
        assertEquals(
            VoiceInputLogic.VOICE_LANG_EN_US,
            VoiceInputLogic.resolveLanguageTag("en_us", englishMode = false)
        )

        // Session manual override takes highest precedence
        assertEquals(
            VoiceInputLogic.VOICE_LANG_EN_US,
            VoiceInputLogic.resolveLanguageTag(
                voiceLangMode = "zh-CN",
                englishMode = false,
                manualOverrideTag = "en-US"
            )
        )
        assertEquals(
            VoiceInputLogic.VOICE_LANG_ZH_CN,
            VoiceInputLogic.resolveLanguageTag(
                voiceLangMode = "en-US",
                englishMode = true,
                manualOverrideTag = "zh-CN"
            )
        )

        // Toggle & chip labels
        assertEquals(VoiceInputLogic.VOICE_LANG_EN_US, VoiceInputLogic.toggleLanguageTag("zh-CN"))
        assertEquals(VoiceInputLogic.VOICE_LANG_ZH_CN, VoiceInputLogic.toggleLanguageTag("en-US"))
        assertEquals("中", VoiceInputLogic.shortLanguageChipLabel("zh-CN"))
        assertEquals("En", VoiceInputLogic.shortLanguageChipLabel("en-US"))

        // Preference normalization
        assertEquals(VoiceInputLogic.VOICE_LANG_MODE_AUTO, VoiceInputLogic.normalizeLanguageModePref("unknown"))
        assertEquals(VoiceInputLogic.VOICE_LANG_MODE_ZH, VoiceInputLogic.normalizeLanguageModePref("zh"))
        assertEquals(VoiceInputLogic.VOICE_LANG_MODE_EN, VoiceInputLogic.normalizeLanguageModePref("EN_US"))
    }

    @Test
    fun `maps all SpeechRecognizer error codes to compact user hints and on-device fallback flags`() {
        val codes = listOf(
            VoiceInputLogic.ERR_NETWORK_TIMEOUT,
            VoiceInputLogic.ERR_NETWORK,
            VoiceInputLogic.ERR_AUDIO,
            VoiceInputLogic.ERR_SERVER,
            VoiceInputLogic.ERR_CLIENT,
            VoiceInputLogic.ERR_SPEECH_TIMEOUT,
            VoiceInputLogic.ERR_NO_MATCH,
            VoiceInputLogic.ERR_RECOGNIZER_BUSY,
            VoiceInputLogic.ERR_INSUFFICIENT_PERMISSIONS,
            VoiceInputLogic.ERR_TOO_MANY_REQUESTS,
            VoiceInputLogic.ERR_SERVER_DISCONNECTED,
            VoiceInputLogic.ERR_LANGUAGE_NOT_SUPPORTED,
            VoiceInputLogic.ERR_LANGUAGE_UNAVAILABLE,
            VoiceInputLogic.ERR_CANNOT_CHECK_SUPPORT,
            VoiceInputLogic.ERR_CANNOT_LISTEN_TO_DOWNLOAD_EVENTS,
            999
        )

        for (code in codes) {
            val mapped = VoiceInputLogic.mapErrorCodeToHint(code)
            assertTrue("Hint for code $code should have a resource", mapped.hintRes != 0)
            assertTrue("Hint for code $code should be recoverable", mapped.recoverable)
        }

        assertEquals(R.string.service_voice_network_error, VoiceInputLogic.mapErrorCodeToHint(VoiceInputLogic.ERR_NETWORK).hintRes)
        assertEquals(R.string.keyboard_microphone_permission_required, VoiceInputLogic.mapErrorCodeToHint(VoiceInputLogic.ERR_INSUFFICIENT_PERMISSIONS).hintRes)
        assertEquals(R.string.service_no_speech, VoiceInputLogic.mapErrorCodeToHint(VoiceInputLogic.ERR_SPEECH_TIMEOUT).hintRes)
        assertEquals(R.string.service_voice_no_match, VoiceInputLogic.mapErrorCodeToHint(VoiceInputLogic.ERR_NO_MATCH).hintRes)

        // On-device fallback should trigger on language/server/support failures, not on no-match/audio
        assertTrue(VoiceInputLogic.mapErrorCodeToHint(VoiceInputLogic.ERR_LANGUAGE_UNAVAILABLE).shouldFallbackFromOnDevice)
        assertTrue(VoiceInputLogic.mapErrorCodeToHint(VoiceInputLogic.ERR_LANGUAGE_NOT_SUPPORTED).shouldFallbackFromOnDevice)
        assertTrue(VoiceInputLogic.mapErrorCodeToHint(VoiceInputLogic.ERR_CANNOT_CHECK_SUPPORT).shouldFallbackFromOnDevice)
        assertFalse(VoiceInputLogic.mapErrorCodeToHint(VoiceInputLogic.ERR_NO_MATCH).shouldFallbackFromOnDevice)
        assertFalse(VoiceInputLogic.mapErrorCodeToHint(VoiceInputLogic.ERR_AUDIO).shouldFallbackFromOnDevice)
    }

    @Test
    fun `sanitizes transcripts removes CJK spurious spaces preserves mixed English and handles surrogates`() {
        // Spurious spaces between Chinese characters collapse cleanly
        assertEquals(
            "你好世界，今天天气不错。",
            VoiceInputLogic.sanitizeTranscript("  你 好 世 界 ， 今 天 天 气 不 错 。 \n", "zh-CN")
        )

        // Mixed Chinese + English keeps spaces between ASCII words
        assertEquals(
            "打开 VS Code 写代码",
            VoiceInputLogic.sanitizeTranscript("打 开 VS   Code 写 代 码", "zh-CN")
        )

        // English keeps word spacing while collapsing multi-space & newlines
        assertEquals(
            "Hello world from Nexime",
            VoiceInputLogic.sanitizeTranscript("  Hello   world\n\tfrom  Nexime  ", "en-US")
        )

        // Unpaired UTF-16 surrogates are stripped while valid supplementary emoji survive
        val broken = "\uD83D你好\uDE00🚀"
        assertEquals("你好🚀", VoiceInputLogic.sanitizeTranscript(broken, "zh-CN"))

        // Blank/null returns empty
        assertEquals("", VoiceInputLogic.sanitizeTranscript(null, "zh-CN"))
        assertEquals("", VoiceInputLogic.sanitizeTranscript("   \n\t ", "en-US"))
    }

    @Test
    fun `extracts deduplicated primary transcript alternatives and prepares commit spacing`() {
        val rawMatches = listOf(
            "你 好 世 界",
            "你好世界", // duplicate after CJK space collapse
            "你好视界",
            "你好事件",
            "你好十届",
            "你好试借"
        )
        val (primary, alts) = VoiceInputLogic.extractPrimaryAndAlternatives(
            rawResults = rawMatches,
            languageTag = "zh-CN",
            maxAlternatives = 3
        )
        assertEquals("你好世界", primary)
        assertEquals(listOf("你好视界", "你好事件", "你好十届"), alts)

        // Empty list safety
        assertEquals("" to emptyList<String>(), VoiceInputLogic.extractPrimaryAndAlternatives(emptyList(), "zh-CN"))

        // Commit text spacing for continuous English dictation
        assertEquals(
            " world",
            VoiceInputLogic.prepareCommitText("world", textBeforeCursor = "Hello", languageTag = "en-US")
        )
        assertEquals(
            " Next sentence",
            VoiceInputLogic.prepareCommitText("Next sentence", textBeforeCursor = "Done.", languageTag = "en-US")
        )
        assertEquals(
            "world",
            VoiceInputLogic.prepareCommitText("world", textBeforeCursor = "Hello ", languageTag = "en-US")
        )
        assertEquals(
            "Hello",
            VoiceInputLogic.prepareCommitText("Hello", textBeforeCursor = "", languageTag = "en-US")
        )

        // Chinese dictation never prepends spurious ASCII spaces
        assertEquals(
            "世界",
            VoiceInputLogic.prepareCommitText("世 界", textBeforeCursor = "你好", languageTag = "zh-CN")
        )
        assertEquals(
            "测试",
            VoiceInputLogic.prepareCommitText("测 试", textBeforeCursor = "Hello", languageTag = "zh-CN")
        )
    }

    @Test
    fun `voice alternative replacement formatting preserves sentence-start capitalization and mid-sentence spacing`() {
        // Replacing sentence-start "Hello" with raw alternative "yellow" preserves sentence-start cap -> "Yellow"
        assertEquals(
            "Yellow",
            VoiceInputLogic.prepareCommitText("yellow", textBeforeCursor = "", languageTag = "en-US")
        )
        // Replacing right after sentence-ending punctuation preserves cap -> "Yellow"
        assertEquals(
            "Yellow",
            VoiceInputLogic.prepareCommitText("yellow", textBeforeCursor = "Hi. ", languageTag = "en-US")
        )
        // Replacing mid-sentence after a word without trailing space re-inserts leading space -> " yellow"
        assertEquals(
            " yellow",
            VoiceInputLogic.prepareCommitText("yellow", textBeforeCursor = "I said", languageTag = "en-US")
        )
        // Replacing mid-sentence after a trailing space keeps lowercase without double space -> "yellow"
        assertEquals(
            "yellow",
            VoiceInputLogic.prepareCommitText("yellow", textBeforeCursor = "I said ", languageTag = "en-US")
        )
    }
}
