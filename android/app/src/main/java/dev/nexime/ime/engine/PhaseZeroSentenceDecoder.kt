package dev.nexime.ime

import android.database.sqlite.SQLiteDatabase
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

private fun AndroidPhaseZeroLexicon.checkApostropheBoundaries(sylsStr: String, expandedWithApos: String): Boolean {
    if ('\'' !in expandedWithApos || sylsStr.isEmpty()) return true
    val parts = expandedWithApos.split('\'').filter { it.isNotEmpty() }
    if (parts.size <= 1) return true

    val requiredBoundaries = HashSet<Int>(parts.size)
    var acc = 0
    for (i in 0 until parts.size - 1) {
        acc += parts[i].length
        requiredBoundaries.add(acc)
    }

    val actualEnds = HashSet<Int>(8)
    var pos = 0
    for (s in sylsStr.split(' ')) {
        if (s.isEmpty()) continue
        pos += s.length
        actualEnds.add(pos)
    }
    for (b in requiredBoundaries) {
        if (b !in actualEnds) return false
    }
    return true
}

private fun AndroidPhaseZeroLexicon.isValidFullExactRow(
    row: AndroidPhaseZeroLexicon.WordRow,
    expanded: ExpandedInput,
    expectedSylStr: String,
    isShuangpin: Boolean
): Boolean {
    val totalSyls = expanded.syllables.size
    if (row.syls.isEmpty()) {
        return if (totalSyls == 1) {
            row.word.codePointCount(0, row.word.length) == 1
        } else {
            true
        }
    }
    if (isShuangpin) {
        return row.syls == expectedSylStr
    }
    // Quanpin: single-syllable inputs must not let multi-syllable words (e.g. `tian` -> `ti an` `提案`)
    // masquerade as 1-syllable matches above single characters.
    if (totalSyls == 1 && (' ' in row.syls || row.syls != expanded.syllables[0])) {
        return false
    }
    return checkApostropheBoundaries(row.syls, expanded.expandedPinyin)
}

