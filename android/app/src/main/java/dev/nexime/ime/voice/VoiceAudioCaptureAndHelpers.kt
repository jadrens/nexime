package dev.nexime.ime

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import androidx.compose.runtime.Immutable
import java.util.Locale

enum class VoiceStatus {
    IDLE,
    REQUESTING_PERMISSION,
    LISTENING,
    PROCESSING,
    ERROR,
    UNAVAILABLE
}

enum class VoiceLocale(val languageTag: String) {
    ZH_CN(VoiceInputLogic.VOICE_LANG_ZH_CN),
    EN_US(VoiceInputLogic.VOICE_LANG_EN_US);

    companion object {
        fun fromLanguageTag(languageTag: String?): VoiceLocale {
            return if (languageTag?.startsWith("en", ignoreCase = true) == true) {
                EN_US
            } else {
                ZH_CN
            }
        }
    }
}

@Immutable
data class VoiceUiState(
    val status: VoiceStatus = VoiceStatus.IDLE,
    val rmsLevel: Float = 0f,
    val partialText: String = "",
    val lastCommittedText: String = "",
    val lastCommittedUtterance: String = "",
    val alternatives: List<String> = emptyList(),
    val languageTag: String = VoiceInputLogic.VOICE_LANG_ZH_CN,
    val errorHint: String? = null,
    val isOnDevice: Boolean = false,
    val isCustomApi: Boolean = false,
    val hasPermission: Boolean = false,
    val permissionPermanentlyDenied: Boolean = false,
    val hasVoiceImeFallback: Boolean = false,
    val continuousMode: Boolean = true,
    val statusDetail: String = "",
    val canRetryUpload: Boolean = false,
    val hasActivityRecognizerFallback: Boolean = false,
    val bufferedVoiceRetry: Boolean = false,
    val rateLimited: Boolean = false
)

typealias VoiceInputUiState = VoiceUiState

data class VoiceErrorMapping(
    @androidx.annotation.StringRes val hintRes: Int,
    val recoverable: Boolean = true,
    val unavailable: Boolean = false,
    val shouldFallbackFromOnDevice: Boolean = false
)

/**
 * Pure, JVM-testable helper logic for RMS normalization, language resolution,
 * SpeechRecognizer error mapping, transcript sanitization, and commit spacing.
 */
object VoiceInputLogic {
    const val VOICE_LANG_MODE_AUTO = "auto"
    const val VOICE_LANG_MODE_ZH = "zh-CN"
    const val VOICE_LANG_MODE_EN = "en-US"

    const val VOICE_LANG_ZH_CN = "zh-CN"
    const val VOICE_LANG_EN_US = "en-US"

    // Standard Android SpeechRecognizer error codes duplicated as compile-time constants
    // so unit tests can assert against them cleanly on any JVM host.
    const val ERR_NETWORK_TIMEOUT = SpeechRecognizer.ERROR_NETWORK_TIMEOUT // 1
    const val ERR_NETWORK = SpeechRecognizer.ERROR_NETWORK // 2
    const val ERR_AUDIO = SpeechRecognizer.ERROR_AUDIO // 3
    const val ERR_SERVER = SpeechRecognizer.ERROR_SERVER // 4
    const val ERR_CLIENT = SpeechRecognizer.ERROR_CLIENT // 5
    const val ERR_SPEECH_TIMEOUT = SpeechRecognizer.ERROR_SPEECH_TIMEOUT // 6
    const val ERR_NO_MATCH = SpeechRecognizer.ERROR_NO_MATCH // 7
    const val ERR_RECOGNIZER_BUSY = SpeechRecognizer.ERROR_RECOGNIZER_BUSY // 8
    const val ERR_INSUFFICIENT_PERMISSIONS = SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS // 9
    const val ERR_TOO_MANY_REQUESTS = 10
    const val ERR_SERVER_DISCONNECTED = 11
    const val ERR_LANGUAGE_NOT_SUPPORTED = 12
    const val ERR_LANGUAGE_UNAVAILABLE = 13
    const val ERR_CANNOT_CHECK_SUPPORT = 14
    const val ERR_CANNOT_LISTEN_TO_DOWNLOAD_EVENTS = 15

    /**
     * Normalizes Android `onRmsChanged(rmsdB)` values (typically -2.0 dB .. 10.0 dB) into `[0f, 1f]`.
     */
    fun normalizeRmsDb(rmsdB: Float): Float {
        if (rmsdB.isNaN()) return 0f
        if (rmsdB == Float.POSITIVE_INFINITY) return 1f
        if (rmsdB == Float.NEGATIVE_INFINITY) return 0f
        return ((rmsdB + 2.0f) / 12.0f).coerceIn(0f, 1f)
    }

    /**
     * Smooths successive normalized RMS values to avoid jittery waveform animations.
     */
    fun smoothRmsLevel(previous: Float, target: Float, alpha: Float = 0.65f): Float {
        val safePrev = if (previous.isNaN()) 0f else previous.coerceIn(0f, 1f)
        val safeTarget = if (target.isNaN()) 0f else target.coerceIn(0f, 1f)
        val safeAlpha = alpha.coerceIn(0f, 1f)
        return (safePrev * (1f - safeAlpha) + safeTarget * safeAlpha).coerceIn(0f, 1f)
    }

    /**
     * Resolves the effective BCP-47 language tag (`zh-CN` or `en-US`) from user preference,
     * current IME English mode, and optional per-session manual toggle override.
     */
    fun resolveLanguageTag(
        voiceLangMode: String?,
        englishMode: Boolean,
        manualOverrideTag: String? = null
    ): String {
        val manual = normalizeExplicitLanguageTag(manualOverrideTag)
        if (manual != null) return manual

        val normalizedMode = voiceLangMode?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when (normalizedMode) {
            "zh", "zh-cn", "zh_cn", "chinese" -> VOICE_LANG_ZH_CN
            "en", "en-us", "en_us", "english" -> VOICE_LANG_EN_US
            else -> if (englishMode) VOICE_LANG_EN_US else VOICE_LANG_ZH_CN
        }
    }

