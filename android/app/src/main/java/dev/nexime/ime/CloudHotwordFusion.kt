package dev.nexime.ime

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Deterministic fusion, freshness, and on-device acceptance for cloud hotwords.
 *
 * Ranking, highest first:
 * 1. An accepted cloud candidate for this key is rank 1 on the next fuse, ahead of network agreement.
 * 2. A search-attested spelling, then a hot-board title whose local reading equals the
 *    full key, or the one title whose reading is at least half typed, ahead of a decoder homophone.
 * 3. Agreement across sources (more sources first).
 * 4. Source tie-break. Chinese: Baidu olimenew, Baidu sugrec, Baidu board, Bing, Google, Toutiao, Bilibili.
 *    English: Google, Bing, Toutiao, then Baidu. Within Baidu, the pinyin decoder outranks sugrec so a
 *    full sugrec page cannot hide olimenew.
 * 5. Earlier index inside the winning source.
 *
 * Each source that returned anything keeps its best item inside the limit, so a nonempty sugrec list
 * cannot drop olimenew, Bing, or Google.
 *
 * Weibo, Douyin aweme.snssdk.com, WeChat, Xiaohongshu, Quark, and Zhihu are not queried.
 */
internal enum class CloudFusionOrigin(val zhRank: Int, val enRank: Int) {
    BAIDU_OLIME(0, 4),
    BAIDU_SUGREC(1, 5),
    BAIDU_BOARD(2, 6),
    BING(3, 1),
    GOOGLE(4, 0),
    TOUTIAO_SUG(5, 2),
    TOUTIAO_BOARD(6, 3),
    BILIBILI_SUG(7, 7),
    BILIBILI_HOT(8, 8);

    fun tieBreak(isEnglish: Boolean): Int = if (isEnglish) enRank else zhRank
}

internal data class HotBoardEntry(
    val boardId: String,
    val title: String,
    val query: String = "",
    val pinned: Boolean = false,
    val origin: CloudFusionOrigin
)

internal data class OlimeHit(
    val word: String,
    val pinyin: String,
    val type: String
)

internal const val HOTWORD_CACHE_TTL_MS = 90_000L
internal const val HOT_BOARD_TTL_MS = 6L * 60L * 60L * 1000L
internal const val BAIDU_REALTIME_BOARD_URL =
    "https://top.baidu.com/api/board?platform=wise&tab=realtime"
internal const val TOUTIAO_HOT_BOARD_URL =
    "https://www.toutiao.com/hot-event/hot-board/?origin=toutiao_pc"
internal const val BILIBILI_HOTWORD_URL =
    "https://s.search.bilibili.com/main/hotword"
internal const val TOUTIAO_SEARCH_SUG_PREFIX =
    "https://www.toutiao.com/2/article/search_sug/?keyword="
internal const val BILIBILI_SUGGEST_PREFIX =
    "https://s.search.bilibili.com/main/suggest?term="
internal const val BAIDU_OLIME_PREFIX =
    "https://olimenew.baidu.com/py?input="

internal fun cacheTtlMsForQuery(query: String): Long =
    if (isHotwordShapedQuery(query)) HOTWORD_CACHE_TTL_MS else CloudSuggestionEngine.CACHE_TTL_MS

/**
 * Hotword-shaped: a digit, a Latin+CJK mix, a short surface (<= 4 code points), or an alphabetic
 * key of at most 12 letters (kemusan, shuilingling). Longer stable pinyin such as
 * heishenhuawukong (16) keeps the 10-minute cache so a circuit-breaker recovery still hits it.
 */
internal fun isHotwordShapedQuery(query: String): Boolean {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return false
    var hasDigit = false
    var hasLatin = false
    var hasCjk = false
    var cp = 0
    var i = 0
    while (i < trimmed.length) {
        val c = trimmed.codePointAt(i)
        when {
            c in '0'.code..'9'.code -> hasDigit = true
            (c in 'a'.code..'z'.code) || (c in 'A'.code..'Z'.code) -> hasLatin = true
            isFusionCjk(c) -> hasCjk = true
        }
        cp++
        i += Character.charCount(c)
    }
    if (hasDigit || (hasLatin && hasCjk)) return true
    if (!hasLatin && hasCjk && cp <= 4) return true
    val alphabetic = trimmed.all { it in 'a'..'z' || it in 'A'..'Z' || it == '\'' }
    return alphabetic && cp <= 12
}

internal fun isDigitHotwordKey(raw: String): Boolean {
    val trimmed = raw.trim()
    if (trimmed.length < 2) return false
    val hasDigit = trimmed.any { it in '0'..'9' }
    val hasLetter = trimmed.any { it in 'a'..'z' || it in 'A'..'Z' }
    return hasDigit && hasLetter
}

/**
 * Search suggestions append an untyped model tail (`iphone16pro`, `华为mate70pro`) and
 * lowercase the official spelling. Keep the span the key actually covers, then restore
 * acronym and product casing that the suggestion flattened.
 */
internal fun fitHotwordSurface(phrase: String, cleanPinyin: String): String {
    val key = cleanPinyin.trim().lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }
    if (key.isEmpty() || phrase.isEmpty()) return phrase
    var i = 0
    while (i < phrase.length) {
        val cp = phrase.codePointAt(i)
        if (cp !in 0x4E00..0x9FFF) break
        i += Character.charCount(cp)
    }
    if (i >= phrase.length) return phrase
    val head = phrase.substring(0, i)
    var j = i
    while (j < phrase.length && phrase[j].isWhitespace()) j++
    val tokenEnd = (j until phrase.length).firstOrNull {
        val ch = phrase[it]
        !(ch.isLetterOrDigit() || ch == '+')
    } ?: phrase.length
    if (tokenEnd <= j) return phrase
    val fitted = stylizeAsciiHotword(trimAsciiToKey(phrase.substring(j, tokenEnd), key))
    if (fitted.isEmpty()) return phrase
    return dropKeyDigitTag(head, fitted, key)
}

/** `bilibili233` → 哔哩哔哩233 still carries the key's own digits. A lettered model (`K80`) stays. */
internal fun dropKeyDigitTag(head: String, fitted: String, key: String): String {
    if (head.isEmpty() || fitted.isEmpty() || !fitted.all { it.isDigit() }) return head + fitted
    if (Character.codePointCount(head, 0, head.length) < 2) return head + fitted
    val keyDigits = key.takeLastWhile { it.isDigit() }
    if (keyDigits.length < 2 || !fitted.startsWith(keyDigits)) return head + fitted
    return head
}

internal fun trimAsciiToKey(token: String, key: String): String {
    val tokenFold = token.lowercase(Locale.ROOT)
    val keyFold = key.lowercase(Locale.ROOT)
    if (keyFold.isEmpty()) return token
    if (tokenFold == keyFold || tokenFold.startsWith(keyFold)) {
        return token.substring(0, keyFold.length.coerceAtMost(token.length))
    }
    var best = 0
    val limit = minOf(tokenFold.length, keyFold.length)
    for (n in 1..limit) {
        if (keyFold.endsWith(tokenFold.substring(0, n))) best = n
    }
    return if (best >= 2) token.substring(0, best) else token
}