fun AndroidPhaseZeroLexicon.querySync(
    expanded: ExpandedInput,
    rawInput: String = "",
    schemaId: String = "microsoft",
    limit: Int = 1000,
    typoTolerant: Boolean = true,
    userSpanLookup: ((String, Int) -> List<Pair<String, Long>>)? = null,
    singleCharPriority: Boolean = false,
    fuzzyConfig: FuzzyPinyinConfig = FuzzyPinyinConfig.DEFAULT,
    focusedPrefixSpan: Int = 0,
    quanpinCompletion: Boolean = true
): List<RichCandidate> {
    queryRimeToolsOrNull(rawInput)?.let { return it }
    if (expanded.syllables.isEmpty() || limit <= 0) return emptyList()

    val schemaType = ShuangpinDecoder.getSchema(schemaId).type
    val isShuangpin = schemaType == SchemaType.SHUANGPIN
    val totalSyls = expanded.syllables.size
    val lastSyl = expanded.syllables.last()
    val hasTrailingInitial = totalSyls >= 2 && lastSyl in AndroidPhaseZeroLexicon.INCOMPLETE_INITIALS
    val hasQuanpinCompletion = quanpinCompletion && schemaType == SchemaType.QUANPIN && !rawInput.endsWith('\'') &&
        ShuangpinDecoder.syllableCompletions(lastSyl).isNotEmpty()
    val fullKey = expanded.cleanPinyin
    val expectedFullSylStr = expanded.syllables.joinToString(" ")
    val aux = expanded.auxFilter?.trim()?.lowercase(Locale.ROOT).orEmpty()
    val out = LinkedHashMap<String, RichCandidate>(if (totalSyls == 1) 256 else 128)
    val fuzzyActive = fuzzyConfig.enabled
    var segmentedFallback: RichCandidate? = null

    fun upsert(cand: RichCandidate) {
        val prev = out[cand.text]
        if (prev == null) {
            out[cand.text] = cand
        } else {
            val (winner, runnerUp) = if (cand.score > prev.score) cand to prev else prev to cand
            val mergedToneMask = winner.toneMask or runnerUp.toneMask
            val mergedStrokeCount = if (winner.strokeCount > 0) winner.strokeCount else runnerUp.strokeCount
            out[cand.text] = if (mergedToneMask != winner.toneMask || mergedStrokeCount != winner.strokeCount) {
                winner.copy(toneMask = mergedToneMask, strokeCount = mergedStrokeCount)
            } else {
                winner
            }
        }
    }

    fun emitComposedSentences(sqlite: SQLiteDatabase?) {
        if (totalSyls < 2 || (totalSyls > 14 && (aux.isNotEmpty() ||
                out.values.any { it.consumedSyllables == totalSyls }))) return
        val composed = composeSentencesDag(
            sqlite = sqlite,
            expanded = expanded,
            rawInput = rawInput,
            schemaId = schemaId,
            aux = aux,
            topK = if (totalSyls > 14) 1 else if (aux.isNotEmpty()) 12 else 6,
            userSpanLookup = userSpanLookup,
            fuzzyConfig = if (sqlite != null && fuzzyActive) fuzzyConfig else FuzzyPinyinConfig.DISABLED,
            hasIncompleteQuanpinTail = hasQuanpinCompletion && lastSyl !in ShuangpinDecoder.validSyllables
        )
        var dagEmitted = 0
        for (path in composed) {
            val sentence = path.text
            if (path.literalCount > 0) {
                if (dagEmitted == 0 && path.literalCount < totalSyls) {
                    segmentedFallback = RichCandidate(
                        id = "dag_segmented_$sentence",
                        text = sentence,
                        score = if (path.lastMatchedEnd + path.literalCount == totalSyls) 110.0 else 130.0,
                        source = "sentence_segmented",
                        consumedSyllables = totalSyls
                    )
                }
                break
            }
            if (aux.isNotEmpty() && !matchesWordAux(sentence, aux, schemaId)) continue
            if (!out.containsKey(sentence)) {
                val dagScore = when {
                    aux.isNotEmpty() -> 226.0 - dagEmitted * 2.5
                    dagEmitted == 0 -> 188.0
                    else -> 136.0 - dagEmitted * 1.5
                }
                upsert(
                    RichCandidate(
                        id = "dag_${dagEmitted}_$sentence",
                        text = sentence,
                        score = dagScore,
                        source = "sentence_dag",
                        consumedSyllables = totalSyls
                    )
                )
            }
            dagEmitted++
            if (dagEmitted >= 6) break
        }
    }

    // 0. Rime date / time / week phonetic shortcuts + mixed-case identifier preservation (`useState`, `iPhone`, `GitHub`, `MySQL`)
    if (aux.isEmpty()) {
        val trimmedRaw = rawInput.trim()
        if (trimmedRaw.length in 2..24 &&
            trimmedRaw.all { it in 'a'..'z' || it in 'A'..'Z' } &&
            trimmedRaw.any { it.isUpperCase() }
        ) {
            upsert(
                RichCandidate(
                    id = "en_raw_$trimmedRaw",
                    text = trimmedRaw,
                    score = 248.0,
                    source = "en_raw",
                    consumedSyllables = totalSyls
                )
            )
        }
        injectPhoneticShortcuts(rawInput, fullKey, totalSyls, ::upsert)
    }

    // 1. Custom phrases (`u->是`, `v->这`, `w->我`, `d->的`, etc.) across all Shuangpin schemas
    if (aux.isEmpty() && isShuangpin) {
        val cleanRaw = rawInput.replace("'", "").lowercase(Locale.ROOT)
        customPhrases[cleanRaw]?.forEachIndexed { idx, phrase ->
            val isSingleCp = phrase.codePointCount(0, phrase.length) == 1
            val toneSyl = if (totalSyls == 1) expanded.syllables.firstOrNull() else null
            upsert(
                RichCandidate(
                    id = "cp_${idx}_$phrase",
                    text = phrase,
                    score = 204.0 - idx * 4.0,
                    source = "custom_phrase",
                    consumedSyllables = totalSyls,
                    toneMask = if (isSingleCp) getToneMaskForChar(phrase, toneSyl) else 0,
                    strokeCount = if (isSingleCp) getStrokeCountForChar(phrase) else 0
                )
            )
        }
    }

    // 1b. Quanpin Jianpin (简拼) instant lookup (`zg`->`中国`, `bj`->`北京`, `nh`->`你好`, `sh`->`上海`/`生活`, `zgr`->`中国人`, `zhg`->`中国`)
    val cleanRaw = rawInput.replace("'", "").lowercase(Locale.ROOT).ifEmpty { fullKey }
    val isRetroflexTwoLetterJianpin = !isShuangpin &&
        aux.isEmpty() &&
        (cleanRaw == "sh" || cleanRaw == "zh" || cleanRaw == "ch")
    val isAllInitialsJianpin = !isShuangpin &&
        aux.isEmpty() &&
        totalSyls in 2..6 &&
        expanded.syllables.all { it in AndroidPhaseZeroLexicon.INCOMPLETE_INITIALS || it in AndroidPhaseZeroLexicon.JIANPIN_ZERO_INITIALS } &&
        expanded.syllables.any { it in AndroidPhaseZeroLexicon.INCOMPLETE_INITIALS }
    if (isAllInitialsJianpin || isRetroflexTwoLetterJianpin) {
        val jpKey = if (isRetroflexTwoLetterJianpin) cleanRaw else fullKey
        val jpHits = lookupJianpin(jpKey)
        val jpBaseScore = if (isRetroflexTwoLetterJianpin) 178.0 else 186.0
        jpHits.forEachIndexed { idx, (word, weight) ->
            val wBonus = min(12.0, log10(weight.coerceAtLeast(1.0)) * 2.2)
            upsert(
                RichCandidate(
                    id = "jp_${idx}_$word",
                    text = word,
                    score = jpBaseScore + wBonus - idx * 1.5,
                    source = "lexicon_jianpin",
                    consumedSyllables = totalSyls
                )
            )
        }
    }

    val sqlite = acquireDbReference()
    try {
        if (sqlite != null) {
            // 2. Exact full-length words from SQLite (`base_words`) + syls boundary & aux validation
            val exactEmitCap = when {
                aux.isNotEmpty() -> min(limit, 96)
                totalSyls == 1 -> min(limit, 32)
                else -> min(limit, 80)
            }
            val exactFetchLimit = when {
                aux.isNotEmpty() -> 160
                totalSyls == 1 -> 64
                else -> max(exactEmitCap * 2, 120)
            }
            val exactRows = queryBaseWordsRaw(sqlite, fullKey, exactFetchLimit)
            var emittedExactRank = 0
            var emittedSplitRank = 0
            for (row in exactRows) {
                val isExactValid = isValidFullExactRow(row, expanded, expectedFullSylStr, isShuangpin)
                if (!isExactValid) {
                    // Ambiguous 1-syllable Quanpin 2-syllable splits (`xian`->`西安`, `tian`->`提案`, `lian`->`立案`)
                    // Appear cleanly below top single-character matches instead of being dropped.
                    if (!isShuangpin &&
                        totalSyls == 1 &&
                        aux.isEmpty() &&
                        emittedSplitRank < 4 &&
                        row.weight >= 500L &&
                        row.syls.count { it == ' ' } == 1 &&
                        checkApostropheBoundaries(row.syls, expanded.expandedPinyin)
                    ) {
                        upsert(
                            RichCandidate(
                                id = "bw_split_${emittedSplitRank}_${row.word}",
                                text = row.word,
                                score = 174.5 - emittedSplitRank * 1.5,
                                source = "lexicon_exact",
                                consumedSyllables = 1
                            )
                        )
                        emittedSplitRank++
                    }
                    continue
                }
                if (aux.isNotEmpty() && !matchesWordAux(row.word, aux, schemaId)) continue
                val wBonus = min(14.0, log10(row.weight.coerceAtLeast(1L).toDouble()) * 2.6)
                val rankDecay = if (emittedExactRank < 4) {
                    emittedExactRank * 1.8
                } else {
                    7.2 + (emittedExactRank - 4) * 0.15
                }
                val isExactSingleChar = (totalSyls == 1 || singleCharPriority) &&
                    row.word.codePointCount(0, row.word.length) == 1
                upsert(
                    RichCandidate(
                        id = "bw_full_${emittedExactRank}_${row.word}",
                        text = row.word,
                        score = (if (aux.isNotEmpty()) 235.0 else 188.0) + wBonus - rankDecay,
                        source = "lexicon_exact",
                        consumedSyllables = totalSyls,
                        toneMask = if (isExactSingleChar) getToneMaskForChar(row.word, expanded.syllables.first()) else 0,
                        strokeCount = if (isExactSingleChar) getStrokeCountForChar(row.word) else 0
                    )
                )
                emittedExactRank++
                if (emittedExactRank >= exactEmitCap) break
            }

            // 2b. Complete a trailing initial or Quanpin syllable prefix (`bzj`, `beiji` -> 北京)
            if (totalSyls >= 2 && (hasTrailingInitial || hasQuanpinCompletion) && !isAllInitialsJianpin) {
                val trailLimit = min(limit, 32)
                val trailRows = queryBaseWordsWithTrailingPrefix(
                    sqlite = sqlite,
                    prefixSyllables = expanded.syllables.dropLast(1),
                    lastSyl = lastSyl,
                    schemaId = schemaId,
                    limit = trailLimit,
                    requireLongerTail = !hasTrailingInitial
                )
                var trailRank = 0
                for ((word, weight, _) in trailRows) {
                    if (aux.isNotEmpty() && !matchesWordAux(word, aux, schemaId)) continue
                    val wBonus = min(14.0, log10(weight.coerceAtLeast(1L).toDouble()) * 2.6)
                    val trailDecay = if (trailRank < 4) {
                        trailRank * 1.8
                    } else {
                        7.2 + (trailRank - 4) * 0.2
                    }
                    upsert(
                        RichCandidate(
                            id = "bw_trail_${trailRank}_$word",
                            text = word,
                            score = (if (aux.isNotEmpty()) 232.0 else if (hasTrailingInitial) 185.0 else 182.0) +
                                wBonus - trailDecay,
                            source = if (hasTrailingInitial) "lexicon_exact" else "lexicon_completion",
                            consumedSyllables = totalSyls
                        )
                    )
                    trailRank++
                    if (trailRank >= trailLimit) break
                }
            }

            // 2c. Complete configurable Fuzzy Pinyin (always active when enabled — never gated by exact count)
            if (fuzzyActive &&
                aux.isEmpty() &&
                totalSyls in 1..4 &&
                lastSyl !in AndroidPhaseZeroLexicon.INCOMPLETE_INITIALS
            ) {
                val fuzzyVariants = FuzzyPinyinConfig.expandFuzzyPinyinVariants(
                    syllables = expanded.syllables,
                    config = fuzzyConfig,
                    maxVariants = 5
                )
                var fuzzyIdx = 0
                for (variantSyls in fuzzyVariants) {
                    val fuzzyKey = variantSyls.joinToString("")
                    val expectedVariantSylStr = variantSyls.joinToString(" ")
                    val fuzzyRows = queryBaseWordsRaw(sqlite, fuzzyKey, 16)
                    for ((word, weight, syls) in fuzzyRows) {
                        if (syls.isNotEmpty()) {
                            if (syls != expectedVariantSylStr) continue
                        } else if (word.codePointCount(0, word.length) != totalSyls) {
                            continue
                        }
                        val wBonus = min(6.0, log10(weight.coerceAtLeast(1L).toDouble()) * 1.0)
                        upsert(
                            RichCandidate(
                                id = "bw_fuzzy_${fuzzyIdx}_$word",
                                text = word,
                                score = 171.0 + wBonus - fuzzyIdx * 1.1,
                                source = "lexicon_fuzzy",
                                consumedSyllables = totalSyls
                            )
                        )
                        fuzzyIdx++
                        if (fuzzyIdx >= 12) break
                    }
                    if (fuzzyIdx >= 12) break
                }
            }

            // 3. K-Best Syllable-DAG Sentence Composer (`viyuruhe -> 至于如何`, `yij;xplmwjle -> 已经训练完了`)
            // Only `dagEmitted == 0` gets top-bar sentence priority (`188.0`); secondary
            // compositions stay below real progressive prefix words so the 4-slot top bar
            // matches NexIME/Rime ergonomics while still enriching the expanded candidate grid.
            emitComposedSentences(sqlite)

            // 4. Progressive partial selection prefixes (`k = min(4, totalSyls - 1)` down to 2)
            // with strict syllable boundary validation so expanded candidate grids offer rich
            // multi-char sub-span choices for every prefix length.
            if (totalSyls >= 3 && aux.isEmpty()) {
                val prefixLengths = buildList {
                    if (focusedPrefixSpan in 2 until totalSyls) add(focusedPrefixSpan)
                    for (k in min(4, totalSyls - 1) downTo 2) {
                        if (k != focusedPrefixSpan) add(k)
                    }
                }
                for (prefixLen in prefixLengths) {
                    val isFocusedSpan = prefixLen == focusedPrefixSpan
                    val prefixSyls = expanded.syllables.take(prefixLen)
                    val prefixKey = prefixSyls.joinToString("")
                    val expectedPrefixSylStr = prefixSyls.joinToString(" ")
                    val maxEmitForSpan = when {
                        isFocusedSpan -> 16
                        prefixLen == 4 -> 10
                        prefixLen == 3 -> 12
                        else -> 16
                    }
                    val prefixRows = queryBaseWordsRaw(sqlite, prefixKey, 48)
                    var pRank = 0
                    for ((word, weight, syls) in prefixRows) {
                        if (syls.isNotEmpty()) {
                            if (syls != expectedPrefixSylStr) continue
                        } else if (word.codePointCount(0, word.length) != prefixLen) {
                            continue
                        }
                        val wBonus = min(6.0, log10(weight.coerceAtLeast(1L).toDouble()) * 1.0)
                        val score = if (pRank == 0) {
                            val topBase = when {
                                isFocusedSpan -> 172.0
                                prefixLen == 4 -> 169.0
                                prefixLen == 3 -> 168.0
                                else -> 166.0
                            }
                            topBase + wBonus
                        } else {
                            val subBase = when {
                                isFocusedSpan -> 162.0
                                prefixLen >= 4 -> 160.0
                                prefixLen == 3 -> 154.0
                                else -> 148.0
                            }
                            subBase + wBonus * 0.5 - pRank * 0.4
                        }
                        upsert(
                            RichCandidate(
                                id = "bw_p${prefixLen}_${pRank}_$word",
                                text = word,
                                score = score,
                                source = "lexicon_exact",
                                consumedSyllables = prefixLen
                            )
                        )
                        pRank++
                        if (pRank >= maxEmitForSpan) break
                    }
                }
            }
        }
    } finally {
        if (sqlite != null) {
            runCatching { sqlite.releaseReference() }
        }
    }

    // 5. Single-character dictionary (`single_chars.json` + SQLite `char_pinyin`) + `[` / `` ` `` aux filtering
    val firstSyl = expanded.syllables.first()
    val charPool = if (totalSyls == 1 && hasQuanpinCompletion &&
        firstSyl !in ShuangpinDecoder.validSyllables && firstSyl !in AndroidPhaseZeroLexicon.INCOMPLETE_INITIALS
    ) {
        lookupCompletionChars(firstSyl)
    } else {
        lookupSingleCharPool(firstSyl)
    }
    if (charPool.isNotEmpty()) {
        var charCount = 0
        val maxChars = when {
            totalSyls == 1 -> min(charPool.size, limit)
            singleCharPriority -> min(charPool.size, limit)
            aux.isNotEmpty() -> min(charPool.size, min(limit, 80))
            else -> min(charPool.size, min(limit, 120))
        }
        for (entry in charPool) {
            if (aux.isNotEmpty()) {
                val codes = entry.codesForSchema(schemaId)
                if (codes.none { it.startsWith(aux) }) continue
            }
            val hint = if (totalSyls == 1 || aux.isNotEmpty()) entry.primaryHint(schemaId) else ""
            val baseScore = when {
                aux.isNotEmpty() && totalSyls == 1 -> 244.0 - charCount * 0.5
                aux.isNotEmpty() -> 218.0 - charCount * 0.5
                totalSyls == 1 -> if (charCount < 10) {
                    182.0 - charCount * 1.2
                } else {
                    170.0 - (charCount - 10) * 0.08
                }
                else -> 122.0 - charCount * 0.08
            }
            upsert(
                RichCandidate(
                    id = "sc_${charCount}_${entry.ch}",
                    text = entry.ch,
                    comment = hint,
                    score = baseScore,
                    source = "single_chars",
                    consumedSyllables = 1,
                    toneMask = if (totalSyls == 1 || singleCharPriority) getToneMaskForChar(entry.ch, firstSyl) else 0,
                    strokeCount = if (totalSyls == 1 || singleCharPriority) getStrokeCountForChar(entry.ch) else 0
                )
            )
            charCount++
            if (charCount >= maxChars) break
        }
    }

    // 5b. Single-character Fuzzy Pinyin (always active when enabled, scored cleanly below exact top chars)
    if (fuzzyActive && totalSyls == 1 && aux.isEmpty() && firstSyl !in AndroidPhaseZeroLexicon.INCOMPLETE_INITIALS) {
        val fuzzyAlts = FuzzyPinyinConfig.fuzzyAlternativesForSyllable(firstSyl, fuzzyConfig)
        var scFuzzyIdx = 0
        for (altSyl in fuzzyAlts.take(3)) {
            val altPool = lookupSingleCharPool(altSyl)
            for (entry in altPool.take(6)) {
                upsert(
                    RichCandidate(
                        id = "sc_fuzzy_${scFuzzyIdx}_${entry.ch}",
                        text = entry.ch,
                        comment = entry.primaryHint(schemaId),
                        score = 169.0 - scFuzzyIdx * 1.1,
                        source = "lexicon_fuzzy",
                        consumedSyllables = 1,
                        toneMask = getToneMaskForChar(entry.ch, altSyl),
                        strokeCount = getStrokeCountForChar(entry.ch)
                    )
                )
                scFuzzyIdx++
                if (scFuzzyIdx >= 12) break
            }
            if (scFuzzyIdx >= 12) break
        }
    }

    // 6. Emergency bootstrap fallback if assets haven't finished extracting yet
    if (out.isEmpty() && aux.isEmpty()) {
        bootstrapDict[fullKey]?.forEachIndexed { idx, (word, src) ->
            if (totalSyls == 1 && word.codePointCount(0, word.length) > 1) return@forEachIndexed
            upsert(
                RichCandidate(
                    id = "boot_${idx}_$word",
                    text = word,
                    score = 175.0 - idx * 4.0,
                    source = src,
                    consumedSyllables = totalSyls
                )
            )
        }
        if (out.isEmpty() && hasTrailingInitial) {
            var bootRank = 0
            for ((k, entries) in bootstrapDict) {
                if (k.startsWith(fullKey) && k.length <= fullKey.length + 5) {
                    for ((word, src) in entries) {
                        upsert(
                            RichCandidate(
                                id = "boot_trail_${bootRank}_$word",
                                text = word,
                                score = 172.0 - bootRank * 4.0,
                                source = src,
                                consumedSyllables = totalSyls
                            )
                        )
                        bootRank++
                    }
                }
            }
        }
    }
    if (sqlite == null && aux.isEmpty() && bootstrapDict[fullKey].isNullOrEmpty()) {
        emitComposedSentences(null)
        if (out.values.none { it.consumedSyllables == totalSyls }) {
            for (end in min(6, totalSyls - 1) downTo 2) {
                val hits = lookupBootstrapSpan(expanded.syllables.subList(0, end))
                if (hits.isEmpty()) continue
                for ((index, hit) in hits.withIndex()) {
                    upsert(RichCandidate(
                        id = "boot_prefix_${hit.word}",
                        text = hit.word,
                        score = 170.0 - index,
                        source = "lexicon_exact",
                        consumedSyllables = end
                    ))
                }
                break
            }
        }
        if (charPool.isEmpty()) {
            for ((index, entry) in bootstrapDagCharacters[firstSyl].orEmpty().withIndex()) {
                upsert(RichCandidate(
                    id = "boot_char_${entry.ch}",
                    text = entry.ch,
                    score = (if (totalSyls == 1) 175.0 else 122.0) - index,
                    source = "single_chars",
                    consumedSyllables = 1
                ))
            }
        }
    }

    val fallback = segmentedFallback
    if (fallback != null && out.values.none { it.consumedSyllables == totalSyls && it.text.any { ch -> ch in '\u3400'..'\u9fff' } }) {
        upsert(fallback)
        val literal = if (rawInput.any { it.isUpperCase() }) rawInput else fullKey.ifEmpty { rawInput }
        if (literal.isNotEmpty() && literal != fallback.text && literal !in out) {
            upsert(RichCandidate(
                id = "fallback_raw",
                text = literal,
                score = 10.0,
                source = "raw_fallback",
                consumedSyllables = totalSyls
            ))
        }
    }

    // 7. Sort, cap, and attach subtle Rime-ice typo reminders (`→ $normative`)
    val sorted = out.values.sortedByDescending { it.score }
    val capped = if (sorted.size > limit) sorted.subList(0, limit) else sorted
    return capped.map { cand ->
        if (cand.source != "single_chars" && !cand.hasComment() && cand.rich == null) {
            val normative = AndroidPhaseZeroLexicon.TYPO_CORRECTIONS[cand.text]
            if (normative != null && normative != cand.text) {
                cand.copy(comment = "→ $normative")
            } else {
                cand
            }
        } else {
            cand
        }
    }
}

