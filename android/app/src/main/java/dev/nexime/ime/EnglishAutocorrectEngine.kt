package dev.nexime.ime

import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.min

/**
 * Pure-JVM NexIME offline English Autocorrect, Prefix Index & Undo Session Logic:
 * - Curated high-frequency typo & run-together table (~400+ verified misspellings)
 * - 110,000-word exact dictionary protection (including damped non-suggestable adult words so
 *   literal typing is never mangled while suggestions remain 100% clean)
 * - SymSpell 1-delete index over top 55,000 words (`MAX_BUCKET_POSTINGS = 16`)
 * - O(1) phonetic / double-consonant skeleton index over top 45,000 words (catching multi-edit
 *   orthographic errors like `occurence`->`occurrence`, `embaras`->`embarrass`, `maintenence`->`maintenance`)
 * - Bounded bitmask-accelerated edit-distance-2 fallback (`len >= 4`, top 18,000 words)
 * - Run-together missing-space & Spacebar-neighbor (`c/v/b/n/m`) two-word splitting (`toobad`->`too bad`,
 *   `ofthe`->`of the`, `dontknow`->`don't know`, `ofbthe`->`of the`)
 * - Directional prefix awareness: allows Spacebar 1-missing-tail-letter completion (`becaus`->`because`,
 *   `ther`->`there`, `peopl`->`people`, `autocorrec`->`autocorrect`) while blocking backward truncation
 *   of active prefixes (`testi` never shrinks to `test`)
 */
data class EnglishAutocorrectMatch(
    val word: String,
    val cost: Double,
    val rank: Int,
    val isCurated: Boolean,
    val shouldAutoReplace: Boolean
)

data class EnglishAutocorrectUndo(
    val originalRaw: String,
    val committedWord: String,
    val committedFull: String
)

object EnglishAutocorrectSessionLogic {
    val AUTO_COMMIT_PUNCTUATION: Set<Char> = setOf('.', ',', '!', '?', ';', ':')

    fun isAutoCommitPunctuation(text: String): Boolean {
        return text.length == 1 && text[0] in AUTO_COMMIT_PUNCTUATION
    }

    fun shouldRecordUndo(
        originalRaw: String,
        chosenCandidate: RichCandidate?,
        committedWord: String
    ): Boolean {
        if (originalRaw.isEmpty() || committedWord.isEmpty() || chosenCandidate == null) return false
        if (committedWord == originalRaw) return false
        return chosenCandidate.source == "en_autocorrect" ||
            chosenCandidate.source == "en_contraction"
    }

    fun createUndoRecord(
        originalRaw: String,
        chosenCandidate: RichCandidate?,
        committedWord: String,
        trailing: String
    ): EnglishAutocorrectUndo? {
        if (!shouldRecordUndo(originalRaw, chosenCandidate, committedWord)) return null
        return EnglishAutocorrectUndo(
            originalRaw = originalRaw,
            committedWord = committedWord,
            committedFull = committedWord + trailing
        )
    }

    fun canApplyUndo(
        rawInput: String,
        pendingUndo: EnglishAutocorrectUndo?,
        textBeforeCursor: String?
    ): Boolean {
        if (rawInput.isNotEmpty() || pendingUndo == null || textBeforeCursor.isNullOrEmpty()) {
            return false
        }
        return textBeforeCursor.endsWith(pendingUndo.committedFull)
    }
}