internal fun stylizeAsciiHotword(token: String): String {
    val sb = StringBuilder(token.length)
    var i = 0
    while (i < token.length) {
        if (token[i].isLetter()) {
            val start = i
            while (i < token.length && token[i].isLetter()) i++
            val nextIsDigit = i < token.length && token[i].isDigit()
            val prevIsDigit = start > 0 && token[start - 1].isDigit()
            sb.append(stylizeLetterRun(token.substring(start, i), nextIsDigit, prevIsDigit))
        } else {
            sb.append(token[i])
            i++
        }
    }
    val styled = sb.toString()
    if (!token.any { it == ' ' }) return styled
    return styled.split(' ').joinToString(" ") { word ->
        val fold = word.lowercase(Locale.ROOT)
        if (word.length in 1..12 && word.all { it.isLowerCase() } && !isCompletePinyinSyllable(fold)) {
            fold.replaceFirstChar { it.titlecase(Locale.ROOT) }
        } else {
            word
        }
    }
}

private fun stylizeLetterRun(run: String, nextIsDigit: Boolean, prevIsDigit: Boolean): String {
    val fold = run.lowercase(Locale.ROOT)
    if (fold == "iphone") return "iPhone"
    if (fold == "wifi") return "WiFi"
    val onDigit = nextIsDigit || prevIsDigit
    if (onDigit && run.all { it.isLowerCase() } && fold.all { it in ASCII_CONSONANTS } && fold.length in 1..4) {
        return fold.uppercase(Locale.ROOT)
    }
    if (nextIsDigit && run.length == 2 && run.all { it.isLowerCase() }) {
        return fold.uppercase(Locale.ROOT)
    }
    if (nextIsDigit && run.length in 3..8 && run.all { it.isLowerCase() } && !isCompletePinyinSyllable(fold)) {
        return fold.replaceFirstChar { it.titlecase(Locale.ROOT) }
    }
    return run
}

private const val ASCII_CONSONANTS = "bcdfghjklmnpqrstvwxyz"

/**
 * A short model code (SU7, 海豹06) and a spaced Latin product name (model y) share one tier,
 * so the code still beats a generic Han word, while the name the hosts actually agree on
 * stays ahead of a later abbreviation of the same product.
 */
private fun syllableLetters(syllables: List<String>): String =
    syllables.joinToString("") { part ->
        part.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
    }

private fun networkProductTail(text: String): Boolean {
    if (text.isEmpty() || text.length > 16) return false
    val hasDigit = text.any { it.isDigit() }
    if (hasDigit && text.length <= 8 && (text.any { it.isLetter() } || text.all { it.isDigit() })) {
        return true
    }
    if (text.any { it.code in 0x4E00..0x9FFF }) return false
    val hasAsciiLetter = text.any { it in 'a'..'z' || it in 'A'..'Z' }
    return hasAsciiLetter && text.any { it == ' ' }
}

internal data class CloudPinyinQueryPlan(
    val cleanPinyin: String,
    val syllables: List<String>,
    val queryWithDelimiter: String
)

/**
 * Whether a keystroke should ask cloud pinyin.
 * Digit hotwords and length-3 initialisms that are not one complete syllable go through.
 * Wubi and chiboard resegment the raw letters; a short code that is not two or more pinyin
 * syllables stays local. Password, incognito, English, and utility modes stay offline.
 */
internal fun planCloudPinyinQuery(
    rawInput: String,
    expandedCleanPinyin: String,
    expandedSyllables: List<String>,
    schemaId: String,
    privacyHardened: Boolean,
    englishMode: Boolean,
    utilityMode: Boolean,
    auxFilter: String?,
    rawContainsApostrophe: Boolean,
    isShuangpinSchema: Boolean
): CloudPinyinQueryPlan? {
    if (privacyHardened || englishMode || utilityMode || auxFilter != null) return null
    val raw = rawInput.trim()
    if (raw.isEmpty()) return null
    if (isDigitHotwordKey(raw) && raw.length <= 16 &&
        raw.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }
    ) {
        val key = raw.lowercase(Locale.ROOT)
        return CloudPinyinQueryPlan(key, listOf(key), key)
    }

    val schema = ShuangpinDecoder.getSchema(schemaId)
    if (schema.type == SchemaType.WUBI || schema.id == "chiboard") {
        val letters = raw.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
        if (letters.isEmpty() || letters.length != raw.length) return null
        val full = ShuangpinDecoder.fullySegmentedQuanpin(letters) ?: return null
        if (full.size < 2) return null
        val delim = if (rawContainsApostrophe) full.joinToString("'") else letters
        return CloudPinyinQueryPlan(letters, full, delim)
    }

    val letters = expandedCleanPinyin.trim().lowercase(Locale.ROOT)
    if (letters.isEmpty() || !letters.all { it in 'a'..'z' }) return null
    val syls = expandedSyllables
    if (syls.isEmpty()) {
        return if (isAbbrevInitialism(letters)) CloudPinyinQueryPlan(letters, listOf(letters), letters) else null
    }
    val allComplete = syls.all { isCompletePinyinSyllable(it) }
    if (syls.size == 1 && allComplete) return null
    if (isAbbrevInitialism(letters) && !allComplete) {
        return CloudPinyinQueryPlan(letters, listOf(letters), letters)
    }
    if (syls.size >= 2 && letters.length >= 4 && (allComplete || rawContainsApostrophe)) {
        val ambiguousZero = syls.drop(1).any { syl ->
            syl.isNotEmpty() && (syl[0] == 'a' || syl[0] == 'o' || syl[0] == 'e')
        }
        val delim = if (rawContainsApostrophe || isShuangpinSchema || ambiguousZero) {
            syls.joinToString("'")
        } else {
            letters
        }
        return CloudPinyinQueryPlan(letters, syls, delim)
    }
    val rawLetters = raw.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
    if (rawLetters.length in 4..16 && rawLetters.length == raw.length &&
        ShuangpinDecoder.fullySegmentedQuanpin(rawLetters) == null &&
        !isCompletePinyinSyllable(rawLetters)
    ) {
        return CloudPinyinQueryPlan(rawLetters, listOf(rawLetters), rawLetters)
    }
    return null
}

private fun isCompletePinyinSyllable(syl: String): Boolean =
    syl in ShuangpinDecoder.validSyllables || syl == "lue" || syl == "nue"

private fun isAbbrevInitialism(letters: String): Boolean {
    if (!CloudSuggestionEngine.isEligibleCloudInitialism(letters)) return false
    return !isCompletePinyinSyllable(letters)
}

private val SEARCH_DEFINITION_TAILS = listOf(
    "是什么意思",
    "梗什么意思",
    "什么意思",
    "是什么",
    "的意思",
    "什么梗",
    "梗"
)

/**
 * A search query that is the phrase itself, or the phrase plus a definition tail, attests
 * that spelling. Optional 儿 sits between the phrase and the tail (`班味儿是什么意思`).
 * A latin key followed by the same tail attests the letters (`emo什么意思`). A longer latin
 * word (`emotion`, `emoji`) does not.
 */
internal data class SearchAttestation(
    val surface: String,
    val viaEr: Boolean,
    val definitionTail: Boolean
)

internal fun attestedSurface(query: String, syllableCount: Int, cleanPinyin: String): String? =
    searchAttestation(query, syllableCount, cleanPinyin)?.surface

