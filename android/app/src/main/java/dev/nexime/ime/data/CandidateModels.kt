package dev.nexime.ime

import androidx.annotation.StringRes

import kotlin.math.min

enum class CandidateActionType {
    COMMIT,
    REPLACE_INPUT,
    COPY_IMAGE,
    PLUGIN_ACTION,
    NOOP
}

data class CandidateAction(
    val type: CandidateActionType = CandidateActionType.COMMIT,
    val commitText: String? = null,
    val newInput: String? = null,
    val imagePath: String? = null,
    val pluginId: String? = null,
    val actionId: String? = null,
    val payloadJson: String? = null
)

data class RichAttachment(
    val kind: String,
    val placement: String = "preview",
    val html: String? = null,
    val css: String? = null,
    val imageUrl: String? = null,
    val title: String? = null,
    val subtitle: String? = null,
    val footer: String? = null,
    val colorHex: String? = null
)

data class CandidateCaption(@StringRes val resourceId: Int, val args: List<Any> = emptyList())

data class RichCandidate(
    val id: String,
    val text: String,
    val displayText: String? = null,
    val comment: String = "",
    val score: Double = 100.0,
    val source: String = "lexicon_exact",
    val consumedSyllables: Int? = null,
    val rich: RichAttachment? = null,
    val action: CandidateAction? = null,
    val matchedSyllables: List<String>? = null,
    val consumedRawLength: Int? = null,
    val toneMask: Int = 0,
    val strokeCount: Int = 0,
    val searchAttested: Boolean = false,
    val boardExact: Boolean = false,
    val acceptedMemory: Boolean = false,
    val caption: CandidateCaption? = null,
    val displayCaption: CandidateCaption? = null
)

internal fun RichCandidate.resolveComment(resolve: (Int, Array<Any>) -> String): String =
    caption?.let { resolve(it.resourceId, it.args.toTypedArray()) } ?: comment

internal fun RichCandidate.hasComment(): Boolean = caption != null || comment.isNotEmpty()

internal fun RichCandidate.withFallbackComment(fallback: RichCandidate): RichCandidate =
    if (hasComment()) this else copy(comment = fallback.comment, caption = fallback.caption)

internal fun RichCandidate.prefixSyllableCount(totalSpans: Int): Int? =
    (matchedSyllables?.size ?: consumedSyllables)?.takeIf { !isT9Supplement() && it in 1 until totalSpans }

internal fun prioritizeCompleteChineseCandidates(
    candidates: List<RichCandidate>,
    totalSpans: Int
): List<RichCandidate> {
    if (totalSpans < 2 || candidates.none {
            it.source != "sentence_segmented" && it.source != "raw_fallback" &&
                (it.matchedSyllables?.size ?: it.consumedSyllables) == totalSpans &&
                it.text.codePoints().anyMatch { cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN }
        }) return candidates
    val (incomplete, complete) = candidates.partition {
        it.prefixSyllableCount(totalSpans) != null || it.source == "sentence_segmented" || it.source == "raw_fallback"
    }
    return complete + incomplete
}

/**
 * Interleaves async Row 2 Cloud Pinyin and on-device LLM candidates as:
 * `[云 #1, AI #1, AI #2, 云 #2, AI #3, 云 #3, ...]` (deduplicated by `text`, capped at [maxItems]).
 * When [primaryTopTexts] is non-empty (e.g. Row 1 `#1` already shows `"梯度下降算法"`), defers
 * candidates matching [primaryTopTexts] behind novel Cloud/AI alternatives so Row 2's prime
 * viewport always highlights fresh high-value suggestions first.
 */