    fun normalizeExplicitLanguageTag(tag: String?): String? {
        return when (tag?.trim()?.lowercase(Locale.ROOT)) {
            "zh", "zh-cn", "zh_cn" -> VOICE_LANG_ZH_CN
            "en", "en-us", "en_us" -> VOICE_LANG_EN_US
            else -> null
        }
    }

    fun normalizeLanguageModePref(mode: String?): String {
        return when (mode?.trim()?.lowercase(Locale.ROOT)) {
            "zh", "zh-cn", "zh_cn" -> VOICE_LANG_MODE_ZH
            "en", "en-us", "en_us" -> VOICE_LANG_MODE_EN
            else -> VOICE_LANG_MODE_AUTO
        }
    }

    fun toggleLanguageTag(currentTag: String): String {
        return if (currentTag.startsWith("en", ignoreCase = true)) {
            VOICE_LANG_ZH_CN
        } else {
            VOICE_LANG_EN_US
        }
    }

    fun shortLanguageChipLabel(languageTag: String): String {
        return if (languageTag.startsWith("en", ignoreCase = true)) "En" else "中"
    }

    /**
     * Maps Android [SpeechRecognizer] error codes to compact, icon-friendly UI hints.
     */
    fun mapErrorCodeToHint(errorCode: Int): VoiceErrorMapping {
        return when (errorCode) {
            ERR_NETWORK_TIMEOUT, ERR_NETWORK -> VoiceErrorMapping(
                hintRes = R.string.service_voice_network_error,
                recoverable = true
            )
            ERR_AUDIO -> VoiceErrorMapping(
                hintRes = R.string.service_voice_mic_error,
                recoverable = true
            )
            ERR_SERVER, ERR_SERVER_DISCONNECTED -> VoiceErrorMapping(
                hintRes = R.string.service_voice_service_error,
                recoverable = true,
                shouldFallbackFromOnDevice = true
            )
            ERR_CLIENT -> VoiceErrorMapping(
                hintRes = R.string.service_voice_service_unavailable,
                recoverable = true,
                shouldFallbackFromOnDevice = true
            )
            ERR_SPEECH_TIMEOUT -> VoiceErrorMapping(
                hintRes = R.string.service_no_speech,
                recoverable = true
            )
            ERR_NO_MATCH -> VoiceErrorMapping(
                hintRes = R.string.service_voice_no_match,
                recoverable = true
            )
            ERR_RECOGNIZER_BUSY -> VoiceErrorMapping(
                hintRes = R.string.service_voice_busy,
                recoverable = true
            )
            ERR_INSUFFICIENT_PERMISSIONS -> VoiceErrorMapping(
                hintRes = R.string.keyboard_microphone_permission_required,
                recoverable = true
            )
            ERR_TOO_MANY_REQUESTS -> VoiceErrorMapping(
                hintRes = R.string.service_voice_rate_limited,
                recoverable = true
            )
            ERR_LANGUAGE_NOT_SUPPORTED, ERR_LANGUAGE_UNAVAILABLE -> VoiceErrorMapping(
                hintRes = R.string.service_voice_language_unsupported,
                recoverable = true,
                shouldFallbackFromOnDevice = true
            )
            ERR_CANNOT_CHECK_SUPPORT, ERR_CANNOT_LISTEN_TO_DOWNLOAD_EVENTS -> VoiceErrorMapping(
                hintRes = R.string.service_voice_service_unavailable,
                recoverable = true,
                shouldFallbackFromOnDevice = true
            )
            else -> VoiceErrorMapping(
                hintRes = R.string.service_voice_generic_failed,
                recoverable = true
            )
        }
    }

    /**
     * Cleans raw recognizer output: strips broken UTF-16 surrogates & control chars, collapses
     * whitespace, and removes spurious spaces inserted between adjacent CJK characters in Chinese mode
     * while preserving spaces between Latin/ASCII words.
     */
    fun sanitizeTranscript(raw: String?, languageTag: String): String {
        if (raw.isNullOrBlank()) return ""
        val cleanSurrogates = stripUnpairedSurrogates(raw)
        val collapsed = cleanSurrogates
            .replace(Regex("[\\r\\n\\t]+"), " ")
            .replace(Regex(" {2,}"), " ")
            .trim()
        if (collapsed.isEmpty()) return ""

        val isZh = !languageTag.startsWith("en", ignoreCase = true)
        if (!isZh) return collapsed

        // Collapse spaces when both neighbors are CJK ideographs or fullwidth CJK punctuation
        val sb = StringBuilder(collapsed.length)
        var i = 0
        while (i < collapsed.length) {
            val cp = collapsed.codePointAt(i)
            val charLen = Character.charCount(cp)
            if (cp == ' '.code && sb.isNotEmpty() && i + charLen < collapsed.length) {
                val prevCp = Character.codePointBefore(sb, sb.length)
                val nextCp = collapsed.codePointAt(i + charLen)
                if (isCjkOrCjkPunctuation(prevCp) && isCjkOrCjkPunctuation(nextCp)) {
                    i += charLen
                    continue
                }
            }
            sb.appendCodePoint(cp)
            i += charLen
        }
        return sb.toString().trim()
    }