internal fun searchAttestation(query: String, syllableCount: Int, cleanPinyin: String): SearchAttestation? {
    val q = query.trim()
    if (q.isEmpty() || syllableCount <= 0) return null
    val key = cleanPinyin.trim().lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }
    if (key.length in 2..16 && q.lowercase(Locale.ROOT).startsWith(key)) {
        val rest = q.substring(key.length)
        if (rest in SEARCH_DEFINITION_TAILS) {
            return SearchAttestation(key, viaEr = false, definitionTail = true)
        }
    }
    var body = q
    var stripped = false
    for (tail in SEARCH_DEFINITION_TAILS) {
        if (body.endsWith(tail) && body.length > tail.length) {
            body = body.substring(0, body.length - tail.length)
            stripped = true
            break
        }
    }
    var viaEr = false
    if (stripped && body.endsWith("儿") && body.length > 1) {
        val withoutEr = body.dropLast(1)
        if (withoutEr.codePointCount(0, withoutEr.length) == syllableCount) {
            body = withoutEr
            viaEr = true
        }
    }
    if (body.isEmpty() || body.codePointCount(0, body.length) != syllableCount) return null
    var i = 0
    while (i < body.length) {
        val cp = body.codePointAt(i)
        if (!isBoardHanzi(cp)) return null
        i += Character.charCount(cp)
    }
    return SearchAttestation(body, viaEr, definitionTail = stripped)
}

internal fun normalizeFusionKey(text: String, isEnglish: Boolean): String {
    val trimmed = text.trim().replace(Regex("\\s+"), " ")
    return if (isEnglish) {
        trimmed.lowercase(Locale.ROOT)
    } else {
        buildString(trimmed.length) {
            for (ch in trimmed) {
                append(if (ch in 'A'..'Z') ch.lowercaseChar() else ch)
            }
        }
    }
}

internal fun normalizeCloudMemoryKey(raw: String): String {
    val trimmed = raw.trim()
    return buildString(trimmed.length) {
        for (ch in trimmed) {
            if (ch == '\'' || ch == '’') continue
            append(if (ch in 'A'..'Z') ch.lowercaseChar() else ch)
        }
    }
}

/**
 * Syllable initials of a 3-to-6-syllable reading, such as ke/dao/le → kdl.
 * A two-syllable word stays on its full key. An initialism typed as one token
 * is already that key, so it is not aliased again.
 */
internal fun syllableInitialismAlias(syllables: List<String>): String? {
    if (syllables.size !in 3..6) return null
    val alias = buildString(syllables.size) {
        for (syl in syllables) {
            val letter = syl.firstOrNull { it in 'a'..'z' || it in 'A'..'Z' } ?: return null
            append(letter.lowercaseChar())
        }
    }
    val full = buildString {
        for (syl in syllables) {
            for (ch in syl) {
                if (ch in 'a'..'z' || ch in 'A'..'Z') append(ch.lowercaseChar())
            }
        }
    }
    if (alias.length !in 3..6 || alias == full) return null
    return alias
}

internal fun acceptanceMemoryKeys(primary: String, syllables: List<String>): List<String> {
    val key = normalizeCloudMemoryKey(primary)
    if (key.isEmpty()) return emptyList()
    val alias = syllableInitialismAlias(syllables)
    return if (alias != null && alias != key) listOf(key, alias) else listOf(key)
}

internal fun cloudAcceptanceMemoryKey(
    source: String,
    cleanPinyin: String,
    rawInput: String,
    previousWord: String
): String? {
    if (source != "cloud_pinyin" && source != "cloud_assoc") return null
    val rawKey = when (source) {
        "cloud_pinyin" -> cleanPinyin.ifBlank { rawInput }
        else -> previousWord
    }
    val key = normalizeCloudMemoryKey(rawKey)
    return key.ifEmpty { null }
}

/**
 * Local accept memory. Capped, process-local, never uploaded.
 * Password and incognito callers pass [privacyHardened] and are not stored.
 */
internal class CloudAdaptationMemory(
    private val maxKeys: Int = 32,
    private val maxPerKey: Int = 3
) {
    private val lock = Any()
    private val map = object : LinkedHashMap<String, ArrayDeque<String>>(maxKeys + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ArrayDeque<String>>?): Boolean {
            return size > maxKeys
        }
    }

    fun record(key: String, text: String, privacyHardened: Boolean) {
        if (privacyHardened) return
        val k = normalizeCloudMemoryKey(key)
        val t = text.trim()
        if (k.isEmpty() || t.isEmpty()) return
        synchronized(lock) {
            val dq = map.getOrPut(k) { ArrayDeque() }
            val norm = normalizeFusionKey(t, isEnglish = false)
            val kept = ArrayDeque<String>()
            for (existing in dq) {
                if (normalizeFusionKey(existing, isEnglish = false) != norm) kept.add(existing)
            }
            kept.addFirst(t)
            while (kept.size > maxPerKey) kept.removeLast()
            map[k] = kept
        }
    }

    fun acceptedTexts(key: String): List<String> {
        val k = normalizeCloudMemoryKey(key)
        if (k.isEmpty()) return emptyList()
        synchronized(lock) {
            return map[k]?.toList().orEmpty()
        }
    }

    fun clear() {
        synchronized(lock) { map.clear() }
    }
}