internal fun interleaveAsyncCandidates(
    cloudList: List<RichCandidate>,
    llmList: List<RichCandidate>,
    maxItems: Int = 12,
    primaryTopTexts: Set<String> = emptySet()
): List<RichCandidate> {
    if (maxItems <= 0) return emptyList()
    val totalCap = cloudList.size + llmList.size
    val seen = HashSet<String>(totalCap)
    val merged = ArrayList<RichCandidate>(min(maxItems, totalCap))
    val deferredDuplicates = if (primaryTopTexts.isEmpty()) null else ArrayList<RichCandidate>(primaryTopTexts.size)
    var cIdx = 0
    var lIdx = 0

    fun takeNextCloud(): Boolean {
        while (cIdx < cloudList.size && merged.size < maxItems) {
            val cand = cloudList[cIdx++]
            if (seen.add(cand.text)) {
                if (deferredDuplicates != null && cand.text in primaryTopTexts) {
                    deferredDuplicates.add(cand)
                } else {
                    merged.add(cand)
                    return true
                }
            }
        }
        return false
    }

    fun takeNextLlm(): Boolean {
        while (lIdx < llmList.size && merged.size < maxItems) {
            val cand = llmList[lIdx++]
            if (seen.add(cand.text)) {
                if (deferredDuplicates != null && cand.text in primaryTopTexts) {
                    deferredDuplicates.add(cand)
                } else {
                    merged.add(cand)
                    return true
                }
            }
        }
        return false
    }

    takeNextCloud()
    takeNextLlm()
    takeNextLlm()
    while (merged.size < maxItems && (cIdx < cloudList.size || lIdx < llmList.size)) {
        val addedCloud = takeNextCloud()
        val addedLlm = takeNextLlm()
        if (!addedCloud && !addedLlm) break
    }
    if (deferredDuplicates != null && merged.size < maxItems) {
        for (dup in deferredDuplicates) {
            if (merged.size >= maxItems) break
            merged.add(dup)
        }
    }
    return merged
}

internal fun stabilizeAsyncCandidates(
    existingVisible: List<RichCandidate>,
    cloudList: List<RichCandidate>,
    llmList: List<RichCandidate>,
    maxItems: Int = 12,
    primaryTopTexts: Set<String> = emptySet()
): List<RichCandidate> {
    if (maxItems <= 0) return emptyList()
    val freshInterleaved = interleaveAsyncCandidates(
        cloudList = cloudList,
        llmList = llmList,
        maxItems = maxItems,
        primaryTopTexts = primaryTopTexts
    )
    if (existingVisible.isEmpty()) return freshInterleaved
    val out = ArrayList<RichCandidate>(min(maxItems, existingVisible.size + freshInterleaved.size))
    val seen = HashSet<String>(existingVisible.size + freshInterleaved.size)
    for (cand in existingVisible) {
        if (out.size >= maxItems) break
        if (seen.add(cand.text)) {
            out.add(cand)
        }
    }
    for (cand in freshInterleaved) {
        if (out.size >= maxItems) break
        if (seen.add(cand.text)) {
            out.add(cand)
        }
    }
    return out
}

/**
 * Configurable Mandarin Fuzzy Pinyin rules (pure-JVM, zero Android UI deps).
 * Serializes compactly to/from SharedPreferences via [toPrefString] / [fromPrefString].
 */