    /**
     * Extracts a deduplicated primary result plus up to [maxAlternatives] alternative transcripts.
     */
    fun extractPrimaryAndAlternatives(
        rawResults: List<String>?,
        languageTag: String,
        maxAlternatives: Int = 3
    ): Pair<String, List<String>> {
        if (rawResults.isNullOrEmpty()) return "" to emptyList()
        val seen = LinkedHashSet<String>()
        for (raw in rawResults) {
            val sanitized = sanitizeTranscript(raw, languageTag)
            if (sanitized.isNotEmpty()) {
                seen.add(sanitized)
            }
        }
        if (seen.isEmpty()) return "" to emptyList()
        val ordered = seen.toList()
        val primary = ordered.first()
        val alts = ordered.drop(1).take(maxAlternatives.coerceAtLeast(0))
        return primary to alts
    }

    private val STANDALONE_ZH_SPOKEN_PUNCT: Map<String, String> = mapOf(
        "逗号" to "，",
        "句号" to "。",
        "问号" to "？",
        "感叹号" to "！",
        "叹号" to "！",
        "顿号" to "、",
        "冒号" to "：",
        "分号" to "；",
        "省略号" to "……",
        "换行" to "\n",
        "下一行" to "\n",
        "另起一行" to "\n"
    )

    private val STANDALONE_EN_SPOKEN_PUNCT: Map<String, String> = mapOf(
        "comma" to ",",
        "period" to ".",
        "full stop" to ".",
        "question mark" to "?",
        "exclamation mark" to "!",
        "exclamation point" to "!",
        "colon" to ":",
        "semicolon" to ";",
        "new line" to "\n",
        "newline" to "\n",
        "next line" to "\n",
        "new paragraph" to "\n\n"
    )

    private val AUTO_ASR_WRAP_PUNCT = charArrayOf(
        '。', '，', '！', '？', '、', '：', '；',
        '.', ',', '!', '?', ';', ':',
        ' ', '\t', '\r', '\n'
    )

    // Ordered longest-first so "另起一行" matches before "换行" and "感叹号" before "叹号".
    private val ZH_SPOKEN_PUNCT_COMMANDS: List<Pair<String, String>> = listOf(
        "另起一行" to "\n",
        "下一行" to "\n",
        "换行" to "\n",
        "感叹号" to "！",
        "省略号" to "……",
        "叹号" to "！",
        "问号" to "？",
        "句号" to "。",
        "逗号" to "，",
        "顿号" to "、",
        "冒号" to "：",
        "分号" to "；"
    )

    // Semantic modifier characters that indicate the user is talking *about* a punctuation mark
    // rather than dictating a punctuation command (e.g. "不需要逗号", "这个句号", "加个问号", "打个叹号", "没有句号").
    private val ZH_SPOKEN_PUNCT_MODIFIER_CHARS: Set<Char> = setOf(
        '不', '没', '别', '少', '多', '加', '打', '写', '用', '是',
        '个', '的', '这', '那', '把', '将', '与', '和', '或', '及',
        '无', '有', '要', '需', '删', '去', '改', '换', '叫', '称',
        '输', '带', '含', '文', '角', '种', '类', '第', '上', '画',
        '落', '标', '填', '补', '看', '读', '念', '说'
    )

    private val ZH_PUNCT_ONLY_DELIMITERS: Set<Char> = setOf(
        '\n', '，', ',', '。', '.', '！', '!', '？', '?', '、', '；', ';', '：', ':'
    )

    private val ZH_WEAK_CLAUSE_COMMAS: Set<Char> = setOf('，', ',', '、')
    private val ZH_SENTENCE_END_PUNCT: Set<Char> = setOf('。', '.', '！', '!', '？', '?')

    private val ZH_COLLAPSE_COMMA_BEFORE_STRONG_PUNCT = Regex("[，,、]+([。！？；：])")
    private val ZH_COLLAPSE_COMMA_BEFORE_NEWLINE = Regex("[，,、；;][ \\t]*\\n")
    private val ZH_COLLAPSE_SPACES_AROUND_NEWLINE = Regex("[ \\t]*\\n[ \\t]*")

    private val EN_SPOKEN_PUNCT_RULES: List<Pair<Regex, String>> = listOf(
        Regex("(?i)(?:,\\s*|\\s+)new\\s+paragraph(?:\\s*[,.?!;])?(?=\\s|$)") to "\n\n",
        Regex("(?i)(?:,\\s*|\\s+)new\\s+line(?:\\s*[,.?!;])?(?=\\s|$)") to "\n",
        Regex("(?i)(?:,\\s*|\\s+)newline(?:\\s*[,.?!;])?(?=\\s|$)") to "\n",
        Regex("(?i)(?:,\\s*|\\s+)next\\s+line(?:\\s*[,.?!;])?(?=\\s|$)") to "\n",
        Regex("(?i)(?:,\\s*|\\s+)comma(?:\\s*,)?(?=\\s|$)") to ",",
        Regex("(?i)(?:,\\s*|\\s+)question\\s+mark(?:\\s*[?.!])?(?=\\s|$)") to "?",
        Regex("(?i)(?:,\\s*|\\s+)exclamation\\s+(?:mark|point)(?:\\s*[!.?])?(?=\\s|$)") to "!",
        Regex("(?i)(?:,\\s*|\\s+)full\\s+stop[\\s.]*$") to "."
    )

    private val EN_TRAILING_PERIOD_REGEX = Regex("(?i)^(.+?)(?:,\\s*|\\s+)period[\\s.]*$")
    private val EN_PERIOD_COMPOUND_NOUN_PREFIXES = setOf(
        "time", "grace", "waiting", "trial", "billing", "pay", "notice",
        "cooling", "probation", "study", "class", "return", "warranty",
        "modern", "ancient", "historical", "early", "late", "short", "long"
    )