internal fun fuseCloudCandidates(
    buckets: List<Pair<CloudFusionOrigin, List<RichCandidate>>>,
    isEnglish: Boolean,
    limit: Int,
    associationPrefix: String = "",
    localContinuations: List<String> = emptyList()
): List<RichCandidate> {
    if (limit <= 0 || buckets.isEmpty()) return emptyList()
    data class Acc(
        var candidate: RichCandidate,
        val origins: LinkedHashSet<CloudFusionOrigin>,
        var bestTie: Int,
        var bestIndex: Int,
        var attested: Boolean,
        val attestingOrigins: MutableSet<CloudFusionOrigin>,
        var echo: Boolean = false
    )
    val map = LinkedHashMap<String, Acc>()
    for ((origin, list) in buckets) {
        val tie = origin.tieBreak(isEnglish)
        list.forEachIndexed { index, cand ->
            val text = cand.text.trim()
            if (text.isEmpty()) return@forEachIndexed
            val key = normalizeFusionKey(text, isEnglish)
            val existing = map[key]
            if (existing == null) {
                val attesting = if (cand.searchAttested) mutableSetOf(origin) else mutableSetOf()
                map[key] = Acc(cand, linkedSetOf(origin), tie, index, cand.searchAttested, attesting)
            } else {
                if (cand.searchAttested) {
                    existing.attested = true
                    existing.attestingOrigins.add(origin)
                }
                existing.origins.add(origin)
                val previousSyllables = existing.candidate.matchedSyllables
                if (tie < existing.bestTie || (tie == existing.bestTie && index < existing.bestIndex)) {
                    existing.bestTie = tie
                    existing.bestIndex = index
                    existing.candidate = cand
                }
                val syllables = existing.candidate.matchedSyllables ?: previousSyllables ?: cand.matchedSyllables
                if (syllables != null && existing.candidate.matchedSyllables == null) {
                    existing.candidate = existing.candidate.copy(matchedSyllables = syllables)
                }
            }
        }
    }
    if (map.isEmpty()) return emptyList()
    val associationsOnly = map.values.all { it.candidate.source == "cloud_assoc" }
    if (associationsOnly) {
        for (acc in map.values) acc.attested = acc.attestingOrigins.size >= 2
    }
    if (!isEnglish) {
        val hanLens = HashSet<Int>()
        for (acc in map.values) {
            val text = acc.candidate.text
            if (text.isNotEmpty() && text.all { isFusionCjk(it.code) }) {
                hanLens.add(Character.codePointCount(text, 0, text.length))
            }
        }
        for (acc in map.values) {
            val text = acc.candidate.text
            val len = Character.codePointCount(text, 0, text.length)
            if (len in 3..6 && text.all { it in 'a'..'z' || it in 'A'..'Z' } && len in hanLens) {
                acc.attested = false
                acc.echo = true
            }
        }
    }
    val olimeTie = CloudFusionOrigin.BAIDU_OLIME.tieBreak(isEnglish = false)
    if (!isEnglish) {
        val headSyllables = map.values.firstOrNull { acc ->
            CloudFusionOrigin.BAIDU_OLIME in acc.origins &&
                acc.bestTie == olimeTie &&
                acc.bestIndex == 0
        }?.candidate?.matchedSyllables
        if (headSyllables != null) {
            val headLetters = syllableLetters(headSyllables)
            for (acc in map.values) {
                val syllables = acc.candidate.matchedSyllables
                // 反感 and 方案 share the letters fangan. A search hit on the other split
                // must not outrank the decoder. 搞快点 and 刚看到 do not share letters, so
                // a doubled-title attestation stays.
                if (acc.attested && syllables != null && syllables != headSyllables &&
                    headLetters.isNotEmpty() && syllableLetters(syllables) == headLetters
                ) {
                    acc.attested = false
                }
            }
        }
    }
    val ranked = map.values.sortedWith(
        compareByDescending<Acc> { it.attested }
            .thenByDescending { if (associationsOnly && it.attested) it.attestingOrigins.size else 0 }
            .thenBy { acc ->
                val text = acc.candidate.text
                if (isEnglish && text.length == 3 && text.all { it.isLetter() }) 0 else 1
            }
            .thenByDescending { acc ->
                !isEnglish && !acc.echo &&
                    CloudFusionOrigin.BAIDU_OLIME in acc.origins &&
                    acc.bestTie == olimeTie &&
                    acc.bestIndex == 0
            }
            .thenBy { it.echo }
            .thenBy { acc ->
                // Bilibili233 is the key typed back. A Han name from the same key stays ahead.
                // RTX5090 and WiFi6 are shorter than this gate, so a model code still leads.
                val text = acc.candidate.text
                !isEnglish && text.length > 8 && text.none { it.code in 0x4E00..0x9FFF } &&
                    map.values.any { other ->
                        other.candidate.text.any { it.code in 0x4E00..0x9FFF }
                    }
            }
            .thenByDescending { acc ->
                !isEnglish && networkProductTail(acc.candidate.text)
            }
            .thenByDescending { it.origins.size }
            .thenBy { it.bestTie }
            .thenBy { it.bestIndex }
            .thenBy { normalizeFusionKey(it.candidate.text, isEnglish) }
    )
    val originBest = LinkedHashMap<CloudFusionOrigin, Acc>()
    for (acc in ranked) {
        for (origin in acc.origins) {
            if (origin !in originBest) originBest[origin] = acc
        }
    }
    val chosen = LinkedHashMap<String, RichCandidate>()
    for (acc in ranked) {
        if (!acc.attested) break
        val key = normalizeFusionKey(acc.candidate.text, isEnglish)
        if (key !in chosen) chosen[key] = acc.candidate
        if (chosen.size >= limit) break
    }
    val originOrder = CloudFusionOrigin.entries.sortedBy { it.tieBreak(isEnglish) }
    for (origin in originOrder) {
        val acc = originBest[origin] ?: continue
        val key = normalizeFusionKey(acc.candidate.text, isEnglish)
        if (key !in chosen) chosen[key] = acc.candidate
        if (chosen.size >= limit) break
    }
    for (acc in ranked) {
        if (chosen.size >= limit) break
        val key = normalizeFusionKey(acc.candidate.text, isEnglish)
        if (key !in chosen) chosen[key] = acc.candidate
    }
    if (chosen.isNotEmpty() && associationsOnly) {
        val headKey = chosen.keys.first()
        if (isEnglish && associationPrefix.length in 2..3 &&
            associationPrefix.all { it in 'a'..'z' || it in 'A'..'Z' } &&
            headKey.length > associationPrefix.length &&
            headKey.startsWith(associationPrefix, ignoreCase = true)
        ) {
            val corroborated = ranked.filter { acc ->
                val tail = acc.candidate.text
                if (tail.length < 2 || !tail.all { it in 'a'..'z' || it in 'A'..'Z' }) return@filter false
                val joinedKey = normalizeFusionKey(associationPrefix + tail, isEnglish = true)
                val glued = map[joinedKey]
                joinedKey != headKey && glued != null && glued.origins.any { it !in acc.origins }
            }.singleOrNull()
            if (corroborated != null) {
                val key = normalizeFusionKey(corroborated.candidate.text, isEnglish = true)
                val joinedKey = normalizeFusionKey(associationPrefix + corroborated.candidate.text, isEnglish = true)
                val spaced = listOf(corroborated.candidate) +
                    chosen.filterKeys { it != key && it != joinedKey }.values
                return spaced.take(limit).mapIndexed { index, candidate ->
                    candidate.copy(score = 220.0 - index * 3.5)
                }
            }
        }
        val headAcc = ranked.firstOrNull {
            normalizeFusionKey(it.candidate.text, isEnglish) == headKey
        }
        val headText = headAcc?.candidate?.text.orEmpty()
        if (headAcc != null && !networkProductTail(headText) && headText.none { it.isDigit() }) {
            val agreed = ranked.asSequence()
                .filter { acc ->
                    val text = acc.candidate.text
                    acc.origins.size >= headAcc.origins.size + 2 &&
                        text.length in 2..4 &&
                        text.all { it.code in 0x4E00..0x9FFF } &&
                        !acc.echo
                }
                .maxByOrNull { it.origins.size }
            if (agreed != null) {
                val key = normalizeFusionKey(agreed.candidate.text, isEnglish)
                if (key != headKey && key in chosen) {
                    val moved = chosen.remove(key)
                    val rest = chosen.entries.map { it.key to it.value }
                    chosen.clear()
                    if (moved != null) chosen[key] = moved
                    for ((k, v) in rest) chosen[k] = v
                }
            }
        }
        val dictionaryTail = setOf(
            "的拼音", "怎么读", "什么意思", "啥意思", "的英文", "的意思", "的读音",
            "官网", "的笔顺", "的近义词"
        )
        val weakHead = chosen.keys.firstOrNull()?.let { key ->
            ranked.firstOrNull {
                normalizeFusionKey(it.candidate.text, isEnglish) == key
            }?.candidate?.text
        }.orEmpty()
        if (weakHead in dictionaryTail) {
            fun extensions(text: String): Int = ranked.count { other ->
                val otherText = other.candidate.text
                otherText != text && otherText.startsWith(text)
            }
            val continuation = ranked.asSequence()
                .filter { acc ->
                    val text = acc.candidate.text
                    text.length in 2..4 &&
                        text.all { it.code in 0x4E00..0x9FFF } &&
                        text !in dictionaryTail &&
                        extensions(text) >= 2
                }
                .maxByOrNull { extensions(it.candidate.text) }
            if (continuation != null) {
                val key = normalizeFusionKey(continuation.candidate.text, isEnglish)
                val moved = chosen.remove(key) ?: continuation.candidate
                val rest = chosen.entries.map { it.key to it.value }
                chosen.clear()
                chosen[key] = moved
                for ((k, v) in rest) {
                    if (chosen.size >= limit) break
                    chosen[k] = v
                }
            }
        }
        val currentHead = chosen.keys.first()
        val currentText = chosen.values.first().text
        if (!isEnglish && currentHead !in localContinuations && map[currentHead]?.attested != true &&
            !networkProductTail(currentText) && currentText.none { it.isDigit() }
        ) {
            for (word in localContinuations) {
                if (word.length !in 1..3 || !word.all { isFusionCjk(it.code) }) continue
                val exact = map[word]?.candidate
                val extending = if (exact == null) ranked.filter { acc ->
                    val text = acc.candidate.text
                    text !in dictionaryTail && text.length > word.length && text.startsWith(word)
                } else emptyList()
                val matched = exact ?: extending.firstOrNull()?.candidate?.takeIf {
                    extending.flatMap { it.origins }.toSet().size >= 2
                }?.copy(id = "cloud_assoc_boundary_$word", text = word)
                if (matched != null) {
                    chosen.remove(word)
                    val rest = chosen.entries.map { it.key to it.value }
                    chosen.clear()
                    chosen[word] = matched
                    for ((key, candidate) in rest) {
                        if (chosen.size >= limit) break
                        chosen[key] = candidate
                    }
                    break
                }
            }
        }
    }
    return chosen.values.mapIndexed { index, cand ->
        cand.copy(score = 220.0 - index * 3.5)
    }
}