private fun AndroidPhaseZeroLexicon.fuzzyAlternativesForSyllable(
    syl: String,
    config: FuzzyPinyinConfig = FuzzyPinyinConfig.DEFAULT
): List<String> = FuzzyPinyinConfig.fuzzyAlternativesForSyllable(syl, config)

private fun AndroidPhaseZeroLexicon.generateFuzzySyllableVariants(
    syllables: List<String>,
    maxVariants: Int = 5,
    config: FuzzyPinyinConfig = FuzzyPinyinConfig.DEFAULT
): List<List<String>> = FuzzyPinyinConfig.expandFuzzyPinyinVariants(syllables, config, maxVariants)

private fun AndroidPhaseZeroLexicon.injectPhoneticShortcuts(
    rawInput: String,
    fullKey: String,
    totalSyls: Int,
    upsert: (RichCandidate) -> Unit
) {
    val rawKey = rawInput.replace("'", "").lowercase(Locale.ROOT)
    val cleanFull = fullKey.lowercase(Locale.ROOT)

    fun matchesAny(vararg keys: String): Boolean {
        return rawKey in keys || cleanFull in keys
    }

    fun emitDateBundle(cal: Calendar, idPrefix: String, baseScore: Double, dayTag: Int) {
        val year = cal.get(Calendar.YEAR)
        val month = cal.get(Calendar.MONTH) + 1
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val d = cal.time
        val iso = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(d)
        val zh = "${year}年${month}月${day}日"
        val zhNum = ChineseCalendarLogic.formatChineseNumeralDate(year, month, day)
        val weekZh = ChineseCalendarLogic.formatWeekdayZh(year, month, day)
        upsert(RichCandidate("${idPrefix}_iso", iso, caption = CandidateCaption(dayTag), score = baseScore, source = "plugin", consumedSyllables = totalSyls))
        upsert(RichCandidate("${idPrefix}_zh", zh, caption = CandidateCaption(dayTag), score = baseScore - 1.2, source = "plugin", consumedSyllables = totalSyls))
        upsert(RichCandidate("${idPrefix}_num", zhNum, caption = CandidateCaption(R.string.service_han_date), score = baseScore - 2.4, source = "plugin", consumedSyllables = totalSyls))
        if (weekZh.isNotEmpty()) {
            upsert(RichCandidate("${idPrefix}_wk", weekZh, caption = CandidateCaption(dayTag), score = baseScore - 3.6, source = "plugin", consumedSyllables = totalSyls))
        }
        ChineseCalendarLogic.solarToLunar(year, month, day)?.let { lunar ->
            upsert(
                RichCandidate(
                    id = "${idPrefix}_lunar",
                    text = lunar.shortLunarText,
                    caption = CandidateCaption(R.string.service_lunar_year, listOf(lunar.ganZhiYear, lunar.zodiac)),
                    score = baseScore - 4.8,
                    source = "plugin",
                    consumedSyllables = totalSyls
                )
            )
        }
        ChineseCalendarLogic.getSolarTerm(year, month, day)?.let { term ->
            upsert(
                RichCandidate(
                    id = "${idPrefix}_term",
                    text = term,
                    caption = CandidateCaption(R.string.service_today_solar_term),
                    score = baseScore - 5.4,
                    source = "plugin",
                    consumedSyllables = totalSyls
                )
            )
        }
    }

    when {
        matchesAny("date", "rq", "riqi", "jintian", "jt") -> {
            val base = if (rawKey == "date") 212.0 else 193.5
            emitDateBundle(Calendar.getInstance(), "rt_today", base, R.string.service_today)
        }
        matchesAny("mingtian", "mt") -> {
            val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 1) }
            emitDateBundle(cal, "rt_tmr", 193.5, R.string.service_tomorrow)
        }
        matchesAny("zuotian", "zt") -> {
            val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
            emitDateBundle(cal, "rt_ydy", 193.5, R.string.service_yesterday)
        }
        matchesAny("nongli", "nl", "yinli", "yl") -> {
            val cal = Calendar.getInstance()
            val year = cal.get(Calendar.YEAR)
            val month = cal.get(Calendar.MONTH) + 1
            val day = cal.get(Calendar.DAY_OF_MONTH)
            val base = 194.0
            ChineseCalendarLogic.solarToLunar(year, month, day)?.let { lunar ->
                upsert(RichCandidate("rt_nl_short", lunar.shortLunarText, caption = CandidateCaption(R.string.service_zodiac_year, listOf(lunar.zodiac)), score = base, source = "plugin", consumedSyllables = totalSyls))
                upsert(RichCandidate("rt_nl_full", lunar.fullLunarText, caption = CandidateCaption(R.string.service_lunar_stems_branches), score = base - 1.2, source = "plugin", consumedSyllables = totalSyls))
                upsert(RichCandidate("rt_nl_zodiac", "${lunar.ganZhiYear}(${lunar.zodiac}年)", caption = CandidateCaption(R.string.service_zodiac), score = base - 2.4, source = "plugin", consumedSyllables = totalSyls))
            }
            ChineseCalendarLogic.getSolarTermInfo(year, month, day)?.let { termInfo ->
                val termText = termInfo.todayTerm ?: termInfo.nextTermName
                upsert(RichCandidate("rt_nl_term", termText, caption = termInfo.nextSolarTermHint, score = base - 3.6, source = "plugin", consumedSyllables = totalSyls))
            }
        }
        matchesAny("time", "sj", "shijian", "uijm") -> {
            val now = Date()
            val base = if (rawKey == "time") 212.0 else 193.5
            val t1 = SimpleDateFormat("HH:mm", Locale.US).format(now)
            val t2 = SimpleDateFormat("HH:mm:ss", Locale.US).format(now)
            val t3 = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(now)
            val epoch = (now.time / 1000L).toString()
            upsert(RichCandidate("rt_t1", t1, caption = CandidateCaption(R.string.service_current_time), score = base, source = "plugin", consumedSyllables = totalSyls))
            upsert(RichCandidate("rt_t2", t2, caption = CandidateCaption(R.string.service_with_seconds), score = base - 1.2, source = "plugin", consumedSyllables = totalSyls))
            upsert(RichCandidate("rt_t3", t3, caption = CandidateCaption(R.string.service_full_time), score = base - 2.4, source = "plugin", consumedSyllables = totalSyls))
            upsert(RichCandidate("rt_t4", epoch, caption = CandidateCaption(R.string.service_unix_timestamp), score = base - 3.6, source = "plugin", consumedSyllables = totalSyls))
        }
        matchesAny("week", "xq", "xingqi", "zhouji") -> {
            val base = if (rawKey == "week") 212.0 else 193.5
            val cal = Calendar.getInstance()
            val names = arrayOf("日", "一", "二", "三", "四", "五", "六")
            val dow = cal.get(Calendar.DAY_OF_WEEK) - 1
            val dName = names.getOrElse(dow) { "一" }
            val enWeek = SimpleDateFormat("EEEE", Locale.US).format(cal.time)
            upsert(RichCandidate("rt_w1", "星期$dName", caption = CandidateCaption(R.string.service_weekday), score = base, source = "plugin", consumedSyllables = totalSyls))
            upsert(RichCandidate("rt_w2", "周$dName", caption = CandidateCaption(R.string.service_weekday), score = base - 1.2, source = "plugin", consumedSyllables = totalSyls))
            upsert(RichCandidate("rt_w3", enWeek, caption = CandidateCaption(R.string.keyboard_english), score = base - 2.4, source = "plugin", consumedSyllables = totalSyls))
        }
        matchesAny("jieqi", "jq") -> {
            val cal = Calendar.getInstance()
            val year = cal.get(Calendar.YEAR)
            val month = cal.get(Calendar.MONTH) + 1
            val day = cal.get(Calendar.DAY_OF_MONTH)
            val base = 194.0
            ChineseCalendarLogic.getSolarTermInfo(year, month, day)?.let { info ->
                if (info.todayTerm != null) {
                    upsert(RichCandidate("rt_jq_now", info.todayTerm, caption = CandidateCaption(R.string.service_today_solar_term), score = base, source = "plugin", consumedSyllables = totalSyls))
                }
                upsert(
                    RichCandidate(
                        id = "rt_jq_next",
                        text = "${info.nextTermName}(${info.nextTermMonth}月${info.nextTermDay}日)",
                        caption = info.nextSolarTermHint,
                        score = base - 1.2,
                        source = "plugin",
                        consumedSyllables = totalSyls
                    )
                )
            }
        }
    }
}