class EnglishAutocorrectIndex private constructor(
    private val entries: Array<WordEntry>,
    private val exactRankByLower: HashMap<String, Int>,
    private val exactProtectedOnly: HashSet<String>,
    private val highFreqPrefixes: HashSet<String>,
    private val bestLongerPrefixRank: HashMap<String, Int>,
    private val deletes1: HashMap<String, IntArray>,
    private val skeletonBuckets: HashMap<String, IntArray>,
    private val topWordsByLength: Array<IntArray>,
    private val entryCharMasks: IntArray,
    private val topByPrefix1: Array<IntArray>,
    private val topByPrefix2: Array<IntArray>
) {
    internal data class WordEntry(
        val lower: String,
        val canonical: String,
        val rank: Int,
        val weight: Long
    )

    val vocabularySize: Int get() = entries.size

    fun isExactValidWord(lowerWord: String): Boolean {
        if (lowerWord.isEmpty()) return false
        return exactRankByLower.containsKey(lowerWord) || lowerWord in exactProtectedOnly
    }

    fun canonicalForExact(lowerWord: String): String? {
        if (lowerWord.isEmpty()) return null
        val rank = exactRankByLower[lowerWord] ?: return if (lowerWord in exactProtectedOnly) lowerWord else null
        return entries.getOrNull(rank)?.canonical
    }

    fun exactWordRank(lowerWord: String): Int? = exactRankByLower[lowerWord]

    fun isHighFreqWordPrefix(lowerPrefix: String): Boolean {
        if (lowerPrefix.length < 2) return true
        return lowerPrefix in highFreqPrefixes
    }

    /**
     * Ultra-fast `< 0.01 ms` in-memory top-K lookup for 1- and 2-letter ASCII prefixes so opening
     * keystrokes (`"a"`, `"s"`, `"t"`, `"di"`, `"au"`) never scan thousands of SQLite rows.
     */
    internal fun queryFastPrefixEntries(alphaPrefix: String, limit: Int = 64): List<Pair<String, Long>> {
        if (limit <= 0 || alphaPrefix.isEmpty() || alphaPrefix.length > 2) return emptyList()
        val c0 = alphaPrefix[0] - 'a'
        if (c0 !in 0..25) return emptyList()
        val ids = if (alphaPrefix.length == 1) {
            topByPrefix1[c0]
        } else {
            val c1 = alphaPrefix[1] - 'a'
            if (c1 !in 0..25) return emptyList()
            topByPrefix2[c0 * 26 + c1]
        }
        if (ids.isEmpty()) return emptyList()
        val takeN = min(limit, ids.size)
        val out = ArrayList<Pair<String, Long>>(takeN)
        for (i in 0 until takeN) {
            val e = entries[ids[i]]
            out.add(e.canonical to e.weight)
        }
        return out
    }

    fun suggest(
        rawInput: String,
        maxResults: Int = 4,
        externalExactExists: Boolean = false,
        userWords: Set<String> = emptySet(),
        nextWordBoostSet: Set<String> = emptySet()
    ): List<EnglishAutocorrectMatch> {
        if (maxResults <= 0 || rawInput.isEmpty()) return emptyList()
        val lower = rawInput.lowercase(Locale.ROOT)
        if (lower.length < 2 || lower.length > 28) return emptyList()

        if (externalExactExists) return emptyList()
        if (userWords.isNotEmpty() && isProtectedByUserWords(rawInput, lower, userWords)) {
            return emptyList()
        }

        val aposCount = lower.count { it == '\'' }
        if (aposCount == 1) {
            return suggestApostropheTypo(lower, maxResults)
        }
        if (aposCount > 1) return emptyList()

        for (ch in lower) {
            if (ch !in 'a'..'z') return emptyList()
        }

        // 1. Curated high-frequency typo & run-together fast path
        val curatedTarget = EnglishAutocorrectEngine.CURATED_TYPOS[lower]
        if (curatedTarget != null && curatedTarget != lower) {
            val exactRank = exactRankByLower[curatedTarget]
            val targetRank = exactRank ?: 120
            val canonicalCurated = if (exactRank != null && exactRank in entries.indices) {
                entries[exactRank].canonical
            } else {
                curatedTarget
            }
            val out = ArrayList<EnglishAutocorrectMatch>(maxResults)
            out.add(
                EnglishAutocorrectMatch(
                    word = canonicalCurated,
                    cost = 0.42,
                    rank = targetRank,
                    isCurated = true,
                    shouldAutoReplace = true
                )
            )
            if (maxResults > 1) {
                val secondary = probeSymSpellAndSplits(
                    lower = lower,
                    maxResults = maxResults - 1,
                    excludeLower = curatedTarget,
                    nextWordBoostSet = nextWordBoostSet
                )
                for (m in secondary) {
                    out.add(m.copy(shouldAutoReplace = false))
                }
            }
            return out
        }

        // 2. Exact-word protection (110k clean words + damped exact-only words): never corrupt valid words.
        if (isExactValidWord(lower)) {
            return emptyList()
        }

        // 3. SymSpell 1-delete + O(1) Phonetic/Double-Letter Skeleton + Edit-2 + Run-Together Splits
        return probeSymSpellAndSplits(
            lower = lower,
            maxResults = maxResults,
            excludeLower = null,
            nextWordBoostSet = nextWordBoostSet
        )
    }

    private fun isProtectedByUserWords(rawInput: String, lower: String, userWords: Set<String>): Boolean {
        if (lower in userWords || rawInput in userWords) return true
        for (uw in userWords) {
            if (uw.equals(lower, ignoreCase = true)) return true
        }
        return false
    }

    private fun suggestApostropheTypo(lower: String, maxResults: Int): List<EnglishAutocorrectMatch> {
        for (ch in lower) {
            if (ch !in 'a'..'z' && ch != '\'') return emptyList()
        }
        if (lower in EnglishAutocorrectEngine.CANONICAL_CONTRACTIONS) {
            return emptyList()
        }
        val stripped = lower.replace("'", "")
        if (stripped.length < 2) return emptyList()

        EnglishAutocorrectEngine.STRIPPED_TO_CONTRACTION[stripped]?.let { canonical ->
            return listOf(
                EnglishAutocorrectMatch(
                    word = canonical,
                    cost = 0.55,
                    rank = 40,
                    isCurated = true,
                    shouldAutoReplace = true
                )
            )
        }

        val scored = ArrayList<Pair<EnglishAutocorrectMatch, Double>>(4)
        for ((candLower, canonical) in EnglishAutocorrectEngine.CANONICAL_CONTRACTIONS) {
            if (abs(candLower.length - lower.length) > 1) continue
            val candStripped = candLower.replace("'", "")
            val rawDist = EnglishAutocorrectEngine.qwertyDamerauDistance(stripped, candStripped, maxCost = 1.25)
            if (rawDist > 1.25) continue
            val aposPosDiff = abs(lower.indexOf('\'') - candLower.indexOf('\''))
            if (aposPosDiff > 1) continue
            val totalCost = rawDist + aposPosDiff * 0.20
            val shouldReplace = totalCost <= 1.05
            scored.add(
                EnglishAutocorrectMatch(
                    word = canonical,
                    cost = totalCost,
                    rank = 50,
                    isCurated = false,
                    shouldAutoReplace = shouldReplace
                ) to totalCost
            )
        }
        if (scored.isEmpty()) return emptyList()
        scored.sortBy { it.second }
        return scored.take(maxResults).mapIndexed { idx, (m, _) ->
            if (idx == 0) m else m.copy(shouldAutoReplace = false)
        }
    }

    private fun computeShouldAutoReplace(
        lower: String,
        entry: WordEntry,
        effectiveCost: Double,
        isMultiEdit: Boolean
    ): Boolean {
        val len = lower.length
        if (len < 3) return false

        // Rule 1 (Backward-shrink guard): NEVER truncate an active word prefix backwards
        // (`testi` on its way to `testing` must never auto-shrink backwards into `test`).
        if (entry.lower.length < len && lower in highFreqPrefixes) {
            return false
        }

        val longerRank = bestLongerPrefixRank[lower]

        // Rule 2 (Forward 1-char completion on Spacebar): e.g. `becaus`->`because`, `ther`->`there`,
        // `peopl`->`people`, `autocorrec`->`autocorrect`, `dictionar`->`dictionary`.
        if (entry.lower.length == len + 1 && entry.lower.startsWith(lower)) {
            return entry.rank < 18_000 && (longerRank == null || entry.rank <= longerRank * 2 + 80)
        }

        // Rule 3 (Sideways prefix guard): if `lower` is a clean prefix of a common >=+2-char word
        // (`testi` -> `testing`), do not sideways-substitute into a much rarer unrelated word.
        if (!entry.lower.startsWith(lower) && longerRank != null) {
            if (longerRank < 4_500 && entry.rank > longerRank * 3 + 120 && effectiveCost > 0.68) {
                return false
            }
            if (longerRank < 1_500 && effectiveCost > 0.85) {
                return false
            }
        }

        if (isMultiEdit) {
            return (effectiveCost <= 1.85 && entry.rank < 22_000) ||
                (effectiveCost <= 2.20 && entry.rank < 8_500)
        }

        return when (len) {
            3 -> effectiveCost <= 0.82 && entry.rank < 3_500
            4 -> effectiveCost <= 1.08 && entry.rank < 14_000
            else -> (effectiveCost <= 1.25 && entry.rank < 40_000) ||
                (effectiveCost <= 1.52 && entry.rank < 10_000)
        }
    }

    private fun probeSymSpellAndSplits(
        lower: String,
        maxResults: Int,
        excludeLower: String?,
        nextWordBoostSet: Set<String>
    ): List<EnglishAutocorrectMatch> {
        val len = lower.length
        val candidateIds = HashSet<Int>(48)

        fun collectDeleteBucket(key: String) {
            val ids = deletes1[key] ?: return
            for (id in ids) candidateIds.add(id)
        }

        collectDeleteBucket(lower)

        val sb = StringBuilder(len - 1)
        for (i in 0 until len) {
            sb.setLength(0)
            if (i > 0) sb.append(lower, 0, i)
            if (i + 1 < len) sb.append(lower, i + 1, len)
            val del = sb.toString()
            exactRankByLower[del]?.let { exactId ->
                if (exactId in entries.indices) candidateIds.add(exactId)
            }
            collectDeleteBucket(del)
        }

        // O(1) phonetic / double-consonant skeleton lookup for multi-edit spelling errors
        // (`occurence` -> `occurrence`, `embaras` -> `embarrass`, `maintenence` -> `maintenance`)
        val skeletonIds = HashSet<Int>(16)
        if (len >= 4) {
            val skel = computeSkeleton(lower)
            skeletonBuckets[skel]?.let { ids ->
                for (id in ids) {
                    if (id !in candidateIds) skeletonIds.add(id)
                }
            }
        }

        val maxCost1 = if (len >= 5) 1.55 else 1.18
        val scored = ArrayList<Pair<EnglishAutocorrectMatch, Double>>(min(candidateIds.size + skeletonIds.size + 4, 24))

        for (id in candidateIds) {
            val entry = entries[id]
            if (entry.lower == lower || entry.lower == excludeLower) continue
            if (abs(entry.lower.length - len) > 1 || entry.lower.length < 2) continue

            val dist = EnglishAutocorrectEngine.qwertyPhoneticDamerauDistance(lower, entry.lower, maxCost = maxCost1)
            if (dist > maxCost1) continue

            val firstMismatchPenalty = if (lower[0] != entry.lower[0]) {
                if (EnglishAutocorrectEngine.areQwertyAdjacent(lower[0], entry.lower[0])) 0.12 else 0.35
            } else {
                0.0
            }
            val contextBonus = if (entry.lower in nextWordBoostSet) -0.26 else 0.0
            val effectiveCost = (dist + firstMismatchPenalty + contextBonus).coerceAtLeast(0.15)
            val rankPenalty = ln(entry.rank.toDouble() + 2.0) * 0.082
            val composite = effectiveCost + rankPenalty
            val autoReplace = computeShouldAutoReplace(lower, entry, effectiveCost, isMultiEdit = false)

            scored.add(
                EnglishAutocorrectMatch(
                    word = entry.canonical,
                    cost = effectiveCost,
                    rank = entry.rank,
                    isCurated = false,
                    shouldAutoReplace = autoReplace
                ) to composite
            )
        }

        // Evaluate O(1) phonetic/double-consonant skeleton hits (allows length diff up to 2 and cost up to 2.25)
        for (id in skeletonIds) {
            val entry = entries[id]
            if (entry.lower == lower || entry.lower == excludeLower) continue
            if (abs(entry.lower.length - len) > 2 || entry.lower.length < 4) continue

            val dist = EnglishAutocorrectEngine.qwertyPhoneticDamerauDistance(lower, entry.lower, maxCost = 2.25)
            if (dist > 2.25) continue

            val contextBonus = if (entry.lower in nextWordBoostSet) -0.24 else 0.0
            // Skeleton alignment bonus rewards matching consonant frame (`occurence` == `occurrence` frame)
            val effectiveCost = (dist - 0.15 + contextBonus).coerceAtLeast(0.35)
            val rankPenalty = ln(entry.rank.toDouble() + 2.0) * 0.085
            val composite = effectiveCost + rankPenalty
            val autoReplace = computeShouldAutoReplace(lower, entry, effectiveCost, isMultiEdit = true)
            candidateIds.add(id)

            scored.add(
                EnglishAutocorrectMatch(
                    word = entry.canonical,
                    cost = effectiveCost,
                    rank = entry.rank,
                    isCurated = false,
                    shouldAutoReplace = autoReplace
                ) to composite
            )
        }

        // Bounded edit-distance-2 fallback for `len >= 4` when 1-delete/skeleton found no strong match
        val bestSingleWordCost = scored.minOfOrNull { it.first.cost } ?: Double.MAX_VALUE
        if (len >= 4 && bestSingleWordCost > 1.22) {
            probeEditDistance2(
                lower = lower,
                excludeLower = excludeLower,
                alreadyCheckedIds = candidateIds,
                nextWordBoostSet = nextWordBoostSet,
                outScored = scored
            )
        }

        // Run-together missing-space & Spacebar-neighbor (`c/v/b/n/m`) split candidates
        if (len in 4..20 && excludeLower == null) {
            probeRunTogetherSplits(
                lower = lower,
                bestSingleWordCost = scored.minOfOrNull { it.first.cost } ?: Double.MAX_VALUE,
                outScored = scored
            )
        }

        if (scored.isEmpty()) return emptyList()
        scored.sortBy { it.second }

        val result = ArrayList<EnglishAutocorrectMatch>(min(maxResults, scored.size))
        val seenWords = HashSet<String>(maxResults * 2)
        for ((match, _) in scored) {
            val key = match.word.lowercase(Locale.ROOT)
            if (!seenWords.add(key)) continue
            result.add(if (result.isEmpty()) match else match.copy(shouldAutoReplace = false))
            if (result.size >= maxResults) break
        }
        return result
    }

    private fun probeEditDistance2(
        lower: String,
        excludeLower: String?,
        alreadyCheckedIds: HashSet<Int>,
        nextWordBoostSet: Set<String>,
        outScored: ArrayList<Pair<EnglishAutocorrectMatch, Double>>
    ) {
        val len = lower.length
        val minLen = (len - 2).coerceAtLeast(3)
        val maxLen = (len + 2).coerceAtMost(MAX_LEN_BUCKET)
        val queryMask = computeCharMask(lower)
        val maxCost2 = if (len <= 4) 1.65 else 2.25

        for (bucketLen in minLen..maxLen) {
            val ids = topWordsByLength[bucketLen]
            for (id in ids) {
                if (id in alreadyCheckedIds) continue
                val entry = entries[id]
                if (entry.lower == lower || entry.lower == excludeLower) continue
                if (len <= 4 && entry.rank >= 4_500) continue

                if (Integer.bitCount(queryMask xor entryCharMasks[id]) > 4) continue

                val dist = EnglishAutocorrectEngine.qwertyPhoneticDamerauDistance(lower, entry.lower, maxCost = maxCost2)
                if (dist > maxCost2) continue

                val firstMismatchPenalty = if (lower[0] != entry.lower[0]) {
                    if (EnglishAutocorrectEngine.areQwertyAdjacent(lower[0], entry.lower[0])) 0.12 else 0.35
                } else {
                    0.0
                }
                val contextBonus = if (entry.lower in nextWordBoostSet) -0.24 else 0.0
                val effectiveCost = (dist + firstMismatchPenalty + contextBonus).coerceAtLeast(0.30)
                val rankPenalty = ln(entry.rank.toDouble() + 2.0) * 0.088
                val composite = effectiveCost + rankPenalty
                val autoReplace = computeShouldAutoReplace(lower, entry, effectiveCost, isMultiEdit = true)

                outScored.add(
                    EnglishAutocorrectMatch(
                        word = entry.canonical,
                        cost = effectiveCost,
                        rank = entry.rank,
                        isCurated = false,
                        shouldAutoReplace = autoReplace
                    ) to composite
                )
            }
        }
    }

    private fun probeRunTogetherSplits(
        lower: String,
        bestSingleWordCost: Double,
        outScored: ArrayList<Pair<EnglishAutocorrectMatch, Double>>
    ) {
        val len = lower.length
        var bestSplitMatch: EnglishAutocorrectMatch? = null
        var bestSplitComposite = Double.MAX_VALUE

        // 1. Clean missing-space split (`toobad` -> `too bad`, `ofthe` -> `of the`, `dontknow` -> `don't know`)
        for (k in 1 until len) {
            val leftRaw = lower.substring(0, k)
            val rightRaw = lower.substring(k)

            val leftContraction = EnglishAutocorrectTables.RUN_TOGETHER_LEFT_CONTRACTIONS[leftRaw]
            val leftRank: Int
            val leftDisplay: String
            val leftBigramKey: String
            when {
                leftContraction != null -> {
                    leftRank = 60
                    leftDisplay = leftContraction
                    leftBigramKey = leftRaw
                }
                k == 1 -> {
                    if (leftRaw != "a" && leftRaw != "i") continue
                    leftRank = if (leftRaw == "a") 5 else 8
                    leftDisplay = if (leftRaw == "i") "I" else "a"
                    leftBigramKey = leftRaw
                }
                else -> {
                    val r = exactRankByLower[leftRaw] ?: continue
                    if (r >= 2_600) continue
                    leftRank = r
                    leftDisplay = entries[r].canonical
                    leftBigramKey = leftRaw
                }
            }

            if (rightRaw.length < 2) continue
            val rightRank = exactRankByLower[rightRaw] ?: continue
            if (rightRank >= 2_600) continue
            val rightDisplay = entries[rightRank].canonical

            val isKnownBigram = WUBI_ENGLISH_BIGRAMS[leftBigramKey]?.any {
                it.equals(rightRaw, ignoreCase = true)
            } == true

            // Single-char left (`a` or `I`) requires a known conversational bigram (`a lot`, `I am`, `I think`)
            if (k == 1 && !isKnownBigram) continue
            // If `lower` is an active prefix of a single common word (`inter`+`est`? `interest` is exact anyway;
            // `under`+`stand` -> `understand` is exact; guard unfinished prefixes like `underst`!)
            if (lower in highFreqPrefixes && !isKnownBigram) continue

            val baseCost = if (isKnownBigram) 0.58 else 0.86
            val rankPenalty = (ln(leftRank.toDouble() + 3.0) + ln(rightRank.toDouble() + 3.0)) * 0.055
            val composite = baseCost + rankPenalty
            val combinedRank = maxOf(leftRank, rightRank)
            val autoReplace = isKnownBigram || (leftRank < 900 && rightRank < 900 && bestSingleWordCost > 0.85)

            if (composite < bestSplitComposite) {
                bestSplitComposite = composite
                bestSplitMatch = EnglishAutocorrectMatch(
                    word = "$leftDisplay $rightDisplay",
                    cost = baseCost,
                    rank = combinedRank,
                    isCurated = false,
                    shouldAutoReplace = autoReplace
                )
            }
        }

        // 2. Spacebar-neighbor fat-finger split (`c/v/b/n/m` hit instead of Spacebar: `ofbthe` -> `of the`, `isbgood` -> `is good`)
        if (bestSplitMatch == null && bestSingleWordCost > 1.25 && len in 6..20) {
            for (k in 2..(len - 3)) {
                val mid = lower[k]
                if (mid != 'b' && mid != 'v' && mid != 'n' && mid != 'c' && mid != 'm') continue
                val leftRaw = lower.substring(0, k)
                val rightRaw = lower.substring(k + 1)
                val leftRank = exactRankByLower[leftRaw] ?: continue
                val rightRank = exactRankByLower[rightRaw] ?: continue
                val isKnownBigram = WUBI_ENGLISH_BIGRAMS[leftRaw]?.any {
                    it.equals(rightRaw, ignoreCase = true)
                } == true
                if (!isKnownBigram && (leftRank >= 450 || rightRank >= 450)) continue

                val cost = if (isKnownBigram) 0.78 else 1.02
                val composite = cost + (ln(leftRank.toDouble() + 3.0) + ln(rightRank.toDouble() + 3.0)) * 0.055
                if (composite < bestSplitComposite) {
                    bestSplitComposite = composite
                    bestSplitMatch = EnglishAutocorrectMatch(
                        word = "${entries[leftRank].canonical} ${entries[rightRank].canonical}",
                        cost = cost,
                        rank = maxOf(leftRank, rightRank),
                        isCurated = false,
                        shouldAutoReplace = true
                    )
                }
            }
        }

        if (bestSplitMatch != null) {
            outScored.add(bestSplitMatch to bestSplitComposite)
        }
    }

    companion object {
        private const val SYMSPELL_INDEX_LIMIT = 55_000
        private const val SKELETON_INDEX_LIMIT = 45_000
        private const val MAX_BUCKET_POSTINGS = 16
        private const val MAX_SKELETON_POSTINGS = 12
        private const val HIGH_FREQ_PREFIX_RANK_LIMIT = 8_000
        private const val TOP_EDIT2_LIMIT = 18_000
        private const val MAX_LEN_BUCKET = 26
        private const val FAST_PREFIX_TOP_K = 64

        private fun isAsciiVowel(ch: Char): Boolean =
            ch == 'a' || ch == 'e' || ch == 'i' || ch == 'o' || ch == 'u' || ch == 'y'

        private fun computeSkeleton(lower: String): String {
            if (lower.isEmpty()) return ""
            val sb = StringBuilder(lower.length)
            var prev = '\u0000'
            for (i in lower.indices) {
                val ch = lower[i]
                if (ch == prev) continue
                prev = ch
                if (i == 0) {
                    sb.append(ch)
                } else if (isAsciiVowel(ch)) {
                    if (sb.last() != '*') sb.append('*')
                } else {
                    sb.append(ch)
                }
            }
            return sb.toString()
        }

        private fun computeCharMask(lower: String): Int {
            var mask = 0
            for (i in lower.indices) {
                val bit = lower[i] - 'a'
                if (bit in 0..25) {
                    mask = mask or (1 shl bit)
                }
            }
            return mask
        }

        fun build(
            rawWords: Iterable<Pair<String, Long>>,
            maxWords: Int = 110_000
        ): EnglishAutocorrectIndex {
            val bestByLower = LinkedHashMap<String, Pair<String, Long>>(min(maxWords, 16_384))
            val exactProtectedOnly = HashSet<String>(128)
            var highBandCount = 0
            var minHighBandWeight = Long.MAX_VALUE
            var maxRawWeight = 0L

            for ((rawWord, weight) in rawWords) {
                val trimmed = rawWord.trim()
                if (trimmed.isEmpty() || trimmed.length > 26) continue
                if (trimmed.startsWith('\'') || trimmed.contains('\'')) continue
                val lower = trimmed.lowercase(Locale.ROOT)
                var allAlpha = true
                for (ch in lower) {
                    if (ch !in 'a'..'z') {
                        allAlpha = false
                        break
                    }
                }
                if (!allAlpha) continue
                if (lower in EnglishAutocorrectEngine.CURATED_TYPOS) continue

                if (trimmed.length == 1) {
                    if (lower == "a" || lower == "i") exactProtectedOnly.add(lower)
                    continue
                }

                // Damped adult/offensive words (`weight <= 2`): protect literal input without ever suggesting
                if (weight <= 2L) {
                    exactProtectedOnly.add(lower)
                    continue
                }

                val safeWeight = weight.coerceAtLeast(3L)
                if (safeWeight > maxRawWeight) maxRawWeight = safeWeight
                if (safeWeight >= 850_000L) {
                    highBandCount++
                    if (safeWeight < minHighBandWeight) minHighBandWeight = safeWeight
                }
                val existing = bestByLower[lower]
                if (existing == null || safeWeight > existing.second) {
                    val canonical = if (trimmed == lower) lower else trimmed
                    bestByLower[lower] = canonical to safeWeight
                }
            }

            val hasCompressedHighBand = highBandCount >= 2_000 && minHighBandWeight < maxRawWeight
            val bandSpan = if (hasCompressedHighBand) (maxRawWeight - minHighBandWeight).toDouble() else 0.0

            for ((techWord, techWeight) in EnglishAutocorrectEngine.PROTECTED_TECH_AND_COMMON_WORDS) {
                val lower = techWord.lowercase(Locale.ROOT)
                if (lower.length < 2 || lower.length > 26) continue
                var allAlpha = true
                for (ch in lower) {
                    if (ch !in 'a'..'z') {
                        allAlpha = false
                        break
                    }
                }
                if (!allAlpha || lower in EnglishAutocorrectEngine.CURATED_TYPOS) continue
                val canonicalTech = if (techWord == lower) lower else techWord
                val effectiveWeight = if (hasCompressedHighBand) {
                    val frac = (techWeight.toDouble() / 30_000.0).coerceIn(0.0, 1.0)
                    maxOf(techWeight, minHighBandWeight + (bandSpan * (0.65 + 0.30 * frac)).toLong())
                } else {
                    techWeight
                }
                val existing = bestByLower[lower]
                if (existing == null) {
                    bestByLower[lower] = canonicalTech to effectiveWeight
                } else if (effectiveWeight > existing.second) {
                    val preservedCanonical = if (existing.first != lower) existing.first else canonicalTech
                    bestByLower[lower] = preservedCanonical to effectiveWeight
                }
            }

            val sorted = bestByLower.entries
                .sortedByDescending { it.value.second }
                .take(maxWords)

            val entries = Array(sorted.size) { idx ->
                val e = sorted[idx]
                WordEntry(
                    lower = e.key,
                    canonical = e.value.first,
                    rank = idx,
                    weight = e.value.second
                )
            }
            bestByLower.clear()

            val exactRankByLower = HashMap<String, Int>(entries.size * 4 / 3 + 16)
            val highFreqPrefixes = HashSet<String>(min(entries.size, HIGH_FREQ_PREFIX_RANK_LIMIT) * 4)
            val bestLongerPrefixRank = HashMap<String, Int>(min(entries.size, HIGH_FREQ_PREFIX_RANK_LIMIT) * 4)
            val deleteLists = HashMap<String, ArrayList<Int>>(min(entries.size, SYMSPELL_INDEX_LIMIT) * 4)
            val skelLists = HashMap<String, ArrayList<Int>>(min(entries.size, SKELETON_INDEX_LIMIT))
            val topLenLists = Array(MAX_LEN_BUCKET + 1) { ArrayList<Int>() }
            val entryCharMasks = IntArray(entries.size)
            val pref1Lists = Array(26) { ArrayList<Int>(FAST_PREFIX_TOP_K) }
            val pref2Lists = Array(26 * 26) { ArrayList<Int>(16) }

            val sb = StringBuilder(32)
            for (idx in entries.indices) {
                val w = entries[idx].lower
                val wLen = w.length
                exactRankByLower[w] = idx
                entryCharMasks[idx] = computeCharMask(w)

                val c0 = w[0] - 'a'
                if (c0 in 0..25) {
                    if (pref1Lists[c0].size < FAST_PREFIX_TOP_K) {
                        pref1Lists[c0].add(idx)
                    }
                    if (wLen >= 2) {
                        val c1 = w[1] - 'a'
                        if (c1 in 0..25) {
                            val b2 = c0 * 26 + c1
                            if (pref2Lists[b2].size < FAST_PREFIX_TOP_K) {
                                pref2Lists[b2].add(idx)
                            }
                        }
                    }
                }

                if (idx < TOP_EDIT2_LIMIT && wLen in 3..MAX_LEN_BUCKET) {
                    topLenLists[wLen].add(idx)
                }

                if (idx < HIGH_FREQ_PREFIX_RANK_LIMIT && wLen >= 3) {
                    val maxPref = min(wLen - 1, 8)
                    for (pLen in 2..maxPref) {
                        val pref = w.substring(0, pLen)
                        highFreqPrefixes.add(pref)
                        if (wLen >= pLen + 2 && !bestLongerPrefixRank.containsKey(pref)) {
                            bestLongerPrefixRank[pref] = idx
                        }
                    }
                }

                if (idx < SYMSPELL_INDEX_LIMIT && wLen in 2..22) {
                    for (i in 0 until wLen) {
                        sb.setLength(0)
                        if (i > 0) sb.append(w, 0, i)
                        if (i + 1 < wLen) sb.append(w, i + 1, wLen)
                        val delKey = sb.toString()
                        val list = deleteLists.getOrPut(delKey) { ArrayList(4) }
                        if (list.size < MAX_BUCKET_POSTINGS) {
                            if (list.isEmpty() || list[list.size - 1] != idx) {
                                list.add(idx)
                            }
                        }
                    }
                }

                if (idx < SKELETON_INDEX_LIMIT && wLen in 4..24) {
                    val skel = computeSkeleton(w)
                    if (skel.length >= 3) {
                        val sList = skelLists.getOrPut(skel) { ArrayList(4) }
                        if (sList.size < MAX_SKELETON_POSTINGS) {
                            sList.add(idx)
                        }
                    }
                }
            }

            val deletes1 = HashMap<String, IntArray>(deleteLists.size * 4 / 3 + 16)
            val deleteIterator = deleteLists.entries.iterator()
            while (deleteIterator.hasNext()) {
                val (k, list) = deleteIterator.next()
                deleteIterator.remove()
                deletes1[k] = IntArray(list.size) { i -> list[i] }
            }

            val skeletonBuckets = HashMap<String, IntArray>(skelLists.size * 4 / 3 + 16)
            val skeletonIterator = skelLists.entries.iterator()
            while (skeletonIterator.hasNext()) {
                val (k, list) = skeletonIterator.next()
                skeletonIterator.remove()
                skeletonBuckets[k] = IntArray(list.size) { i -> list[i] }
            }

            val topWordsByLength = Array(MAX_LEN_BUCKET + 1) { l ->
                val list = topLenLists[l]
                IntArray(list.size) { i -> list[i] }
            }
            val topByPrefix1 = Array(26) { i ->
                val list = pref1Lists[i]
                IntArray(list.size) { j -> list[j] }
            }
            val topByPrefix2 = Array(26 * 26) { i ->
                val list = pref2Lists[i]
                IntArray(list.size) { j -> list[j] }
            }

            return EnglishAutocorrectIndex(
                entries = entries,
                exactRankByLower = exactRankByLower,
                exactProtectedOnly = exactProtectedOnly,
                highFreqPrefixes = highFreqPrefixes,
                bestLongerPrefixRank = bestLongerPrefixRank,
                deletes1 = deletes1,
                skeletonBuckets = skeletonBuckets,
                topWordsByLength = topWordsByLength,
                entryCharMasks = entryCharMasks,
                topByPrefix1 = topByPrefix1,
                topByPrefix2 = topByPrefix2
            )
        }
    }
}