/**
 * Accepted text becomes rank 1 on the next fuse for this key, including when the network
 * still has it lower and when the network list is empty.
 */
internal fun promoteAcceptedToTop(
    ranked: List<RichCandidate>,
    acceptedRecentFirst: List<String>,
    isEnglish: Boolean,
    limit: Int,
    source: String,
    consumedSyllables: Int?
): List<RichCandidate> {
    if (limit <= 0) return emptyList()
    val pool = ranked.toMutableList()
    val promoted = ArrayList<RichCandidate>(acceptedRecentFirst.size)
    for (raw in acceptedRecentFirst) {
        val text = raw.trim()
        if (text.isEmpty()) continue
        val key = normalizeFusionKey(text, isEnglish)
        val idx = pool.indexOfFirst { normalizeFusionKey(it.text, isEnglish) == key }
        if (idx >= 0) {
            promoted.add(pool.removeAt(idx))
        } else if (promoted.none { normalizeFusionKey(it.text, isEnglish) == key }) {
            promoted.add(
                RichCandidate(
                    id = "cloud_mem_${promoted.size}_$text",
                    text = text,
                    score = 0.0,
                    source = source,
                    caption = CandidateCaption(R.string.service_cloud),
                    consumedSyllables = consumedSyllables
                )
            )
        }
    }
    val merged = promoted.map { it.copy(acceptedMemory = true) } + pool
    return merged.take(limit).mapIndexed { index, cand ->
        cand.copy(score = 230.0 - index * 3.5)
    }
}

internal fun parseBaiduRealtimeBoard(jsonBody: String): List<HotBoardEntry> =
    parseHotBoardWords(jsonBody, boardId = "baidu_realtime", origin = CloudFusionOrigin.BAIDU_BOARD)

internal fun parseToutiaoHotBoard(jsonBody: String): List<HotBoardEntry> {
    if (jsonBody.isBlank()) return emptyList()
    val root = runCatching { JSONObject(jsonBody) }.getOrNull() ?: return emptyList()
    val out = ArrayList<HotBoardEntry>(64)
    appendToutiaoArray(root.optJSONArray("data"), pinned = false, out)
    appendToutiaoArray(root.optJSONArray("fixed_top_data"), pinned = true, out)
    if (out.isEmpty()) {
        val dataObj = root.optJSONObject("data")
        if (dataObj != null) {
            appendToutiaoArray(dataObj.optJSONArray("data"), pinned = false, out)
            appendToutiaoArray(dataObj.optJSONArray("fixed_top_data"), pinned = true, out)
        }
    }
    return dedupeBoard(out)
}

internal fun parseBilibiliHotword(jsonBody: String): List<HotBoardEntry> {
    if (jsonBody.isBlank()) return emptyList()
    val root = runCatching { JSONObject(jsonBody) }.getOrNull() ?: return emptyList()
    if (root.has("code") && root.optInt("code", -1) != 0) return emptyList()
    val list = root.optJSONArray("list") ?: return emptyList()
    val out = ArrayList<HotBoardEntry>(list.length())
    for (i in 0 until list.length()) {
        val obj = list.optJSONObject(i) ?: continue
        val show = obj.optString("show_name").trim()
        val keyword = obj.optString("keyword").trim()
        val title = show.ifEmpty { keyword }
        if (!usableBoardTitle(title)) continue
        out.add(
            HotBoardEntry(
                boardId = "bilibili_hot",
                title = title,
                query = keyword.takeIf { it.isNotEmpty() && it != title }.orEmpty(),
                pinned = false,
                origin = CloudFusionOrigin.BILIBILI_HOT
            )
        )
    }
    return dedupeBoard(out)
}

internal fun parseToutiaoSugKeywords(jsonBody: String): List<String> =
    collectStringFields(jsonBody, keys = listOf("keyword"))

/**
 * A repeated slang title such as 搞快点搞快点 is the same phrase said twice.
 * Halving it is only valid when both halves are identical and each half is at least two characters.
 */
internal fun collapseDoubledCjk(phrase: String): String {
    val units = ArrayList<String>()
    var i = 0
    while (i < phrase.length) {
        val cp = phrase.codePointAt(i)
        units.add(String(Character.toChars(cp)))
        i += Character.charCount(cp)
    }
    if (units.size < 4 || units.size % 2 != 0) return phrase
    val half = units.size / 2
    for (k in 0 until half) {
        if (units[k] != units[half + k]) return phrase
    }
    return units.take(half).joinToString("")
}

internal fun parseBilibiliInitialismPhrases(
    jsonBody: String,
    cleanPinyin: String,
    limit: Int
): List<RichCandidate> {
    if (limit <= 0 || cleanPinyin.isBlank()) return emptyList()
    val out = ArrayList<RichCandidate>()
    val seen = HashSet<String>()
    for (raw in parseBilibiliSuggestValues(jsonBody)) {
        val phrase = leadingHanRun(raw) ?: continue
        val collapsed = collapseDoubledCjk(phrase)
        val text = collapsed
        if (!seen.add(text)) continue
        val distinct = collapsed.codePoints().distinct().count()
        out.add(
            RichCandidate(
                id = "cloud_bili_${out.size}_$text",
                text = text,
                score = 0.0,
                source = "cloud_pinyin",
                caption = CandidateCaption(R.string.service_cloud),
                searchAttested = collapsed != phrase && distinct >= 2
            )
        )
        if (out.size >= limit) break
    }
    return out
}