private fun AndroidPhaseZeroLexicon.matchesSingleCharAux(ch: String, aux: String, schemaId: String): Boolean {
    if (aux.isEmpty()) return true
    val codes = bestAuxByChar[ch]?.codesForSchema(schemaId).orEmpty()
    return codes.any { it.startsWith(aux) }
}

private fun AndroidPhaseZeroLexicon.matchesWordAux(word: String, aux: String, schemaId: String): Boolean {
    if (aux.isEmpty()) return true
    val codePoints = ArrayList<String>(word.length)
    var i = 0
    while (i < word.length) {
        val cp = word.codePointAt(i)
        codePoints.add(String(Character.toChars(cp)))
        i += Character.charCount(cp)
    }
    if (codePoints.isEmpty()) return false
    if (codePoints.size == 1) {
        return matchesSingleCharAux(codePoints[0], aux, schemaId)
    }

    val codesPerPos = codePoints.map { ch ->
        bestAuxByChar[ch]?.codesForSchema(schemaId).orEmpty()
    }

    // 1. Full-length ordered subsequence across character aux prefixes (`ruhe[vw -> 如何`)
    if (aux.length >= 2 && aux.length <= codePoints.size) {
        var ptr = 0
        for (p in codePoints.indices) {
            if (ptr >= aux.length) break
            val chAux = aux.substring(ptr, ptr + 1)
            if (codesPerPos[p].any { it.startsWith(chAux) }) {
                ptr++
            }
        }
        if (ptr == aux.length) return true
    }

    // 2. Last-character aux prefix match
    if (codesPerPos.last().any { it.startsWith(aux) }) return true

    // 3. Variant-position single-character aux prefix match
    return codesPerPos.any { codes -> codes.any { it.startsWith(aux) } }
}