object EnglishAutocorrectEngine {

    const val COST_DOUBLE_TAP_DELETE = 0.42
    const val COST_DOUBLE_LETTER_INSERT = 0.55
    const val COST_ADJACENT_FAT_FINGER_DELETE = 0.58
    const val COST_ADJACENT_SUB = 0.60
    const val COST_TRANSPOSITION = 0.70
    const val COST_DOUBLE_CHAR_EDIT = 0.75
    const val COST_PHONETIC_VOWEL_SUB = 0.78
    const val COST_PHONETIC_CONSONANT_SUB = 0.84
    const val COST_INSERT_DELETE = 0.95
    const val COST_DISTANT_SUB = 1.35

    val CURATED_TYPOS: Map<String, String> get() = EnglishAutocorrectTables.CURATED_TYPOS
    val SECONDARY_SHORTHANDS: Map<String, String> get() = EnglishAutocorrectTables.SECONDARY_SHORTHANDS
    val CANONICAL_CONTRACTIONS: Map<String, String> get() = EnglishAutocorrectTables.CANONICAL_CONTRACTIONS
    val STRIPPED_TO_CONTRACTION: Map<String, String> get() = EnglishAutocorrectTables.STRIPPED_TO_CONTRACTION
    val PROTECTED_TECH_AND_COMMON_WORDS: List<Pair<String, Long>> get() = EnglishAutocorrectTables.PROTECTED_TECH_AND_COMMON_WORDS