private fun leadingHanRun(raw: String): String? {
    val sb = StringBuilder()
    var i = 0
    var cjk = 0
    while (i < raw.length && cjk < 8) {
        val cp = raw.codePointAt(i)
        if (cp !in 0x4E00..0x9FFF) break
        sb.appendCodePoint(cp)
        cjk++
        i += Character.charCount(cp)
    }
    if (cjk < 2) return null
    return sb.toString()
}

/**
 * Hosts sometimes continue a short initialism (`yyd` → `yyds`, `yyds什么意思`).
 * Follow that continuation only when it is the clear leader: at least three
 * suggestions, and strictly ahead of the next token. A digit glued on (`pyqt5`)
 * does not count as `pyqt`.
 */
internal fun agreedLongerInitialism(suggestions: List<String>, key: String): String? {
    val clean = key.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
    if (clean.length !in 3..5) return null
    val counts = LinkedHashMap<String, Int>()
    for (raw in suggestions) {
        val s = raw.trim().lowercase(Locale.ROOT)
        var i = 0
        while (i < s.length && s[i] in 'a'..'z') i++
        if (i <= clean.length || i > 6) continue
        val token = s.substring(0, i)
        if (!token.startsWith(clean)) continue
        if (i < s.length) {
            val next = s[i]
            if (next in 'a'..'z' || next in '0'..'9') continue
        }
        counts[token] = (counts[token] ?: 0) + 1
    }
    if (counts.isEmpty()) return null
    val ranked = counts.entries.sortedByDescending { it.value }
    val best = ranked[0]
    val second = ranked.getOrNull(1)?.value ?: 0
    return if (best.value >= 3 && best.value > second) best.key else null
}

internal fun parseBilibiliSuggestValues(jsonBody: String): List<String> {
    if (jsonBody.isBlank()) return emptyList()
    val root = runCatching { JSONObject(jsonBody) }.getOrNull() ?: return emptyList()
    if (root.has("code") && root.optInt("code", -1) != 0) return emptyList()
    val tags = root.optJSONObject("result")?.optJSONArray("tag") ?: return emptyList()
    val out = ArrayList<String>(tags.length())
    for (i in 0 until tags.length()) {
        val obj = tags.optJSONObject(i) ?: continue
        val value = obj.optString("value").trim().ifEmpty { obj.optString("name").trim() }
        if (value.isNotEmpty()) out.add(value)
    }
    return out.distinct()
}

internal fun parseBaiduOlimeHits(jsonBody: String): List<OlimeHit> {
    if (jsonBody.isBlank()) return emptyList()
    val root = runCatching { JSONObject(jsonBody) }.getOrNull() ?: return emptyList()
    if (!olimeStatusOk(root)) return emptyList()
    val found = ArrayList<OlimeHit>(16)
    collectOlime(root, found)
    val seen = HashSet<String>()
    return found.filter { seen.add(it.word) }
}

internal fun matchingBoardQueries(
    entries: List<HotBoardEntry>,
    key: String,
    pinyinMode: Boolean,
    syllablesOf: (String) -> Set<String> = { emptySet() }
): List<Pair<CloudFusionOrigin, String>> {
    if (entries.isEmpty() || key.isBlank()) return emptyList()
    val foldedKey = foldBoardKey(key)
    val exact = ArrayList<Pair<CloudFusionOrigin, String>>(8)
    val loose = ArrayList<Pair<CloudFusionOrigin, String>>(8)
    val ordered = entries.sortedBy { if (it.pinned) 1 else 0 }
    val perOrigin = HashMap<CloudFusionOrigin, Int>()
    for (entry in ordered) {
        val title = entry.title.trim()
        if (title.isEmpty()) continue
        val hit = if (pinyinMode) {
            boardTitleHit(entry, foldedKey, syllablesOf)
        } else if (title.startsWith(key.trim())) {
            BoardHit.LOOSE
        } else {
            null
        }
        if (hit == null) continue
        val n = perOrigin[entry.origin] ?: 0
        if (n >= 3) continue
        perOrigin[entry.origin] = n + 1
        val slot = if (hit == BoardHit.EXACT) exact else loose
        slot.add(entry.origin to title)
    }
    return exact + loose
}

/**
 * A hot-board title of 3 to 6 syllables can be typed by its syllable initials
 * when no other current title shares those initials. A longer title is not
 * matched by a prefix of its initials, and two titles with the same initials
 * are left to the decoder.
 */
internal fun uniqueBoardInitialism(
    entries: List<HotBoardEntry>,
    key: String,
    syllablesOf: (String) -> Set<String> = { emptySet() }
): String? {
    val folded = foldBoardKey(key)
    if (folded.length !in 3..6 || folded.any { it !in 'a'..'z' }) return null
    val hits = ArrayList<String>(4)
    for (entry in entries) {
        val title = entry.title.trim()
        if (title.isEmpty()) continue
        if (title.codePointCount(0, title.length) !in 1..48) continue
        val columns = boardSyllableColumns(title, syllablesOf) ?: continue
        if (columns.size != folded.length) continue
        val initials = buildString(folded.length) {
            for (col in columns) {
                val syl = col.firstOrNull().orEmpty()
                if (syl.isEmpty() || syl[0] !in 'a'..'z') return@buildString
                append(syl[0])
            }
        }
        if (initials == folded) hits.add(title)
    }
    return hits.distinct().singleOrNull()
}

internal fun exactBoardTitles(
    entries: List<HotBoardEntry>,
    key: String,
    syllablesOf: (String) -> Set<String> = { emptySet() }
): List<String> {
    val foldedKey = foldBoardKey(key)
    if (foldedKey.isEmpty()) return emptyList()
    val out = ArrayList<String>(4)
    for (entry in entries) {
        if (boardTitleHit(entry, foldedKey, syllablesOf) == BoardHit.EXACT) out.add(entry.title.trim())
    }
    return out.distinct()
}

/**
 * An exact board reading is the surface the user asked for. It stays ahead of a decoder
 * string that only shares some characters, and it is inserted even when fusion's origin
 * cap would have dropped that board.
 */
/**
 * One board title whose reading the key has already covered by at least half, and by at
 * least two syllables. Two titles that both qualify are left unpinned so a shared prefix
 * does not bury the decoder.
 */
internal fun dominantPrefixBoardTitle(
    entries: List<HotBoardEntry>,
    key: String,
    syllablesOf: (String) -> Set<String> = { emptySet() }
): String? {
    val foldedKey = foldBoardKey(key)
    if (foldedKey.length < 8) return null
    val hits = ArrayList<String>(4)
    for (entry in entries) {
        if (entry.pinned) continue
        val title = entry.title.trim()
        if (title.isEmpty()) continue
        if (entry.title.codePointCount(0, entry.title.length) !in 1..48) continue
        val columns = boardSyllableColumns(title, syllablesOf) ?: continue
        val used = columnsConsumed(columns, foldedKey) ?: continue
        if (used >= columns.size) continue
        if (used >= 2 && used * 2 >= columns.size) hits.add(title)
    }
    return hits.distinct().singleOrNull()
}