private fun AndroidPhaseZeroLexicon.queryBaseWordsRaw(sqlite: SQLiteDatabase, pyClean: String, limit: Int): List<AndroidPhaseZeroLexicon.WordRow> {
    if (pyClean.isEmpty() || limit <= 0) return emptyList()
    val rows = ArrayList<AndroidPhaseZeroLexicon.WordRow>(min(limit, 128))
    if (hasBaseWordsTable) {
        runCatching {
            sqlite.rawQuery(
                "SELECT word, weight, syls FROM base_words WHERE py = ? ORDER BY rank ASC LIMIT ?",
                arrayOf(pyClean, limit.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    val w = c.getString(0) ?: continue
                    val wt = c.getLong(1)
                    val sy = c.getString(2).orEmpty()
                    rows.add(AndroidPhaseZeroLexicon.WordRow(w, wt, sy))
                }
            }
        }
    } else {
        val exactTbl = exactTableName
        if (exactTbl == "exact_entries" || exactTbl == "exact_words") {
            runCatching {
                sqlite.rawQuery(
                    "SELECT word, boost FROM $exactTbl WHERE py = ? ORDER BY boost DESC LIMIT ?",
                    arrayOf(pyClean, limit.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        val w = c.getString(0) ?: continue
                        val b = (c.getDouble(1) * 1000.0).toLong().coerceAtLeast(1L)
                        rows.add(AndroidPhaseZeroLexicon.WordRow(w, b, ""))
                    }
                }
            }
        }
    }
    return rows
}