    fun isStandardLowercaseContraction(lower: String): Boolean =
        EnglishAutocorrectTables.isStandardLowercaseContraction(lower)

    private val KEY_X = DoubleArray(26)
    private val KEY_Y = DoubleArray(26)
    private val ADJACENT_MATRIX = Array(26) { BooleanArray(26) }

    init {
        val coords = mapOf(
            'q' to (0.0 to 0.0), 'w' to (1.0 to 0.0), 'e' to (2.0 to 0.0), 'r' to (3.0 to 0.0), 't' to (4.0 to 0.0),
            'y' to (5.0 to 0.0), 'u' to (6.0 to 0.0), 'i' to (7.0 to 0.0), 'o' to (8.0 to 0.0), 'p' to (9.0 to 0.0),
            'a' to (0.5 to 1.0), 's' to (1.5 to 1.0), 'd' to (2.5 to 1.0), 'f' to (3.5 to 1.0), 'g' to (4.5 to 1.0),
            'h' to (5.5 to 1.0), 'j' to (6.5 to 1.0), 'k' to (7.5 to 1.0), 'l' to (8.5 to 1.0),
            'z' to (1.5 to 2.0), 'x' to (2.5 to 2.0), 'c' to (3.5 to 2.0), 'v' to (4.5 to 2.0), 'b' to (5.5 to 2.0),
            'n' to (6.5 to 2.0), 'm' to (7.5 to 2.0)
        )
        for ((ch, xy) in coords) {
            val idx = ch - 'a'
            KEY_X[idx] = xy.first
            KEY_Y[idx] = xy.second
        }
        for (i in 0 until 26) {
            for (j in 0 until 26) {
                if (i == j) continue
                val d = hypot(KEY_X[i] - KEY_X[j], KEY_Y[i] - KEY_Y[j])
                ADJACENT_MATRIX[i][j] = d <= 1.35
            }
        }
    }