internal fun pinExactBoardTitles(
    ranked: List<RichCandidate>,
    exactTitles: List<String>
): List<RichCandidate> {
    if (exactTitles.isEmpty()) return ranked
    val rest = ranked.toMutableList()
    val pinned = ArrayList<RichCandidate>(exactTitles.size)
    for (raw in exactTitles) {
        val title = raw.trim()
        if (title.isEmpty()) continue
        val idx = rest.indexOfFirst { it.text.trim() == title }
        if (idx >= 0) {
            pinned.add(rest.removeAt(idx).copy(boardExact = true))
        } else if (pinned.none { it.text.trim() == title }) {
            pinned.add(
                RichCandidate(
                    id = "cloud_py_board_exact_$title",
                    text = title,
                    score = 0.0,
                    source = "cloud_pinyin",
                    caption = CandidateCaption(R.string.service_cloud),
                    boardExact = true
                )
            )
        }
    }
    return pinned + rest
}

/**
 * An exact board title, a definition-attested spelling, or a word the user already
 * accepted becomes the primary candidate, including when a local segmentation differs.
 * An ordinary cloud suggestion stays behind a real local word. A raw fallback has
 * nothing local to protect, so the fused cloud head takes that slot.
 */
internal fun preemptHotwordOnPrimary(
    primary: List<RichCandidate>,
    cloud: List<RichCandidate>
): List<RichCandidate> {
    if (cloud.isEmpty()) return primary
    val top = primary.firstOrNull()
    val attested = cloud.firstOrNull { it.acceptedMemory || it.boardExact || it.searchAttested }
    val hot = attested ?: if (top == null || top.source == "raw_fallback") {
        cloud.first()
    } else {
        return primary
    }
    if (top?.text == hot.text) return primary
    return listOf(hot) + primary.filter { it.text != hot.text }
}

/**
 * The decoder's own first candidate stays, unless the other host's first candidate
 * is a same-length Han word the decoder never offered and the lexicon weighs more.
 * 张伟 (584) replaces 张威 (absent). 元神 (377) does not replace 原神 (20000).
 */
internal fun preferFrequentHomophone(
    fused: List<RichCandidate>,
    olime: List<RichCandidate>,
    google: List<RichCandidate>,
    weightOf: (String) -> Int
): List<RichCandidate> {
    if (fused.isEmpty() || olime.isEmpty() || google.isEmpty()) return fused
    val head = fused.first()
    val olimeHead = olime.first()
    if (head.text != olimeHead.text) return fused
    val googleHead = google.first()
    if (googleHead.text == head.text || olime.any { it.text == googleHead.text }) return fused
    val replacement = googleHead.text
    val current = head.text
    if (replacement.length != current.length) return fused
    if (!replacement.all { it.code in 0x4E00..0x9FFF }) return fused
    if (!current.all { it.code in 0x4E00..0x9FFF }) return fused
    val headReading = syllableLetters(head.matchedSyllables.orEmpty())
    val googleReading = syllableLetters(googleHead.matchedSyllables.orEmpty())
    if (headReading.isEmpty() || headReading != googleReading) return fused
    if (weightOf(replacement) <= weightOf(current)) return fused
    return listOf(googleHead.copy(source = "cloud_pinyin")) + fused.filter { it.text != replacement }
}

private enum class BoardHit { EXACT, LOOSE }

private fun boardTitleHit(
    entry: HotBoardEntry,
    foldedKey: String,
    syllablesOf: (String) -> Set<String>
): BoardHit? {
    if (foldedKey.isEmpty()) return null
    val titleLen = entry.title.codePointCount(0, entry.title.length)
    if (titleLen !in 1..48) return null
    val stored = foldBoardKey(entry.query)
    if (stored.isNotEmpty() && stored == foldedKey) return BoardHit.EXACT
    val columns = boardSyllableColumns(entry.title, syllablesOf)
    if (columns != null) {
        when (coverKind(columns, foldedKey)) {
            BoardHit.EXACT -> return BoardHit.EXACT
            BoardHit.LOOSE -> return BoardHit.LOOSE
            null -> Unit
        }
    }
    val titleFold = foldBoardKey(entry.title)
    val hasDigit = entry.title.any { it in '0'..'9' }
    if (titleFold.isNotEmpty() && hasDigit && titleLen <= 16) {
        if (titleFold == foldedKey) return BoardHit.EXACT
        if (titleFold.startsWith(foldedKey) || foldedKey.startsWith(titleFold)) return BoardHit.LOOSE
    }
    return null
}

private fun boardSyllableColumns(
    title: String,
    syllablesOf: (String) -> Set<String>
): List<List<String>>? {
    val columns = ArrayList<List<String>>(title.length)
    var i = 0
    while (i < title.length) {
        val cp = title.codePointAt(i)
        i += Character.charCount(cp)
        if (isSkippableBoardChar(cp)) continue
        val ch = String(Character.toChars(cp))
        when {
            cp in 'A'.code..'Z'.code || cp in 'a'.code..'z'.code || cp in '0'.code..'9'.code ->
                columns.add(listOf(ch.lowercase(Locale.ROOT)))
            isBoardHanzi(cp) -> {
                val options = syllableOptions(ch, syllablesOf)
                if (options.isEmpty()) return null
                columns.add(options)
            }
        }
    }
    return columns.takeIf { it.isNotEmpty() }
}

private fun syllableOptions(ch: String, syllablesOf: (String) -> Set<String>): List<String> {
    val lex = syllablesOf(ch)
        .map { it.lowercase(Locale.ROOT).filter { c -> c in 'a'..'z' } }
        .filter { it.isNotEmpty() }
        .distinct()
    val curated = ExternalDictImporter.CURATED_PRIMARY_POLYPHONES[ch]
    if (curated == null) return lex
    if (lex.isEmpty()) return listOf(curated)
    return listOf(curated) + lex.filter { it != curated }
}

private fun columnsConsumed(columns: List<List<String>>, key: String): Int? {
    var states = hashSetOf(0)
    for (col in columns.indices) {
        if (key.length in states) return col
        val next = HashSet<Int>()
        for (pos in states) {
            if (pos >= key.length) continue
            for (syl in columns[col]) {
                if (syl.isNotEmpty() && key.startsWith(syl, pos)) next.add(pos + syl.length)
            }
        }
        if (next.isEmpty()) return null
        states = next
    }
    return if (key.length in states) columns.size else null
}

private fun coverKind(columns: List<List<String>>, key: String): BoardHit? {
    // Positions in the key reached after zero columns. Every reading is tried.
    // A depth-first cap drops the last reading of a long polyphone title.
    var states = hashSetOf(0)
    var prefix = false
    var consumedAll = true
    for (col in columns.indices) {
        if (key.length in states && col >= 2 && key.length >= 8) prefix = true
        val next = HashSet<Int>()
        for (pos in states) {
            if (pos >= key.length) continue
            for (syl in columns[col]) {
                if (syl.isNotEmpty() && key.startsWith(syl, pos)) next.add(pos + syl.length)
            }
        }
        if (next.isEmpty()) {
            consumedAll = false
            break
        }
        states = next
    }
    return when {
        consumedAll && key.length in states -> BoardHit.EXACT
        prefix -> BoardHit.LOOSE
        else -> null
    }
}