private fun AndroidPhaseZeroLexicon.lookupCompletionChars(prefix: String): List<SingleCharEntry> =
    ShuangpinDecoder.syllableCompletions(prefix)
        .flatMap { lookupSingleCharPool(it).take(32) }
        .sortedByDescending { it.weight }
        .distinctBy { it.ch }

private fun AndroidPhaseZeroLexicon.queryBaseWordsWithTrailingPrefix(
    sqlite: SQLiteDatabase,
    prefixSyllables: List<String>,
    lastSyl: String,
    schemaId: String,
    limit: Int,
    requireLongerTail: Boolean = false
): List<AndroidPhaseZeroLexicon.WordRow> {
    if (prefixSyllables.isEmpty() || lastSyl.isEmpty() || limit <= 0) return emptyList()
    val isShuangpin = ShuangpinDecoder.getSchema(schemaId).type == SchemaType.SHUANGPIN
    val skipRetroflexRange = isShuangpin && (lastSyl == "z" || lastSyl == "c" || lastSyl == "s")
    val prefixKey = prefixSyllables.joinToString("") + lastSyl
    val upperBound = prefixKey + "\uffff"
    val maxPyLen = prefixKey.length + 5
    val expectedSylCount = prefixSyllables.size + 1
    val rows = ArrayList<AndroidPhaseZeroLexicon.WordRow>(limit)
    val seenWords = HashSet<String>()

    if (hasBaseWordsTable) {
        runCatching {
            val sql: String
            val args: Array<String>
            if (skipRetroflexRange) {
                sql = """
                    SELECT word, weight, syls
                    FROM base_words
                    WHERE py >= ? AND py < ?
                      AND (py < ? OR py >= ?)
                      AND length(py) <= CAST(? AS INTEGER)
                      AND rank < 16
                    ORDER BY weight DESC
                    LIMIT 96
                """.trimIndent()
                args = arrayOf(
                    prefixKey,
                    upperBound,
                    "${prefixKey}h",
                    "${prefixKey}i",
                    maxPyLen.toString()
                )
            } else {
                sql = """
                    SELECT word, weight, syls
                    FROM base_words
                    WHERE py >= ? AND py < ?
                      AND length(py) <= CAST(? AS INTEGER)
                      AND rank < 16
                    ORDER BY weight DESC
                    LIMIT 96
                """.trimIndent()
                args = arrayOf(prefixKey, upperBound, maxPyLen.toString())
            }

            sqlite.rawQuery(sql, args).use { c ->
                while (c.moveToNext()) {
                    val w = c.getString(0) ?: continue
                    if (w in seenWords) continue
                    val wt = c.getLong(1)
                    val sy = c.getString(2).orEmpty()
                    if (sy.isEmpty()) continue
                    val parts = sy.split(' ')
                    if (parts.size != expectedSylCount) continue
                    var prefixOk = true
                    for (k in prefixSyllables.indices) {
                        if (parts[k] != prefixSyllables[k]) {
                            prefixOk = false
                            break
                        }
                    }
                    if (!prefixOk) continue
                    val tailSyl = parts.last()
                    if (!tailSyl.startsWith(lastSyl)) continue
                    if (requireLongerTail && tailSyl == lastSyl) continue
                    if (skipRetroflexRange && tailSyl.startsWith("${lastSyl}h")) {
                        continue
                    }
                    seenWords.add(w)
                    rows.add(AndroidPhaseZeroLexicon.WordRow(w, wt, sy))
                    if (rows.size >= limit) break
                }
            }
        }
    } else {
        val exactTbl = exactTableName
        if (exactTbl == "exact_entries" || exactTbl == "exact_words") {
            runCatching {
                val sql: String
                val args: Array<String>
                if (skipRetroflexRange) {
                    sql = """
                        SELECT word, boost FROM (
                            SELECT word, boost FROM $exactTbl
                            WHERE py >= ? AND py < ?
                              AND (py < ? OR py >= ?)
                              AND length(py) <= CAST(? AS INTEGER)
                            LIMIT 96
                        ) ORDER BY boost DESC LIMIT 36
                    """.trimIndent()
                    args = arrayOf(
                        prefixKey,
                        upperBound,
                        "${prefixKey}h",
                        "${prefixKey}i",
                        maxPyLen.toString()
                    )
                } else {
                    sql = """
                        SELECT word, boost FROM (
                            SELECT word, boost FROM $exactTbl
                            WHERE py >= ? AND py < ?
                              AND length(py) <= CAST(? AS INTEGER)
                            LIMIT 96
                        ) ORDER BY boost DESC LIMIT 36
                    """.trimIndent()
                    args = arrayOf(prefixKey, upperBound, maxPyLen.toString())
                }
                sqlite.rawQuery(sql, args).use { c ->
                    while (c.moveToNext()) {
                        val w = c.getString(0) ?: continue
                        if (w.codePointCount(0, w.length) != expectedSylCount) continue
                        if (seenWords.add(w)) {
                            val b = (c.getDouble(1) * 1000.0).toLong().coerceAtLeast(1L)
                            rows.add(AndroidPhaseZeroLexicon.WordRow(w, b, ""))
                            if (rows.size >= limit) break
                        }
                    }
                }
            }
        }
    }
    return rows
}