    /**
     * Applies conservative spoken punctuation normalization and English sentence-start auto-capitalization.
     *
     * - Standalone spoken punctuation utterances (`"句号"`, `"句号。"`, `"问号"`, `"换行。"`,
     *   `"new line"`, `"Period."`, `"question mark"`, etc.) convert cleanly to their symbol.
     * - Space- or punctuation-delimited / clause-end Chinese spoken punctuation commands convert
     *   cleanly while guarding natural semantic phrases (`"不需要逗号"`, `"这个句号不对"`, `"加个问号"`).
     * - Collapses duplicate punctuation produced when ASR already inserted a comma before a spoken
     *   command (`，。` -> `。`, `，，` -> `，`, `，\n` -> `\n`, while `。\n` stays `。\n`).
     * - For [VoiceLocale.EN_US], capitalizes the first ASCII letter when [textBeforeCursor] is
     *   empty or ends with sentence-terminating punctuation (`.`, `!`, `?`, `\n`, `\r`, `。`, `！`, `？`).
     */
    fun applySpokenPunctuationAndCasing(
        text: String,
        locale: VoiceLocale,
        textBeforeCursor: String = ""
    ): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""

        // 1. Standalone spoken punctuation utterances (strip leading/trailing auto-ASR punctuation)
        val bareCommand = trimmed.trim(*AUTO_ASR_WRAP_PUNCT)
        if (bareCommand.isNotEmpty()) {
            STANDALONE_ZH_SPOKEN_PUNCT[bareCommand]?.let { return it }
            STANDALONE_EN_SPOKEN_PUNCT[bareCommand.lowercase(Locale.ROOT)]?.let { return it }
        }

        var processed = trimmed
        // 2. Conservative pause/clause-delimited spoken punctuation
        if (locale == VoiceLocale.ZH_CN) {
            processed = applyChineseSpokenPunctuation(processed)
        } else {
            for ((regex, symbol) in EN_SPOKEN_PUNCT_RULES) {
                processed = regex.replace(processed, symbol)
            }
            // Handle trailing "period" conservatively (skip common noun phrases like "time period")
            val periodMatch = EN_TRAILING_PERIOD_REGEX.matchEntire(processed)
            if (periodMatch != null) {
                val head = periodMatch.groupValues[1].trimEnd(' ', '\t', ',')
                val lastWord = head.substringAfterLast(' ').lowercase(Locale.ROOT)
                if (head.isNotEmpty() && lastWord !in EN_PERIOD_COMPOUND_NOUN_PREFIXES) {
                    val hadTrailingDot = trimmed.endsWith(".")
                    processed = "$head."
                    if (hadTrailingDot && processed.endsWith("..")) {
                        processed = processed.dropLast(1)
                    }
                }
            }
            processed = processed
                .replace(Regex(",\\s*\\n"), "\n")
                .replace(Regex("[ \\t]*\\n[ \\t]*"), "\n")
            // Capitalize first English letter when at sentence/paragraph start
            if (shouldCapitalizeEnglishStart(textBeforeCursor)) {
                processed = capitalizeFirstEnglishLetter(processed)
            }
            // Also capitalize the first English letter immediately following any inserted newline
            processed = capitalizeAfterNewlines(processed)
        }