private fun foldBoardKey(raw: String): String =
    raw.trim().lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }

private fun isSkippableBoardChar(cp: Int): Boolean {
    if (cp <= 32) return true
    return when (Character.getType(cp)) {
        Character.DASH_PUNCTUATION.toInt(),
        Character.START_PUNCTUATION.toInt(),
        Character.END_PUNCTUATION.toInt(),
        Character.CONNECTOR_PUNCTUATION.toInt(),
        Character.OTHER_PUNCTUATION.toInt(),
        Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
        Character.FINAL_QUOTE_PUNCTUATION.toInt() -> true
        else -> false
    }
}

private fun isBoardHanzi(cp: Int): Boolean =
    cp in 0x3400..0x9FFF || cp in 0xF900..0xFAFF || cp in 0x20000..0x3FFFF

private fun parseHotBoardWords(
    jsonBody: String,
    boardId: String,
    origin: CloudFusionOrigin
): List<HotBoardEntry> {
    if (jsonBody.isBlank()) return emptyList()
    val root = runCatching { JSONObject(jsonBody) }.getOrNull() ?: return emptyList()
    if (root.has("success") && !jsonFlagTrue(root.opt("success"))) return emptyList()
    val pinned = ArrayList<HotBoardEntry>()
    val normal = ArrayList<HotBoardEntry>()
    walkBaiduWords(root) { word, isTop ->
        if (!usableBoardTitle(word)) return@walkBaiduWords
        val entry = HotBoardEntry(boardId, word, query = "", pinned = isTop, origin = origin)
        if (isTop) pinned.add(entry) else normal.add(entry)
    }
    return dedupeBoard(normal + pinned)
}

private fun walkBaiduWords(node: Any?, emit: (String, Boolean) -> Unit) {
    when (node) {
        is JSONObject -> {
            val word = node.optString("word").trim().ifEmpty { node.optString("Word").trim() }
            if (word.isNotEmpty() && !node.has("cards")) {
                emit(word, node.optBoolean("isTop", false))
            }
            val keys = node.keys()
            while (keys.hasNext()) {
                val child = node.opt(keys.next())
                if (child is JSONObject || child is JSONArray) walkBaiduWords(child, emit)
            }
        }
        is JSONArray -> {
            for (i in 0 until node.length()) {
                val child = node.opt(i)
                if (child is JSONObject || child is JSONArray) walkBaiduWords(child, emit)
            }
        }
    }
}

private fun appendToutiaoArray(arr: JSONArray?, pinned: Boolean, out: MutableList<HotBoardEntry>) {
    if (arr == null) return
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val title = obj.optString("Title").trim().ifEmpty { obj.optString("title").trim() }
        val query = obj.optString("QueryWord").trim().ifEmpty { obj.optString("queryWord").trim() }
        val surface = title.ifEmpty { query }
        if (!usableBoardTitle(surface)) continue
        out.add(
            HotBoardEntry(
                boardId = "toutiao_hot",
                title = surface,
                query = query.takeIf { it.isNotEmpty() && it != surface }.orEmpty(),
                pinned = pinned,
                origin = CloudFusionOrigin.TOUTIAO_BOARD
            )
        )
    }
}

private fun collectStringFields(jsonBody: String, keys: List<String>): List<String> {
    if (jsonBody.isBlank()) return emptyList()
    val root = runCatching { JSONObject(jsonBody) }.getOrNull()
        ?: runCatching { JSONArray(jsonBody) }.getOrNull()
        ?: return emptyList()
    val out = ArrayList<String>(12)
    fun walk(node: Any?) {
        when (node) {
            is JSONObject -> {
                for (k in keys) {
                    val value = node.optString(k).trim()
                    if (value.isNotEmpty()) out.add(value)
                }
                val iter = node.keys()
                while (iter.hasNext()) {
                    val child = node.opt(iter.next())
                    if (child is JSONObject || child is JSONArray) walk(child)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val child = node.opt(i)
                    if (child is JSONObject || child is JSONArray) walk(child)
                    else if (child is String && child.isNotBlank()) out.add(child.trim())
                }
            }
        }
    }
    walk(root)
    return out.distinct()
}

private fun olimeStatusOk(root: JSONObject): Boolean {
    if (root.has("status")) {
        val status = root.optString("status")
        if (!status.equals("T", ignoreCase = true)) return false
    }
    if (root.has("errno")) {
        val errno = root.opt("errno")
        val ok = when (errno) {
            is Number -> errno.toInt() == 0
            is String -> errno == "0"
            else -> true
        }
        if (!ok) return false
    }
    return true
}

private fun collectOlime(node: Any?, out: MutableList<OlimeHit>) {
    when (node) {
        is JSONArray -> {
            val first = if (node.length() >= 1) node.opt(0) else null
            if (first is String) {
                val word = first.trim()
                if (word.isNotEmpty() && (word.any { isFusionCjk(it.code) } || word.any { it.isDigit() })) {
                    val meta = if (node.length() >= 3) node.optJSONObject(2) else null
                    out.add(
                        OlimeHit(
                            word = word,
                            pinyin = meta?.optString("pinyin").orEmpty(),
                            type = meta?.optString("type").orEmpty()
                        )
                    )
                }
            }
            for (i in 0 until node.length()) {
                val child = node.opt(i)
                if (child is JSONArray || child is JSONObject) collectOlime(child, out)
            }
        }
        is JSONObject -> {
            val word = listOf("word", "text", "hanzi", "candidate").firstNotNullOfOrNull { key ->
                node.optString(key).trim().takeIf { it.isNotEmpty() }
            }.orEmpty()
            if (word.isNotEmpty() && node.has("pinyin")) {
                out.add(OlimeHit(word, node.optString("pinyin"), node.optString("type")))
            }
            val keys = node.keys()
            while (keys.hasNext()) {
                val child = node.opt(keys.next())
                if (child is JSONArray || child is JSONObject) collectOlime(child, out)
            }
        }
    }
}

private fun usableBoardTitle(raw: String): Boolean {
    val text = raw.trim()
    if (text.isEmpty()) return false
    val cps = text.codePointCount(0, text.length)
    if (cps !in 1..40) return false
    val lower = text.lowercase(Locale.ROOT)
    if (lower.contains("http://") || lower.contains("https://") || lower.contains("www.")) return false
    return true
}

private fun dedupeBoard(entries: List<HotBoardEntry>): List<HotBoardEntry> {
    val seen = HashSet<String>()
    val out = ArrayList<HotBoardEntry>(entries.size)
    for (entry in entries) {
        val key = normalizeFusionKey(entry.title, isEnglish = false)
        if (seen.add(key)) out.add(entry)
        if (out.size >= 80) break
    }
    return out
}

private fun jsonFlagTrue(value: Any?): Boolean = when (value) {
    is Boolean -> value
    is Number -> value.toInt() != 0
    is String -> value.equals("true", ignoreCase = true) || value == "1"
    else -> true
}

private fun isFusionCjk(cp: Int): Boolean =
    cp in 0x4E00..0x9FFF || cp in 0x3400..0x4DBF