private fun AndroidPhaseZeroLexicon.buildSubSpanAposKey(
    syllables: List<String>,
    spans: List<SyllableSpan>,
    start: Int,
    endExclusive: Int
): String {
    val sb = StringBuilder()
    for (k in start until endExclusive) {
        sb.append(syllables[k])
        if (k + 1 < endExclusive &&
            k + 1 < spans.size &&
            spans[k].rawEnd < spans[k + 1].rawStart
        ) {
            sb.append('\'')
        }
    }
    return sb.toString()
}

private fun AndroidPhaseZeroLexicon.getCachedSpanWords(
    sqlite: SQLiteDatabase,
    subSyls: List<String>,
    subAposKey: String,
    isShuangpin: Boolean
): List<AndroidPhaseZeroLexicon.WordRow> {
    val cacheKey = if (isShuangpin) {
        "sp:${subSyls.joinToString("'")}"
    } else {
        "qp:$subAposKey"
    }
    synchronized(spanCache) {
        spanCache[cacheKey]?.let { return it }
    }

    val pyKey = subSyls.joinToString("")
    val expectedSylStr = subSyls.joinToString(" ")
    val rawHits = queryBaseWordsRaw(sqlite, pyKey, 24)
    val filtered = ArrayList<AndroidPhaseZeroLexicon.WordRow>(min(12, rawHits.size))
    for (hit in rawHits) {
        if (hit.syls.isNotEmpty()) {
            if (isShuangpin) {
                if (hit.syls != expectedSylStr) continue
            } else if (!checkApostropheBoundaries(hit.syls, subAposKey)) {
                continue
            }
        }
        filtered.add(hit)
        if (filtered.size >= 12) break
    }

    synchronized(spanCache) {
        spanCache[cacheKey] = filtered
    }
    return filtered
}

private data class DagPath(
    val text: String,
    val score: Double,
    val literalCount: Int = 0,
    val lastMatchedEnd: Int = 0
)

private val dagPathOrder = compareBy<DagPath> { it.literalCount }.thenByDescending { it.score }

private fun AndroidPhaseZeroLexicon.lookupBootstrapSpan(syllables: List<String>): List<AndroidPhaseZeroLexicon.WordRow> {
    if (syllables.any { it !in ShuangpinDecoder.validSyllables }) return emptyList()
    val key = syllables.joinToString("")
    val reading = syllables.joinToString(" ")
    val glide = bootstrapDagWords[key].orEmpty().map { (word, _, weight) ->
        AndroidPhaseZeroLexicon.WordRow(word, weight, reading)
    }
    val direct = bootstrapDict[key].orEmpty().map { (word, _) ->
        AndroidPhaseZeroLexicon.WordRow(word, 100_000L, reading)
    }
    return (glide + direct).filter { it.word.codePointCount(0, it.word.length) == syllables.size }
        .distinctBy { it.word }
}