        return processed
    }

    private fun applyChineseSpokenPunctuation(input: String): String {
        if (input.isEmpty()) return input
        val out = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            var matched = false
            for ((cmd, symbol) in ZH_SPOKEN_PUNCT_COMMANDS) {
                if (!input.startsWith(cmd, i)) continue
                val afterCmd = i + cmd.length

                // Inspect left context in already-emitted buffer
                val hadLeadingSpace = out.isNotEmpty() && (out.last() == ' ' || out.last() == '\t')
                var prevIdx = out.lastIndex
                while (prevIdx >= 0 && (out[prevIdx] == ' ' || out[prevIdx] == '\t')) {
                    prevIdx--
                }
                val prevNonSpaceChar: Char? = if (prevIdx >= 0) out[prevIdx] else null
                val hasLeadingPunct = prevNonSpaceChar != null && prevNonSpaceChar in ZH_PUNCT_ONLY_DELIMITERS
                val isPrecededByModifier = prevNonSpaceChar != null && prevNonSpaceChar in ZH_SPOKEN_PUNCT_MODIFIER_CHARS

                if (!hasLeadingPunct && isPrecededByModifier) {
                    continue
                }

                // Inspect right context after command word
                var nextNonSpace = afterCmd
                while (nextNonSpace < input.length && (input[nextNonSpace] == ' ' || input[nextNonSpace] == '\t')) {
                    nextNonSpace++
                }
                val hadTrailingSpace = nextNonSpace > afterCmd
                val atEnd = nextNonSpace >= input.length
                val nextChar: Char? = if (!atEnd) input[nextNonSpace] else null
                val hasTrailingPunct = nextChar != null && nextChar in ZH_PUNCT_ONLY_DELIMITERS

                val allowedPosition = when {
                    hasLeadingPunct -> atEnd || hasTrailingPunct || hadTrailingSpace
                    hadLeadingSpace && prevNonSpaceChar != null -> atEnd || hasTrailingPunct || hadTrailingSpace
                    prevNonSpaceChar != null -> {
                        // Undelimited on left: only allow at end of utterance (optionally followed by auto-punct)
                        if (atEnd) {
                            true
                        } else if (nextChar != null && nextChar in ZH_SENTENCE_END_PUNCT) {
                            var checkEnd = nextNonSpace + 1
                            while (checkEnd < input.length && (input[checkEnd] == ' ' || input[checkEnd] == '\t')) {
                                checkEnd++
                            }
                            checkEnd >= input.length
                        } else {
                            false
                        }
                    }
                    else -> false
                }

                if (!allowedPosition) continue

                // Strip horizontal spaces immediately preceding the spoken command
                while (out.isNotEmpty() && (out.last() == ' ' || out.last() == '\t')) {
                    out.setLength(out.length - 1)
                }
                out.append(symbol)

                // Consume trailing spaces and redundant ASR-inserted comma / terminal period
                var consumeTo = nextNonSpace
                if (nextChar != null && nextChar in ZH_WEAK_CLAUSE_COMMAS) {
                    consumeTo = nextNonSpace + 1
                    while (consumeTo < input.length && (input[consumeTo] == ' ' || input[consumeTo] == '\t')) {
                        consumeTo++
                    }
                } else if (nextChar != null && nextChar in ZH_SENTENCE_END_PUNCT) {
                    var afterPunct = nextNonSpace + 1
                    while (afterPunct < input.length && (input[afterPunct] == ' ' || input[afterPunct] == '\t')) {
                        afterPunct++
                    }
                    if (afterPunct >= input.length || input[afterPunct] == '\n') {
                        consumeTo = afterPunct
                    }
                }

                i = consumeTo
                matched = true
                break
            }

            if (!matched) {
                out.append(input[i])
                i++
            }
        }

        return collapseDuplicateChinesePunctuation(out.toString())
    }

    private fun collapseDuplicateChinesePunctuation(text: String): String {
        if (text.isEmpty()) return text
        return text
            .replace(ZH_COLLAPSE_COMMA_BEFORE_STRONG_PUNCT, "$1")
            .replace(Regex("，{2,}"), "，")
            .replace(Regex("、{2,}"), "、")
            .replace(Regex("。{2,}"), "。")
            .replace(Regex("！{2,}"), "！")
            .replace(Regex("？{2,}"), "？")
            .replace(ZH_COLLAPSE_COMMA_BEFORE_NEWLINE, "\n")
            .replace(ZH_COLLAPSE_SPACES_AROUND_NEWLINE, "\n")
    }

    private fun shouldCapitalizeEnglishStart(textBeforeCursor: String): Boolean {
        var idx = textBeforeCursor.lastIndex
        while (idx >= 0 && (textBeforeCursor[idx] == ' ' || textBeforeCursor[idx] == '\t')) {
            idx--
        }
        if (idx < 0) return true
        return when (textBeforeCursor[idx]) {
            '.', '!', '?', '\n', '\r', '。', '！', '？' -> true
            else -> false
        }
    }

    private fun capitalizeFirstEnglishLetter(text: String): String {
        if (text.isEmpty()) return text
        val lower = text.lowercase(Locale.ROOT)
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("www.")) {
            return text
        }
        val first = text[0]
        if (first !in 'a'..'z') return text
        // Preserve intentional camelCase brand names like iPhone / macOS
        if (text.length >= 2 && text[1] in 'A'..'Z') return text
        return first.uppercaseChar() + text.substring(1)
    }

    private fun capitalizeAfterNewlines(text: String): String {
        if (!text.contains('\n')) return text
        val sb = StringBuilder(text.length)
        var capNext = false
        for (i in text.indices) {
            val ch = text[i]
            if (ch == '\n') {
                sb.append(ch)
                capNext = true
            } else if (capNext && ch in 'a'..'z') {
                val nextIsUpper = i + 1 < text.length && text[i + 1] in 'A'..'Z'
                sb.append(if (nextIsUpper) ch else ch.uppercaseChar())
                capNext = false
            } else {
                sb.append(ch)
                if (ch != ' ' && ch != '\t') {
                    capNext = false
                }
            }
        }
        return sb.toString()
    }

    private fun preCleanForSpokenPunctuation(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return stripUnpairedSurrogates(raw)
            .replace(Regex("[\\r\\n\\t]+"), " ")
            .replace(Regex(" {2,}"), " ")
            .trim()
    }

    private fun collapseCjkSpacesPreservingNewlines(text: String): String {
        if (text.isEmpty()) return text
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charLen = Character.charCount(cp)
            if (cp == ' '.code && sb.isNotEmpty() && i + charLen < text.length) {
                val prevCp = Character.codePointBefore(sb, sb.length)
                val nextCp = text.codePointAt(i + charLen)
                if (
                    prevCp == '\n'.code ||
                    nextCp == '\n'.code ||
                    (isCjkOrCjkPunctuation(prevCp) && isCjkOrCjkPunctuation(nextCp))
                ) {
                    i += charLen
                    continue
                }
            }
            sb.appendCodePoint(cp)
            i += charLen
        }
        return sb.toString().trim(' ', '\t')
    }

    /**
     * Prepares sanitized text for committing into an Android editor:
     * 1. Runs spoken punctuation normalization **before** deleting spaces between CJK characters
     *    so space-separated ASR commands (`"明天九点开会 逗号 记得带方案 句号"`) are preserved and matched.
     * 2. Collapses spurious CJK spaces while preserving dictated newlines (`\n`).
     * 3. Applies English sentence-start auto-capitalization and leading-space insertion.
     */
    fun prepareCommitText(
        transcript: String,
        textBeforeCursor: String?,
        languageTag: String
    ): String {
        val preCleaned = preCleanForSpokenPunctuation(transcript)
        if (preCleaned.isEmpty()) return ""
        val locale = VoiceLocale.fromLanguageTag(languageTag)
        val withPunct = applySpokenPunctuationAndCasing(
            text = preCleaned,
            locale = locale,
            textBeforeCursor = textBeforeCursor.orEmpty()
        )
        if (withPunct.isEmpty()) return ""

        val isEn = locale == VoiceLocale.EN_US
        val normalized = if (isEn) {
            withPunct
        } else {
            collapseCjkSpacesPreservingNewlines(withPunct)
        }
        if (normalized.isEmpty()) return ""
        if (!isEn || textBeforeCursor.isNullOrEmpty()) return normalized

        val lastChar = textBeforeCursor.last()
        val firstChar = normalized.first()
        val needsLeadingSpace =
            (lastChar.isLetterOrDigit() || lastChar in ".,!?;:)]}\"") &&
                firstChar.isLetterOrDigit() &&
                lastChar.code < 128 &&
                firstChar.code < 128
        return if (needsLeadingSpace) " $normalized" else normalized
    }

    private fun stripUnpairedSurrogates(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch.isHighSurrogate()) {
                if (i + 1 < s.length && s[i + 1].isLowSurrogate()) {
                    sb.append(ch)
                    sb.append(s[i + 1])
                    i += 2
                } else {
                    i++
                }
            } else if (ch.isLowSurrogate()) {
                i++
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }

    private fun isCjkOrCjkPunctuation(cp: Int): Boolean {
        return cp == 0x3007 ||
            cp in 0x3000..0x303F || // CJK Symbols & Punctuation
            cp in 0x3400..0x4DBF || // CJK Ext A
            cp in 0x4E00..0x9FFF || // CJK Unified Ideographs
            cp in 0xF900..0xFAFF || // CJK Compatibility Ideographs
            cp in 0xFF01..0xFF60 || // Fullwidth forms
            cp in 0x20000..0x2EE5F ||
            Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN
    }
}