    fun areQwertyAdjacent(a: Char, b: Char): Boolean {
        val ia = a.lowercaseChar() - 'a'
        val ib = b.lowercaseChar() - 'a'
        if (ia !in 0..25 || ib !in 0..25 || ia == ib) return false
        return ADJACENT_MATRIX[ia][ib]
    }

    private fun isVowel(ch: Char): Boolean =
        ch == 'a' || ch == 'e' || ch == 'i' || ch == 'o' || ch == 'u' || ch == 'y'

    private fun arePhoneticConsonants(a: Char, b: Char): Boolean {
        val x = if (a < b) a else b
        val y = if (a < b) b else a
        return (x == 'c' && (y == 'k' || y == 's')) ||
            (x == 's' && y == 'z') ||
            (x == 'f' && y == 'v') ||
            (x == 'p' && y == 'b') ||
            (x == 't' && y == 'd') ||
            (x == 'm' && y == 'n')
    }

    /**
     * Pure QWERTY spatial-weighted Optimal String Alignment (Damerau-Levenshtein) distance.
     */
    fun qwertyDamerauDistance(
        a: String,
        b: String,
        maxCost: Double = 2.15
    ): Double = computeWeightedDamerau(a, b, maxCost, phoneticInterior = false)

    /**
     * QWERTY spatial + interior phonetic vowel/consonant Damerau-Levenshtein distance for
     * combined fat-finger & English spelling error correction.
     */
    fun qwertyPhoneticDamerauDistance(
        a: String,
        b: String,
        maxCost: Double = 2.25
    ): Double = computeWeightedDamerau(a, b, maxCost, phoneticInterior = true)