private fun AndroidPhaseZeroLexicon.composeSentencesDag(
    sqlite: SQLiteDatabase?,
    expanded: ExpandedInput,
    rawInput: String,
    schemaId: String = "microsoft",
    aux: String = "",
    topK: Int = 4,
    userSpanLookup: ((String, Int) -> List<Pair<String, Long>>)? = null,
    fuzzyConfig: FuzzyPinyinConfig = FuzzyPinyinConfig.DEFAULT,
    hasIncompleteQuanpinTail: Boolean
): List<DagPath> {
    val syllables = expanded.syllables
    val spans = expanded.spans
    val n = syllables.size
    if (n < 2) return emptyList()

    val isShuangpin = ShuangpinDecoder.getSchema(schemaId).type == SchemaType.SHUANGPIN
    val tailIncomplete = syllables.last() in AndroidPhaseZeroLexicon.INCOMPLETE_INITIALS

    val dp = Array<List<DagPath>>(n + 1) { emptyList() }
    dp[0] = listOf(DagPath("", 0.0))

    for (j in 1..n) {
        val maxSpan = min(6, j)
        val nextByText = LinkedHashMap<String, DagPath>(topK * 4)

        fun add(path: DagPath) {
            val existing = nextByText[path.text]
            if (existing == null || dagPathOrder.compare(path, existing) < 0) {
                nextByText[path.text] = path
            }
        }

        if (aux.isEmpty() && dp[j - 1].isNotEmpty()) {
            val span = spans.getOrNull(j - 1)
            val literal = if (span != null && span.rawStart in 0 until span.rawEnd && span.rawEnd <= rawInput.length) {
                rawInput.substring(span.rawStart, span.rawEnd)
            } else {
                syllables[j - 1]
            }
            for (prev in dp[j - 1]) {
                add(prev.copy(text = prev.text + literal, literalCount = prev.literalCount + 1))
            }
        }

        for (span in 1..maxSpan) {
            val i = j - span
            val prevBeam = dp[i]
            if (prevBeam.isEmpty()) continue

            if (span == 1) {
                val syl = syllables[i]
                val completeTailChar = j == n && (hasIncompleteQuanpinTail ||
                    (isShuangpin && tailIncomplete && syl in ShuangpinDecoder.validSyllables))
                val rawPool = if (completeTailChar) lookupCompletionChars(syl).ifEmpty { lookupSingleCharPool(syl) }
                    else lookupSingleCharPool(syl)
                val pool = rawPool.ifEmpty { bootstrapDagCharacters[syl].orEmpty() }
                if (pool.isEmpty()) continue

                val selectedChars = if (aux.isEmpty()) {
                    pool.take(if (i == 0) topK else 2)
                } else {
                    val matched = ArrayList<SingleCharEntry>(topK)
                    val fallback = ArrayList<SingleCharEntry>(2)
                    for (entry in pool) {
                        val codes = entry.codesForSchema(schemaId)
                        val ok = codes.any { it.startsWith(aux) } ||
                            (aux.length >= 2 && codes.any { it.startsWith(aux.substring(0, 1)) })
                        if (ok) {
                            matched.add(entry)
                            if (matched.size >= topK) break
                        } else if (fallback.size < 2) {
                            fallback.add(entry)
                        }
                    }
                    (matched + fallback).take(topK)
                }

                selectedChars.forEachIndexed { cIdx, entry ->
                    val lw = min(7.2, log10(max(1.0, entry.weight)))
                    var edgeScore = 2.35 + lw * 0.62 - AndroidPhaseZeroLexicon.DAG_STEP_PENALTY - cIdx * 0.35
                    if (aux.isNotEmpty() && matchesSingleCharAux(entry.ch, aux, schemaId)) {
                        edgeScore += 2.2
                    }
                    for (prev in prevBeam) {
                        add(prev.copy(text = prev.text + entry.ch, score = prev.score + edgeScore, lastMatchedEnd = j))
                    }
                }
            } else {
                val subSyls = syllables.subList(i, j)
                val subAposKey = if (isShuangpin) "" else buildSubSpanAposKey(syllables, spans, i, j)
                var spanHits = (sqlite?.let { getCachedSpanWords(it, subSyls, subAposKey, isShuangpin) } ?: emptyList()).ifEmpty {
                    lookupBootstrapSpan(subSyls)
                }
                val userHits = if (userSpanLookup != null && (j < n || !tailIncomplete)) {
                    userSpanLookup.invoke(subSyls.joinToString(""), span)
                } else {
                    emptyList()
                }
                var isTrailingLookahead = false
                var isJianpinEdge = false

                // Jianpin (简拼) sub-span lookup in Quanpin (`zg` -> `中国`, `bj` -> `北京`, mixed `woxihuanzg`)
                if (spanHits.isEmpty() &&
                    !isShuangpin &&
                    span in 2..4 &&
                    subSyls.all { it in AndroidPhaseZeroLexicon.INCOMPLETE_INITIALS || it in AndroidPhaseZeroLexicon.JIANPIN_ZERO_INITIALS } &&
                    subSyls.any { it in AndroidPhaseZeroLexicon.INCOMPLETE_INITIALS }
                ) {
                    val jpHits = lookupJianpin(subSyls.joinToString(""))
                    if (jpHits.isNotEmpty()) {
                        spanHits = jpHits.take(topK).map { (w, wt) -> AndroidPhaseZeroLexicon.WordRow(w, wt.toLong().coerceAtLeast(1L), "") }
                        isJianpinEdge = true
                    }
                }

                // Odd-initial trailing lookahead on the final span (`viyuruh -> 至于如何`), capped to span 2..3
                if (sqlite != null && spanHits.isEmpty() && userHits.isEmpty() && j == n &&
                    (tailIncomplete || hasIncompleteQuanpinTail) && span in 2..3
                ) {
                    spanHits = queryBaseWordsWithTrailingPrefix(
                        sqlite = sqlite,
                        prefixSyllables = subSyls.dropLast(1),
                        lastSyl = subSyls.last(),
                        schemaId = schemaId,
                        limit = topK
                    )
                    isTrailingLookahead = true
                }

                // Fuzzy Pinyin DAG edges (when enabled, always emit fuzzy edges on 2..3-syllable
                // sub-spans even when exact hits exist, e.g. `woxihuanzishi` -> `我喜欢知识`,
                // while keeping fuzzy edge quality cleanly below exact spans so exact stays #1).
                val fuzzySpanHits = if (sqlite != null && fuzzyConfig.enabled && !isJianpinEdge && !isTrailingLookahead && span in 2..3) {
                    val fVars = FuzzyPinyinConfig.expandFuzzyPinyinVariants(subSyls, fuzzyConfig, maxVariants = 2)
                    val collected = ArrayList<AndroidPhaseZeroLexicon.WordRow>(4)
                    for (fv in fVars) {
                        val fApos = fv.joinToString("'")
                        val fHits = getCachedSpanWords(sqlite, fv, fApos, true)
                        for (fh in fHits.take(3)) {
                            collected.add(fh)
                        }
                    }
                    collected
                } else {
                    emptyList()
                }

                if (spanHits.isEmpty() && userHits.isEmpty() && fuzzySpanHits.isEmpty()) continue

                val mergedEdges = LinkedHashMap<String, Triple<String, Double, Boolean>>()
                for ((uWord, uHits) in userHits) {
                    val lenBonus = if (span >= 3) (span - 2) * 0.90 else 0.0
                    val auxMatch = aux.isNotEmpty() && matchesWordAux(uWord, aux, schemaId)
                    val quality = 7.45 + min(1.8, log10((uHits + 1L).toDouble()) * 0.65) + lenBonus
                    mergedEdges[uWord] = Triple(uWord, quality, auxMatch)
                }
                for (hit in spanHits) {
                    if (mergedEdges.containsKey(hit.word)) continue
                    val logW = log10(max(1.0, hit.weight.toDouble()))
                    val lenBonus = if (span >= 3) (span - 2) * 0.85 else 0.0
                    val advPenalty = if (span >= 5 && j < n && hit.word.endsWith("地")) -0.95 else 0.0
                    val trailPenalty = if (isTrailingLookahead) -0.15 else 0.0
                    val jpPenalty = if (isJianpinEdge) -0.45 else 0.0
                    val auxMatch = aux.isNotEmpty() && matchesWordAux(hit.word, aux, schemaId)
                    val quality = 2.75 + logW * 0.65 + lenBonus + advPenalty + trailPenalty + jpPenalty
                    mergedEdges[hit.word] = Triple(hit.word, quality, auxMatch)
                }
                for (fHit in fuzzySpanHits) {
                    if (mergedEdges.containsKey(fHit.word)) continue
                    val logW = log10(max(1.0, fHit.weight.toDouble()))
                    val lenBonus = if (span >= 3) (span - 2) * 0.70 else 0.0
                    val auxMatch = aux.isNotEmpty() && matchesWordAux(fHit.word, aux, schemaId)
                    val quality = 1.65 + logW * 0.58 + lenBonus
                    mergedEdges[fHit.word] = Triple(fHit.word, quality, auxMatch)
                }
                val scoredEdges = mergedEdges.values.toList()

                val orderedEdges = if (aux.isEmpty()) {
                    scoredEdges
                        .sortedByDescending { (_, q, _) -> q }
                        .take(topK)
                } else {
                    scoredEdges
                        .sortedByDescending { (_, q, auxMatch) -> q + if (auxMatch) 2.5 else 0.0 }
                        .take(topK)
                }

                orderedEdges.forEachIndexed { wIdx, (word, quality, auxMatch) ->
                    val auxBonus = if (auxMatch) 2.4 else 0.0
                    val edgeScore = span * quality + auxBonus - AndroidPhaseZeroLexicon.DAG_STEP_PENALTY - wIdx * 0.05
                    for (prev in prevBeam) {
                        add(prev.copy(text = prev.text + word, score = prev.score + edgeScore, lastMatchedEnd = j))
                    }
                }
            }
        }

        if (nextByText.isNotEmpty()) {
            dp[j] = nextByText.values
                .sortedWith(dagPathOrder)
                .take(topK)
        }
    }

    return dp[n]
}