internal fun AndroidVoiceInputController.launchSystemActivityRecognizer(
    resolvedLang: String,
    hasFallback: Boolean,
    isImeVisible: () -> Boolean
): Boolean {
    cancelPendingContinuousRestart()
    cancelReadyWatchdog()
    clearPartialComposingIfNeeded()
    customAsrEngine.cancel()
    destroyRecognizerLocked()

    val sessionId = sessionCounter.incrementAndGet()
    activeSessionId = sessionId
    activeUsingCustomApi = false
    awaitingSystemPrompt = true
    onSystemPromptStarted()

    emitState(
        currentState.copy(
            status = VoiceStatus.LISTENING,
            rmsLevel = 0.08f,
            partialText = "",
            languageTag = resolvedLang,
            errorHint = null,
            isOnDevice = false,
            isCustomApi = false,
            hasPermission = VoicePermissionActivity.hasAudioPermission(context),
            hasVoiceImeFallback = hasFallback,
            hasActivityRecognizerFallback = true,
            continuousMode = continuousMode,
            statusDetail = context.getString(R.string.service_system_voice_prompt)
        )
    )

    val launched = VoiceSystemRecognizerActivity.launchSystemRecognizer(context, resolvedLang) { matches, cancelled ->
        runOnMain {
            if (destroyed || sessionId != activeSessionId) return@runOnMain
            awaitingSystemPrompt = false
            activeSessionId = 0L
            val (_, alts) = VoiceInputLogic.extractPrimaryAndAlternatives(matches, resolvedLang)
            val rawPrimary = matches?.firstOrNull {
                VoiceInputLogic.prepareCommitText(it, "", resolvedLang).isNotEmpty()
            }.orEmpty()
            val finalPreview = VoiceInputLogic.prepareCommitText(rawPrimary, "", resolvedLang)

            if (finalPreview.isNotEmpty()) {
                emitState(
                    currentState.copy(
                        status = VoiceStatus.IDLE,
                        rmsLevel = 0f,
                        partialText = "",
                        lastCommittedText = finalPreview,
                        lastCommittedUtterance = finalPreview,
                        alternatives = alts,
                        errorHint = null,
                        statusDetail = ""
                    )
                )
                onCommitTranscript(rawPrimary, resolvedLang)
            } else if (cancelled) {
                emitState(
                    currentState.copy(
                        status = VoiceStatus.IDLE,
                        rmsLevel = 0f,
                        partialText = "",
                        errorHint = null,
                        statusDetail = ""
                    )
                )
            } else {
                emitState(
                    currentState.copy(
                        status = VoiceStatus.ERROR,
                        rmsLevel = 0f,
                        partialText = "",
                        errorHint = context.getString(R.string.service_system_voice_no_result),
                        statusDetail = ""
                    )
                )
            }
        }
    }
    if (!launched) {
        awaitingSystemPrompt = false
        activeSessionId = 0L
    }
    return launched
}

internal fun AndroidVoiceInputController.createNextStandardRecognizer(
    context: Context,
    canDefaultStandard: Boolean,
    untriedExplicitComponent: ComponentName?
): SpeechRecognizer? {
    if (canDefaultStandard) {
        triedRecognizerKeysInSession.add(AndroidVoiceInputController.KEY_DEFAULT_RECOGNIZER)
        // Also mark the default Settings.Secure component if resolvable so we don't bind the exact same dead service twice!
        AndroidVoiceInputController.resolveDefaultConfiguredRecognizerComponent(context)?.let {
            triedRecognizerKeysInSession.add(it.flattenToShortString())
        }
        val standard = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
        if (standard != null) return standard
    }
    if (untriedExplicitComponent != null) {
        triedRecognizerKeysInSession.add(untriedExplicitComponent.flattenToShortString())
        return runCatching {
            SpeechRecognizer.createSpeechRecognizer(context, untriedExplicitComponent)
        }.getOrNull()
    }
    return null
}