data class FuzzyPinyinConfig(
    val enabled: Boolean = true,
    val zZh: Boolean = true,
    val cCh: Boolean = true,
    val sSh: Boolean = true,
    val lN: Boolean = true,
    val fH: Boolean = false,
    val rL: Boolean = false,
    val anAng: Boolean = true,
    val enEng: Boolean = true,
    val inIng: Boolean = true,
    val ianIang: Boolean = false,
    val uanUang: Boolean = false
) {
    fun toPrefString(): String {
        return buildString(96) {
            append("enabled=").append(if (enabled) '1' else '0')
            append(";zZh=").append(if (zZh) '1' else '0')
            append(";cCh=").append(if (cCh) '1' else '0')
            append(";sSh=").append(if (sSh) '1' else '0')
            append(";lN=").append(if (lN) '1' else '0')
            append(";fH=").append(if (fH) '1' else '0')
            append(";rL=").append(if (rL) '1' else '0')
            append(";anAng=").append(if (anAng) '1' else '0')
            append(";enEng=").append(if (enEng) '1' else '0')
            append(";inIng=").append(if (inIng) '1' else '0')
            append(";ianIang=").append(if (ianIang) '1' else '0')
            append(";uanUang=").append(if (uanUang) '1' else '0')
        }
    }

    companion object {
        val DEFAULT = FuzzyPinyinConfig()
        val DISABLED = FuzzyPinyinConfig(enabled = false)

        fun fromPrefString(raw: String?): FuzzyPinyinConfig {
            if (raw.isNullOrBlank()) return DEFAULT
            var cfg = DEFAULT
            for (part in raw.split(';', ',')) {
                val eq = part.indexOf('=')
                if (eq <= 0 || eq >= part.lastIndex) continue
                val key = part.substring(0, eq).trim()
                val v = part.substring(eq + 1).trim()
                val b = v == "1" || v.equals("true", ignoreCase = true)
                cfg = when (key) {
                    "enabled" -> cfg.copy(enabled = b)
                    "zZh" -> cfg.copy(zZh = b)
                    "cCh" -> cfg.copy(cCh = b)
                    "sSh" -> cfg.copy(sSh = b)
                    "lN" -> cfg.copy(lN = b)
                    "fH" -> cfg.copy(fH = b)
                    "rL" -> cfg.copy(rL = b)
                    "anAng" -> cfg.copy(anAng = b)
                    "enEng" -> cfg.copy(enEng = b)
                    "inIng" -> cfg.copy(inIng = b)
                    "ianIang" -> cfg.copy(ianIang = b)
                    "uanUang" -> cfg.copy(uanUang = b)
                    else -> cfg
                }
            }
            return cfg
        }

        fun fuzzyAlternativesForSyllable(
            syl: String,
            config: FuzzyPinyinConfig = DEFAULT
        ): List<String> {
            if (!config.enabled || syl.isEmpty()) return emptyList()
            val valid = ShuangpinDecoder.validSyllables
            val alts = LinkedHashSet<String>(6)
            val initialAlts = ArrayList<String>(4)

            fun addIfValid(candidate: String) {
                if (candidate != syl && candidate in valid) {
                    alts.add(candidate)
                }
            }

            fun flipFinal(base: String): String? = when {
                base.endsWith("iang") -> if (config.ianIang) base.dropLast(4) + "ian" else null
                base.endsWith("ian") -> if (config.ianIang) base.dropLast(3) + "iang" else null
                base.endsWith("uang") -> if (config.uanUang) base.dropLast(4) + "uan" else null
                base.endsWith("uan") -> if (config.uanUang) base.dropLast(3) + "uang" else null
                base.endsWith("ing") -> if (config.inIng) base.dropLast(3) + "in" else null
                base.endsWith("in") -> if (config.inIng) base.dropLast(2) + "ing" else null
                base.endsWith("eng") -> if (config.enEng) base.dropLast(3) + "en" else null
                base.endsWith("en") -> if (config.enEng) base.dropLast(2) + "eng" else null
                base.endsWith("ang") -> if (config.anAng) base.dropLast(3) + "an" else null
                base.endsWith("an") -> if (config.anAng) base.dropLast(2) + "ang" else null
                else -> null
            }

            // 1. Retroflex initials: z↔zh, c↔ch, s↔sh
            if (config.zZh) {
                when {
                    syl.startsWith("zh") -> initialAlts.add("z" + syl.substring(2))
                    syl.startsWith("z") -> initialAlts.add("zh" + syl.substring(1))
                }
            }
            if (config.cCh) {
                when {
                    syl.startsWith("ch") -> initialAlts.add("c" + syl.substring(2))
                    syl.startsWith("c") -> initialAlts.add("ch" + syl.substring(1))
                }
            }
            if (config.sSh) {
                when {
                    syl.startsWith("sh") -> initialAlts.add("s" + syl.substring(2))
                    syl.startsWith("s") -> initialAlts.add("sh" + syl.substring(1))
                }
            }

            // 2. l↔n
            if (config.lN) {
                when {
                    syl.startsWith("l") -> initialAlts.add("n" + syl.substring(1))
                    syl.startsWith("n") -> initialAlts.add("l" + syl.substring(1))
                }
            }

            // 3. f↔h
            if (config.fH) {
                when {
                    syl.startsWith("f") -> initialAlts.add("h" + syl.substring(1))
                    syl.startsWith("h") -> initialAlts.add("f" + syl.substring(1))
                }
            }

            // 4. r↔l
            if (config.rL) {
                when {
                    syl.startsWith("r") -> initialAlts.add("l" + syl.substring(1))
                    syl.startsWith("l") -> initialAlts.add("r" + syl.substring(1))
                }
            }

            for (ia in initialAlts) addIfValid(ia)
            flipFinal(syl)?.let(::addIfValid)
            for (ia in initialAlts) {
                flipFinal(ia)?.let(::addIfValid)
            }

            return alts.toList()
        }

        fun expandFuzzyPinyinVariants(
            syllables: List<String>,
            config: FuzzyPinyinConfig = DEFAULT,
            maxVariants: Int = 6
        ): List<List<String>> {
            if (!config.enabled || syllables.isEmpty() || maxVariants <= 0) return emptyList()
            val perSylAlts = syllables.map { fuzzyAlternativesForSyllable(it, config) }
            if (perSylAlts.all { it.isEmpty() }) return emptyList()

            val multiFuzzyCount = perSylAlts.count { it.isNotEmpty() }
            val reserveCombined = syllables.size >= 2 && multiFuzzyCount >= 2 && maxVariants >= 3
            val singleTarget = if (reserveCombined) maxVariants - 1 else maxVariants

            val variants = ArrayList<List<String>>(maxVariants)
            val seenKeys = HashSet<String>()
            seenKeys.add(syllables.joinToString(" "))

            val maxDepth = perSylAlts.maxOfOrNull { it.size } ?: 0
            outer@ for (altRank in 0 until maxDepth) {
                for (pos in syllables.indices) {
                    val alt = perSylAlts[pos].getOrNull(altRank) ?: continue
                    val mutated = ArrayList<String>(syllables)
                    mutated[pos] = alt
                    if (seenKeys.add(mutated.joinToString(" "))) {
                        variants.add(mutated)
                        if (variants.size >= singleTarget) break@outer
                    }
                }
            }

            if (variants.size < maxVariants && syllables.size >= 2 && multiFuzzyCount >= 2) {
                val combined = syllables.mapIndexed { idx, orig ->
                    perSylAlts[idx].firstOrNull() ?: orig
                }
                if (seenKeys.add(combined.joinToString(" "))) {
                    variants.add(combined)
                }
            }

            if (variants.size < maxVariants) {
                outerFill@ for (altRank in 0 until maxDepth) {
                    for (pos in syllables.indices) {
                        val alt = perSylAlts[pos].getOrNull(altRank) ?: continue
                        val mutated = ArrayList<String>(syllables)
                        mutated[pos] = alt
                        if (seenKeys.add(mutated.joinToString(" "))) {
                            variants.add(mutated)
                            if (variants.size >= maxVariants) break@outerFill
                        }
                    }
                }
            }

            return variants
        }
    }
}

data class SingleCharEntry(
    val ch: String,
    val weight: Double,
    val wb: List<String>,
    val moqi: List<String>,
    val flypy: List<String>,
    val zrm: List<String>
) {
    fun codesForSchema(schemaId: String): List<String> = when (schemaId) {
        "microsoft" -> wb.ifEmpty { moqi }
        "xiaohe" -> flypy.ifEmpty { moqi }.ifEmpty { wb }
        "ziranma" -> zrm.ifEmpty { moqi }.ifEmpty { wb }
        "moqi", "sogou", "quanpin" -> moqi.ifEmpty { wb }
        else -> wb.ifEmpty { moqi }
    }

    fun primaryHint(schemaId: String): String =
        codesForSchema(schemaId).firstOrNull().orEmpty()
}