    private fun computeWeightedDamerau(
        a: String,
        b: String,
        maxCost: Double,
        phoneticInterior: Boolean
    ): Double {
        if (a == b) return 0.0
        val n = a.length
        val m = b.length
        if (n == 0) return m * COST_INSERT_DELETE
        if (m == 0) return n * COST_INSERT_DELETE
        if (abs(n - m) * COST_DOUBLE_TAP_DELETE > maxCost) return maxCost + 1.0

        val inf = maxCost + 10.0
        var prev2 = DoubleArray(m + 1) { inf }
        var prev1 = DoubleArray(m + 1)
        for (j in 1..m) {
            val cb = b[j - 1]
            val insDupBonus = (j >= 2 && b[j - 2] == cb) || (j < m && b[j] == cb)
            prev1[j] = prev1[j - 1] + if (insDupBonus) COST_DOUBLE_LETTER_INSERT else COST_INSERT_DELETE
        }
        var curr = DoubleArray(m + 1)

        for (i in 1..n) {
            val ca = a[i - 1]
            val delDupBonus = (i >= 2 && a[i - 2] == ca) || (i < n && a[i] == ca)
            val delAdjBonus = !delDupBonus && (
                (i >= 2 && areQwertyAdjacent(a[i - 2], ca)) ||
                    (i < n && areQwertyAdjacent(a[i], ca))
                )
            val delCost = when {
                delDupBonus -> COST_DOUBLE_TAP_DELETE
                delAdjBonus -> COST_ADJACENT_FAT_FINGER_DELETE
                else -> COST_INSERT_DELETE
            }
            curr[0] = prev1[0] + delCost
            var rowMin = curr[0]

            for (j in 1..m) {
                val cb = b[j - 1]
                val subCost = when {
                    ca == cb -> 0.0
                    areQwertyAdjacent(ca, cb) -> COST_ADJACENT_SUB
                    phoneticInterior && i > 1 && j > 1 && isVowel(ca) && isVowel(cb) -> COST_PHONETIC_VOWEL_SUB
                    phoneticInterior && i > 1 && j > 1 && arePhoneticConsonants(ca, cb) -> COST_PHONETIC_CONSONANT_SUB
                    else -> COST_DISTANT_SUB
                }
                val insDupBonus = (j >= 2 && b[j - 2] == cb) || (j < m && b[j] == cb)
                val insCost = if (insDupBonus) COST_DOUBLE_LETTER_INSERT else COST_INSERT_DELETE

                var best = min(
                    prev1[j] + delCost,
                    min(curr[j - 1] + insCost, prev1[j - 1] + subCost)
                )
                if (i >= 2 && j >= 2 && ca == b[j - 2] && a[i - 2] == cb && ca != cb) {
                    val trans = prev2[j - 2] + COST_TRANSPOSITION
                    if (trans < best) best = trans
                }
                curr[j] = best
                if (best < rowMin) rowMin = best
            }

            if (rowMin > maxCost) return maxCost + 1.0
            val tmp = prev2
            prev2 = prev1
            prev1 = curr
            curr = tmp
        }

        return prev1[m]
    }
}