internal fun AndroidVoiceInputController.startCustomApiListening(
    resolvedLang: String,
    hasFallback: Boolean,
    isImeVisible: () -> Boolean,
    overrideConfig: VoiceAsrConfig? = null
) {
    destroyRecognizerLocked()
    cancelReadyWatchdog()
    customAsrEngine.cancel()
    val sessionId = sessionCounter.incrementAndGet()
    activeSessionId = sessionId
    activeUsingCustomApi = true
    receivedSpeechInSession = false

    val configSnapshot = overrideConfig ?: asrConfig
    val ctxHint = runCatching { contextHintProvider() }.getOrDefault("")
    val apiLanguage = if (
        manualLanguageOverride == null &&
        voiceLangMode == VoiceInputLogic.VOICE_LANG_MODE_AUTO
    ) {
        "auto"
    } else {
        resolvedLang
    }

    emitState(
        currentState.copy(
            status = VoiceStatus.LISTENING,
            rmsLevel = 0.02f,
            partialText = "",
            languageTag = resolvedLang,
            errorHint = null,
            isOnDevice = false,
            isCustomApi = true,
            hasPermission = true,
            permissionPermanentlyDenied = false,
            hasVoiceImeFallback = hasFallback,
            continuousMode = continuousMode,
            statusDetail = context.getString(R.string.service_preparing_mic),
            canRetryUpload = false
        )
    )

    customAsrEngine.startRecordingAndTranscribe(
        config = configSnapshot,
        languageTag = apiLanguage,
        contextHint = ctxHint,
        onRmsLevel = { rms ->
            runOnMain {
                if (destroyed || sessionId != activeSessionId) return@runOnMain
                if (currentState.status == VoiceStatus.LISTENING) {
                    updateLiveRms(rms)
                }
            }
        },
        onRecordingReady = {
            runOnMain {
                if (destroyed || sessionId != activeSessionId || currentState.status != VoiceStatus.LISTENING) return@runOnMain
                emitState(
                    currentState.copy(
                        status = VoiceStatus.LISTENING,
                        rmsLevel = 0.1f,
                        errorHint = null,
                        isCustomApi = true,
                        statusDetail = context.getString(R.string.service_listening_auto_transcribe),
                        canRetryUpload = false
                    )
                )
            }
        },
        onTranscribingStarted = {
            runOnMain {
                if (destroyed || sessionId != activeSessionId) return@runOnMain
                emitState(
                    currentState.copy(
                        status = VoiceStatus.PROCESSING,
                        rmsLevel = 0f,
                        errorHint = null,
                        isCustomApi = true,
                        statusDetail = context.getString(R.string.service_api_recognizing_cancel),
                        canRetryUpload = false
                    )
                )
            }
        },
        onComplete = { result ->
            runOnMain {
                if (destroyed || sessionId != activeSessionId) return@runOnMain
                cancelProcessingWatchdog()
                activeSessionId = 0L
                activeUsingCustomApi = false
                val commitPreview = VoiceInputLogic.prepareCommitText(result.text, "", resolvedLang)
                if (result.ok && commitPreview.isNotEmpty()) {
                    emitState(
                        currentState.copy(
                            status = VoiceStatus.IDLE,
                            rmsLevel = 0f,
                            partialText = "",
                            lastCommittedText = commitPreview,
                            lastCommittedUtterance = commitPreview,
                            alternatives = emptyList(),
                            errorHint = null,
                            isOnDevice = false,
                            isCustomApi = true,
                            statusDetail = "",
                            canRetryUpload = false
                        )
                    )
                    onCommitTranscript(result.text, resolvedLang)
                    scheduleContinuousRestartIfEligible(isImeVisible)
                } else {
                    cancelPendingContinuousRestart()
                    emitState(
                        currentState.copy(
                            status = VoiceStatus.ERROR,
                            rmsLevel = 0f,
                            partialText = "",
                            errorHint = result.localizedError(context) ?: context.getString(R.string.service_voice_no_match),
                            isOnDevice = false,
                            isCustomApi = true,
                            statusDetail = "",
                            canRetryUpload = customAsrEngine.hasRetryableAudio()
                        )
                    )
                }
            }
        }
    )
}

internal fun AndroidVoiceInputController.createRecognitionListener(
    sessionId: Long,
    languageTag: String,
    usingOnDevice: Boolean,
    isImeVisible: () -> Boolean
): RecognitionListener {
    return object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (destroyed || sessionId != activeSessionId) return
            cancelReadyWatchdog()
            if (currentState.status != VoiceStatus.LISTENING) return
            if (latestRmsLevel < 0.1f) {
                updateLiveRms(0.1f)
            }
            emitState(
                currentState.copy(
                    status = VoiceStatus.LISTENING,
                    rmsLevel = 0.1f,
                    errorHint = null
                )
            )
        }

        override fun onBeginningOfSpeech() {
            if (destroyed || sessionId != activeSessionId) return
            cancelReadyWatchdog()
            receivedSpeechInSession = true
        }

        override fun onRmsChanged(rmsdB: Float) {
            if (destroyed || sessionId != activeSessionId) return
            if (currentState.status != VoiceStatus.LISTENING) return
            val target = VoiceInputLogic.normalizeRmsDb(rmsdB)
            val smoothed = VoiceInputLogic.smoothRmsLevel(latestRmsLevel, target)
            updateLiveRms(smoothed)
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            if (destroyed || sessionId != activeSessionId) return
            cancelReadyWatchdog()
            if (currentState.status == VoiceStatus.LISTENING) {
                emitState(currentState.copy(status = VoiceStatus.PROCESSING, rmsLevel = 0f))
                scheduleProcessingWatchdog()
            }
        }

        override fun onError(error: Int) {
            if (destroyed || sessionId != activeSessionId) return
            cancelReadyWatchdog()
            cancelProcessingWatchdog()
            val mapped = VoiceInputLogic.mapErrorCodeToHint(error)
            val actuallyHasRecordAudio = VoicePermissionActivity.hasAudioPermission(context)
            val isBackendRejectionOrNetworkFailure = error in setOf(
                SpeechRecognizer.ERROR_CLIENT,
                SpeechRecognizer.ERROR_SERVER,
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                VoiceInputLogic.ERR_SERVER_DISCONNECTED,
                VoiceInputLogic.ERR_LANGUAGE_NOT_SUPPORTED,
                VoiceInputLogic.ERR_LANGUAGE_UNAVAILABLE,
                VoiceInputLogic.ERR_CANNOT_CHECK_SUPPORT,
                VoiceInputLogic.ERR_CANNOT_LISTEN_TO_DOWNLOAD_EVENTS
            ) || (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS && actuallyHasRecordAudio)

            // Graceful cascade: if on-device or broken OEM/GMS RecognitionService failed before user transcript,
            // transparently cascade to other installed RecognitionServices -> fallback API -> System Speech Activity!
            if (
                !userRequestedStop &&
                currentState.partialText.isBlank() &&
                (
                    (usingOnDevice && !fallbackAttemptedInSession && !receivedSpeechInSession && mapped.shouldFallbackFromOnDevice) ||
                        (!receivedSpeechInSession && isBackendRejectionOrNetworkFailure) ||
                        (error == SpeechRecognizer.ERROR_NETWORK || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT)
                    )
            ) {
                clearPartialComposingIfNeeded()
                destroyRecognizerLocked()
                activeSessionId = 0L
                if (
                    tryCascadeAfterPreSpeechFailure(
                        resolvedLang = languageTag,
                        lastErrorHint = context.getString(mapped.hintRes),
                        isImeVisible = isImeVisible
                    )
                ) {
                    return
                }
            }

            // System recognizers may end a live transcript with a timeout or network error.
            val salvagedPartial = if (isImeVisible()) {
                VoiceInputLogic.sanitizeTranscript(currentState.partialText, languageTag)
            } else {
                ""
            }

            cancelPendingContinuousRestart()
            activeSessionId = 0L
            destroyRecognizerLocked()

            if (salvagedPartial.isNotEmpty()) {
                emitState(
                    currentState.copy(
                        status = VoiceStatus.IDLE,
                        rmsLevel = 0f,
                        partialText = "",
                        lastCommittedText = salvagedPartial,
                        lastCommittedUtterance = salvagedPartial,
                        alternatives = emptyList(),
                        errorHint = null
                    )
                )
                commitRecognizedTranscript(salvagedPartial, languageTag)
                return
            }

            clearPartialComposingIfNeeded()
            // Distinguish missing RECORD_AUDIO permission vs OEM RecognitionService rejecting 3rd-party callers!
            val missingMicPerm = error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS && !actuallyHasRecordAudio
            val refinedHint = when {
                error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS && actuallyHasRecordAudio ->
                    context.getString(R.string.service_system_voice_restricted)
                error == SpeechRecognizer.ERROR_NETWORK || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                    context.getString(R.string.service_system_voice_network)
                error == SpeechRecognizer.ERROR_CLIENT ->
                    context.getString(R.string.service_system_voice_unavailable_config)
                else -> context.getString(mapped.hintRes)
            }
            emitState(
                currentState.copy(
                    status = if (mapped.unavailable) VoiceStatus.UNAVAILABLE else VoiceStatus.ERROR,
                    rmsLevel = 0f,
                    partialText = "",
                    errorHint = refinedHint,
                    hasPermission = if (missingMicPerm) false else actuallyHasRecordAudio,
                    hasActivityRecognizerFallback = VoiceSystemRecognizerActivity.isActivityRecognizerAvailable(context)
                )
            )
        }

        override fun onResults(results: Bundle?) {
            if (destroyed || sessionId != activeSessionId) return
            cancelReadyWatchdog()
            cancelProcessingWatchdog()
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val (_, alts) = VoiceInputLogic.extractPrimaryAndAlternatives(matches, languageTag)
            val rawPrimary = matches?.firstOrNull {
                VoiceInputLogic.prepareCommitText(it, "", languageTag).isNotEmpty()
            }.orEmpty()
            val rawToCommit = rawPrimary.ifEmpty { currentState.partialText }
            val finalPreview = VoiceInputLogic.prepareCommitText(rawToCommit, "", languageTag)

            activeSessionId = 0L
            destroyRecognizerLocked()

            if (finalPreview.isNotEmpty()) {
                emitState(
                    currentState.copy(
                        status = VoiceStatus.IDLE,
                        rmsLevel = 0f,
                        partialText = "",
                        lastCommittedText = finalPreview,
                        lastCommittedUtterance = finalPreview,
                        alternatives = alts,
                        errorHint = null,
                        statusDetail = ""
                    )
                )
                commitRecognizedTranscript(rawToCommit, languageTag)
                // Continuous dictation: automatically resume listening after a 180ms breather
                // unless the user tapped Stop or the IME was hidden.
                scheduleContinuousRestartIfEligible(isImeVisible)
            } else {
                clearPartialComposingIfNeeded()
                cancelPendingContinuousRestart()
                emitState(
                    currentState.copy(
                        status = VoiceStatus.ERROR,
                        rmsLevel = 0f,
                        partialText = "",
                        errorHint = context.getString(R.string.service_voice_no_match),
                        statusDetail = ""
                    )
                )
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (destroyed || sessionId != activeSessionId) return
            cancelReadyWatchdog()
            val partials = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val stable = partialResults?.getStringArrayList("android.speech.extra.UNSTABLE_TEXT")
            val bestRaw = buildString {
                val primary = partials?.firstOrNull().orEmpty()
                val unstable = stable?.firstOrNull().orEmpty()
                append(primary)
                if (unstable.isNotEmpty() && !primary.endsWith(unstable)) {
                    if (primary.isNotEmpty()) append(' ')
                    append(unstable)
                }
            }
            val sanitized = VoiceInputLogic.sanitizeTranscript(bestRaw, languageTag)
            if (sanitized.isNotEmpty()) {
                receivedSpeechInSession = true
                if (sanitized != currentState.partialText) {
                    emitState(currentState.copy(partialText = sanitized))
                    hasActivePartialComposing = true
                    onPartialComposingText?.invoke(sanitized)
                }
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }
}
