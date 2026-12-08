package dev.nexime.ime

import android.database.sqlite.SQLiteDatabase
import java.util.Locale
import kotlin.math.log10
import kotlin.math.min

internal fun WubiAndEnglishEngine.getOrBuildEnglishAutocorrectIndex(bDb: SQLiteDatabase?): EnglishAutocorrectIndex {
    if (bDb == null || !hasEnWords) return WubiAndEnglishEngine.FALLBACK_EN_AUTOCORRECT_INDEX
    val key = "${baseSqliteFile.absolutePath}:${baseSqliteFile.length()}:${baseSqliteFile.lastModified()}"
    synchronized(WubiAndEnglishEngine.enAutocorrectCacheLock) {
        if (WubiAndEnglishEngine.cachedEnAutocorrectKey == key && WubiAndEnglishEngine.cachedEnAutocorrectIndex != null) {
            return WubiAndEnglishEngine.cachedEnAutocorrectIndex!!
        }
    }
    val built = buildWubiEnglishAutocorrectIndex(bDb)
    synchronized(WubiAndEnglishEngine.enAutocorrectCacheLock) {
        WubiAndEnglishEngine.cachedEnAutocorrectKey = key
        WubiAndEnglishEngine.cachedEnAutocorrectIndex = built
    }
    return built
}

internal fun WubiAndEnglishEngine.getActiveEnglishAutocorrectIndex(): EnglishAutocorrectIndex {
    if (isOnMainThread()) {
        val expectedKey = if (baseOpenedLength > 0L) {
            "${baseSqliteFile.absolutePath}:$baseOpenedLength:$baseOpenedMtime"
        } else {
            null
        }
        val cached = synchronized(WubiAndEnglishEngine.enAutocorrectCacheLock) {
            val idx = WubiAndEnglishEngine.cachedEnAutocorrectIndex
            if (idx != null && (expectedKey == null || WubiAndEnglishEngine.cachedEnAutocorrectKey == expectedKey)) {
                idx
            } else {
                null
            }
        }
        if (cached != null) return cached

        // Never block the Main UI thread; schedule one background build and return instant fallback
        if (!closed && WubiAndEnglishEngine.enAutocorrectBuildScheduled.compareAndSet(false, true)) {
            val scheduled = runCatching {
                ioExecutor.execute {
                    try {
                        if (!closed) {
                            withDbs(needBase = true, needUser = false) { bDb, _ ->
                                if (bDb != null && hasEnWords) {
                                    getOrBuildEnglishAutocorrectIndex(bDb)
                                }
                            }
                        }
                    } finally {
                        WubiAndEnglishEngine.enAutocorrectBuildScheduled.set(false)
                    }
                }
                true
            }.getOrDefault(false)
            if (!scheduled) {
                WubiAndEnglishEngine.enAutocorrectBuildScheduled.set(false)
            }
        }
        return WubiAndEnglishEngine.FALLBACK_EN_AUTOCORRECT_INDEX
    }

    // Background thread (`lexiconQueryDispatcher`, `ioExecutor`, unit/benchmark runners):
    // build/reuse the full 115k English SymSpell + Skeleton index synchronously without race!
    if (!baseSqliteFile.exists() || !baseSqliteFile.isFile || baseSqliteFile.length() <= 0L) {
        return WubiAndEnglishEngine.FALLBACK_EN_AUTOCORRECT_INDEX
    }
    val currentKey = "${baseSqliteFile.absolutePath}:${baseSqliteFile.length()}:${baseSqliteFile.lastModified()}"
    synchronized(WubiAndEnglishEngine.enAutocorrectCacheLock) {
        if (WubiAndEnglishEngine.cachedEnAutocorrectKey == currentKey && WubiAndEnglishEngine.cachedEnAutocorrectIndex != null) {
            return WubiAndEnglishEngine.cachedEnAutocorrectIndex!!
        }
    }
    return withDbs(needBase = true, needUser = false) { bDb, _ ->
        if (bDb != null && hasEnWords) {
            getOrBuildEnglishAutocorrectIndex(bDb)
        } else {
            WubiAndEnglishEngine.FALLBACK_EN_AUTOCORRECT_INDEX
        }
    }
}

private fun WubiAndEnglishEngine.isSimpleTitleCase(word: String): Boolean =
    word.length >= 2 && word[0].isUpperCase() && word.drop(1).all { !it.isUpperCase() }

private fun WubiAndEnglishEngine.isTitleOrSingleUpperNotI(word: String): Boolean =
    (word.length == 1 && word[0] in 'A'..'Z' && word != "I") || isSimpleTitleCase(word)

internal fun WubiAndEnglishEngine.hasInternalUpperOrAcronym(word: String): Boolean =
    (word.length >= 2 && word.all { !it.isLetter() || it.isUpperCase() } && word.any { it.isUpperCase() }) ||
        (word.length >= 2 && word.drop(1).any { it.isUpperCase() })

fun WubiAndEnglishEngine.isStandardLowercaseEnglishWord(lower: String): Boolean {
    val clean = lower.trim().lowercase(Locale.ROOT)
    if (clean.isEmpty()) return false
    if (clean == "a" || EnglishAutocorrectEngine.isStandardLowercaseContraction(clean)) {
        return true
    }
    val acIndex = getActiveEnglishAutocorrectIndex()
    return acIndex.isExactValidWord(clean) &&
        acIndex.canonicalForExact(clean)?.let { it == clean } != false
}

/**
 * Inline Mixed CN+EN candidate lookup for pure ASCII inputs (`len >= 2`) during Chinese mode,
 * returning exact/canonical English words (`app`, `wifi`, `iPhone`, `ok`, `git`, `pdf`, `api`, `hello`, etc.).
 */
fun WubiAndEnglishEngine.queryMixedEnglishCandidates(
    rawInput: String,
    userWords: Set<String> = emptySet(),
    limit: Int = 3,
    learnedEnglishWords: Map<String, Pair<String, Int>> = emptyMap()
): List<RichCandidate> {
    if (closed || limit <= 0) return emptyList()
    val trimmed = rawInput.trim()
    if (trimmed.length < 2 || trimmed.length > 24) return emptyList()
    for (ch in trimmed) {
        if (ch !in 'a'..'z' && ch !in 'A'..'Z') return emptyList()
    }

    val lower = trimmed.lowercase(Locale.ROOT)
    val isValidSinglePinyin = lower in ShuangpinDecoder.validSyllables
    val hasUppercase = trimmed.any { it.isUpperCase() }
    val baseScore = when {
        hasUppercase -> 248.0
        !isValidSinglePinyin -> 176.0
        else -> 158.0
    }

    val out = LinkedHashMap<String, RichCandidate>(limit * 2)
    fun upsertMixed(word: String, score: Double, idx: Int) {
        val key = word.lowercase(Locale.ROOT)
        val prev = out[key]
        if (prev == null || score > prev.score) {
            out[key] = RichCandidate(
                id = "mix_en_${idx}_$word",
                text = word,
                score = score,
                source = "mixed_en",
                consumedSyllables = 1
            )
        }
    }

    var rankIdx = 0
    // 1a. Learned personal English words with canonical casing preservation (`NexIME`, `Dragonren`, ...)
    learnedEnglishWords[lower]?.let { (canonicalWord, freq) ->
        val trimmedCanonical = canonicalWord.trim()
        if (trimmedCanonical.isNotEmpty()) {
            val display = when {
                hasUppercase -> trimmed
                isTitleOrSingleUpperNotI(trimmedCanonical) && isStandardLowercaseEnglishWord(lower) -> lower
                else -> trimmedCanonical
            }
            val freqBoost = min(6.0, log10(freq.coerceAtLeast(1).toDouble() + 1.0) * 2.5)
            upsertMixed(display, baseScore + 4.5 + freqBoost, rankIdx++)
        }
    }

    // 1b. Legacy userWords exact match (backwards compatibility)
    for (uw in userWords) {
        if (uw.equals(lower, ignoreCase = true)) {
            val display = if (hasUppercase) trimmed else uw
            upsertMixed(display, baseScore + 4.0, rankIdx++)
            break
        }
    }

    // 2. Curated canonical mixed CN+EN vocabulary (`app`, `WiFi`, `iPhone`, `OK`, `git`, `PDF`, `API`, `hello`, ...)
    WUBI_MIXED_CANONICAL_EN_WORDS[lower]?.let { canonical ->
        val display = if (hasUppercase) trimmed else canonical
        upsertMixed(display, baseScore + 2.0, rankIdx++)
    }

    // 3. Exact match in external_words / en_words / fallback English dictionary
    withDbs(needBase = true, needUser = true) { bDb, uDb ->
        if (uDb != null && hasExternalWords && out.size < limit) {
            runCatching {
                uDb.rawQuery(
                    "SELECT word FROM external_words WHERE kind = 'en' AND code = ? ORDER BY weight DESC LIMIT 3",
                    arrayOf(lower)
                ).use { c ->
                    while (c.moveToNext()) {
                        val w = c.getString(0) ?: continue
                        if (w.isNotEmpty()) {
                            val display = if (hasUppercase) trimmed else w
                            upsertMixed(display, baseScore + 1.5 - rankIdx * 0.5, rankIdx++)
                        }
                    }
                }
            }
        }
        if (bDb != null && hasEnWords && out.size < limit) {
            runCatching {
                bDb.rawQuery(
                    "SELECT word, weight FROM en_words WHERE code = ? ORDER BY weight DESC LIMIT 4",
                    arrayOf(lower)
                ).use { c ->
                    while (c.moveToNext()) {
                        val w = c.getString(0) ?: continue
                        val wt = c.getLong(1)
                        if (w.isNotEmpty() && (wt >= 15_000L || !isValidSinglePinyin || hasUppercase)) {
                            val display = if (hasUppercase) trimmed else w
                            upsertMixed(display, baseScore - rankIdx * 0.6, rankIdx++)
                        }
                    }
                }
            }
        } else if (out.size < limit) {
            val fb = WUBI_FALLBACK_ENGLISH_WORDS.firstOrNull { it.first.equals(lower, ignoreCase = true) }
            if (fb != null) {
                val display = if (hasUppercase) trimmed else fb.first
                upsertMixed(display, baseScore - rankIdx * 0.6, rankIdx++)
            }
        }
    }

    // 4. Always preserve explicitly capitalized mixed input (`useState`, `iPhone`, `GitHub`, `MySQL`, `iOS`, `NexIME`, `GPU`) at >= 248.0
    if (hasUppercase) {
        upsertMixed(trimmed, baseScore, rankIdx)
    }

    return out.values.sortedByDescending { it.score }.take(limit)
}

fun WubiAndEnglishEngine.queryEnglish(
    rawPrefix: String,
    prevWord: String = "",
    limit: Int = 48,
    typoTolerant: Boolean = true,
    suppressAutocorrect: Boolean = false,
    userWords: Set<String> = emptySet(),
    userBigramLookup: ((String) -> List<Pair<String, Int>>)? = null,
    learnedEnglishWords: Map<String, Pair<String, Int>> = emptyMap()
): List<RichCandidate> {
    if (closed || limit <= 0) return emptyList()
    val trimmed = rawPrefix.trim()

    // Case 1: Next-word bigram association right after Space (`rawPrefix.isEmpty()`)
    if (trimmed.isEmpty()) {
        return predictNextEnglishWords(
            prevWord = prevWord,
            limit = limit,
            userBigramLookup = userBigramLookup
        )
    }

    // Case 2: Word autocomplete + QWERTY-weighted SymSpell autocorrect + contraction fix + casing
    val lowerPrefix = trimmed.lowercase(Locale.ROOT)
    val apostropheCount = lowerPrefix.count { it == '\'' }
    val hasApostrophe = apostropheCount > 0
    val alphaOnlyPrefix = lowerPrefix.filter { it in 'a'..'z' }
    val queryPrefix = alphaOnlyPrefix.ifEmpty { lowerPrefix }
    val learnedExact = learnedEnglishWords[lowerPrefix]
    val isProtectedLearnedWord = learnedExact != null && learnedExact.second >= 2
    val isProtectedUserWord = isProtectedLearnedWord || (userWords.isNotEmpty() && (
        lowerPrefix in userWords ||
            trimmed in userWords ||
            userWords.any { it.equals(lowerPrefix, ignoreCase = true) }
        ))
    val isMixedCamelCase = trimmed.drop(1).any { it.isUpperCase() } && trimmed.any { it.isLowerCase() }
    val isAllCapsDeliberate = trimmed.length >= 2 &&
        trimmed.all { it.isUpperCase() } &&
        lowerPrefix !in EnglishAutocorrectEngine.CURATED_TYPOS
    val hasDeliberateCase = isMixedCamelCase || isAllCapsDeliberate
    val autocorrectAllowed = typoTolerant && !suppressAutocorrect && !isProtectedUserWord

    val outByDedupKey = LinkedHashMap<String, RichCandidate>()

    fun upsertCaseInsensitive(cand: RichCandidate, allowExactCaseVariantKey: String? = null) {
        val key = allowExactCaseVariantKey ?: cand.text.lowercase(Locale.ROOT)
        val prev = outByDedupKey[key]
        if (prev == null || cand.score > prev.score) {
            outByDedupKey[key] = cand
        }
    }

    val contractionFixed = when {
        apostropheCount == 0 -> WUBI_AUTO_CONTRACTION_FIXES[lowerPrefix]
        apostropheCount == 1 -> WUBI_EXPLICIT_APOSTROPHE_CONTRACTIONS[lowerPrefix]
            ?: WUBI_AUTO_CONTRACTION_FIXES[alphaOnlyPrefix]?.takeIf {
                it.equals(lowerPrefix, ignoreCase = true) ||
                    it.replace("'", "").equals(alphaOnlyPrefix, ignoreCase = true) && lowerPrefix.endsWith('\'').not()
            }
        else -> null
    }

    val ambiguousContraction = if (apostropheCount == 0 && contractionFixed == null) {
        WUBI_AMBIGUOUS_CONTRACTION_SUGGESTIONS[lowerPrefix]
    } else {
        null
    }

    if (contractionFixed != null) {
        val casedContraction = applyCase(contractionFixed, trimmed)
        val promoteContraction = (autocorrectAllowed && !hasDeliberateCase) || hasApostrophe
        if (promoteContraction) {
            upsertCaseInsensitive(
                RichCandidate(
                    id = "en_contraction_$casedContraction",
                    text = casedContraction,
                    score = 236.0,
                    source = "en_contraction"
                )
            )
            if (casedContraction != trimmed) {
                val rawDedupKey = if (casedContraction.equals(trimmed, ignoreCase = true)) {
                    "__raw_literal__:$trimmed"
                } else {
                    null
                }
                upsertCaseInsensitive(
                    RichCandidate(
                        id = "en_raw_$trimmed",
                        text = trimmed,
                        score = 233.5,
                        source = "en_raw"
                    ),
                    allowExactCaseVariantKey = rawDedupKey
                )
            }
        } else {
            // Autocorrect disabled or undone via Backspace: keep literal raw input #1
            upsertCaseInsensitive(
                RichCandidate(
                    id = "en_raw_$trimmed",
                    text = trimmed,
                    score = 236.0,
                    source = "en_raw"
                )
            )
            if (casedContraction != trimmed) {
                val altDedupKey = if (casedContraction.equals(trimmed, ignoreCase = true)) {
                    "__contraction_alt__:$casedContraction"
                } else {
                    null
                }
                upsertCaseInsensitive(
                    RichCandidate(
                        id = "en_contraction_$casedContraction",
                        text = casedContraction,
                        score = 228.0,
                        source = "en_contraction"
                    ),
                    allowExactCaseVariantKey = altDedupKey
                )
            }
        }
    } else if (ambiguousContraction != null) {
        // Ambiguous valid English word (`ill`, `id`, `were`, `well`, `hell`, `shell`, `wed`, `shed`, `its`):
        // NEVER auto-replace the valid word; keep it #1 and offer the contraction at #2 (`en_contraction_alt`).
        upsertCaseInsensitive(
            RichCandidate(
                id = "en_raw_$trimmed",
                text = trimmed,
                score = 236.0,
                source = "en_raw"
            )
        )
        val casedAlt = applyCase(ambiguousContraction, trimmed)
        upsertCaseInsensitive(
            RichCandidate(
                id = "en_contraction_alt_$casedAlt",
                text = casedAlt,
                score = 234.0,
                source = "en_contraction_alt"
            )
        )
    } else {
        upsertCaseInsensitive(
            RichCandidate(
                id = "en_raw_$trimmed",
                text = trimmed,
                score = if (suppressAutocorrect || isProtectedUserWord || hasDeliberateCase) 237.0 else 230.0,
                source = "en_raw"
            )
        )
    }

    // Dynamic English utility tools (`date`, `time`, `week`) offered cleanly beside exact word
    if (!hasApostrophe && (lowerPrefix == "date" || lowerPrefix == "time" || lowerPrefix == "week")) {
        for (toolCand in AndroidPhaseZeroLexicon.queryEnglishUtilityTools(lowerPrefix)) {
            upsertCaseInsensitive(toolCand)
        }
    }

    // Prefix-match contractions (`I'` -> `I'm`, `I'll`, `I've`, `I'd`; `don'` -> `don't`; `doesn` -> `doesn't`)
    if (hasApostrophe) {
        var cIdx = 0
        for (contraction in WUBI_ORDERED_APOSTROPHE_CANDIDATES) {
            val lowerCand = contraction.lowercase(Locale.ROOT)
            if (lowerCand != lowerPrefix && lowerCand.startsWith(lowerPrefix)) {
                val cased = applyCase(contraction, trimmed)
                upsertCaseInsensitive(
                    RichCandidate(
                        id = "en_apos_pref_${cIdx}_$cased",
                        text = cased,
                        score = 234.5 - cIdx * 0.5,
                        source = "en_contraction"
                    )
                )
                cIdx++
            }
        }
    } else if (alphaOnlyPrefix.length >= 2) {
        var cIdx = 0
        for ((alphaKey, contraction) in WUBI_AUTO_CONTRACTION_FIXES) {
            if (alphaKey.length > alphaOnlyPrefix.length && alphaKey.startsWith(alphaOnlyPrefix)) {
                val cased = applyCase(contraction, trimmed)
                val lenDelta = (alphaKey.length - alphaOnlyPrefix.length).coerceAtLeast(0)
                upsertCaseInsensitive(
                    RichCandidate(
                        id = "en_c_pref_${cIdx}_$cased",
                        text = cased,
                        score = 226.0 - lenDelta * 0.8 - cIdx * 0.2,
                        source = "en_contraction"
                    )
                )
                cIdx++
            }
        }
    }

    // Learned personal English dictionary exact & prefix matches (`source = "en_user_dict"`)
    // boosted by personal frequency and preserving canonical casing (`NexIME`, `Dragonren`, etc.)
    // without allowing sentence-start auto-capitalized standard dictionary words (`The`, `A`,
    // `Don't`, `It's`) to overwrite lowercase mid-sentence typing (`the`, `a`, `don't`, `it's`) at #1.
    val isStandardLowerDictWord = isStandardLowercaseEnglishWord(lowerPrefix)
    val typedIsAllLower = trimmed == lowerPrefix

    if (learnedEnglishWords.isNotEmpty() && queryPrefix.isNotEmpty()) {
        val matchedLearned = ArrayList<Triple<String, Int, Boolean>>(16)
        for ((lowerKey, wordAndFreq) in learnedEnglishWords) {
            val canonicalWord = wordAndFreq.first.trim()
            if (canonicalWord.isEmpty()) continue
            val freq = wordAndFreq.second.coerceAtLeast(1)
            val normKey = lowerKey.lowercase(Locale.ROOT)
            val matchesExact = normKey == lowerPrefix || canonicalWord.equals(trimmed, ignoreCase = true)
            val matchesPrefix = if (matchesExact) {
                false
            } else if (hasApostrophe) {
                normKey.startsWith(lowerPrefix) || canonicalWord.lowercase(Locale.ROOT).startsWith(lowerPrefix)
            } else {
                normKey.startsWith(queryPrefix) ||
                    canonicalWord.lowercase(Locale.ROOT).filter { it in 'a'..'z' }.startsWith(queryPrefix)
            }
            if (matchesExact || matchesPrefix) {
                matchedLearned.add(Triple(canonicalWord, freq, matchesExact))
            }
        }
        if (matchedLearned.isNotEmpty()) {
            matchedLearned.sortWith(
                compareByDescending<Triple<String, Int, Boolean>> { it.third }
                    .thenByDescending { it.second }
                    .thenBy { it.first.length }
            )
            var uIdx = 0
            for ((canonicalWord, freq, isExact) in matchedLearned.take(24)) {
                val freqBoost = min(9.0, log10(freq.toDouble() + 1.0) * 4.0)
                if (isExact) {
                    val isTitleOnly = isTitleOrSingleUpperNotI(canonicalWord)
                    val allowLearnedCasePromotion = !typedIsAllLower ||
                        hasInternalUpperOrAcronym(canonicalWord) ||
                        (!isStandardLowerDictWord && freq >= 2)
                    if (typedIsAllLower && isTitleOnly && !allowLearnedCasePromotion) {
                        // Keep lowercase `en_raw` at #1; offer the learned TitleCase variant strictly below it.
                        upsertCaseInsensitive(
                            RichCandidate(
                                id = "en_user_exact_${uIdx}_$canonicalWord",
                                text = canonicalWord,
                                score = 220.0,
                                source = "en_user_dict"
                            ),
                            allowExactCaseVariantKey = "__user_dict__:$canonicalWord"
                        )
                    } else {
                        val displayWord = applyLearnedCase(
                            canonicalWord = canonicalWord,
                            rawPrefix = trimmed,
                            isStandardLowerDictWord = isStandardLowerDictWord
                        )
                        if (!suppressAutocorrect) {
                            val exactScore = if (freq >= 2 || isProtectedUserWord) {
                                237.5 + min(4.0, freqBoost * 0.45)
                            } else {
                                231.0 + min(2.0, freqBoost * 0.25)
                            }
                            upsertCaseInsensitive(
                                RichCandidate(
                                    id = "en_user_exact_${uIdx}_$displayWord",
                                    text = displayWord,
                                    score = exactScore,
                                    source = "en_user_dict"
                                )
                            )
                            if (displayWord != trimmed) {
                                upsertCaseInsensitive(
                                    RichCandidate(
                                        id = "en_raw_$trimmed",
                                        text = trimmed,
                                        score = min(233.5, exactScore - 0.5),
                                        source = "en_raw"
                                    ),
                                    allowExactCaseVariantKey = "__raw_literal__:$trimmed"
                                )
                            }
                        } else {
                            val altKey = if (displayWord != trimmed) "__user_dict__:$displayWord" else null
                            upsertCaseInsensitive(
                                RichCandidate(
                                    id = "en_user_exact_${uIdx}_$displayWord",
                                    text = displayWord,
                                    score = 233.0 + min(2.0, freqBoost * 0.2),
                                    source = "en_user_dict"
                                ),
                                allowExactCaseVariantKey = altKey
                            )
                        }
                    }
                } else {
                    val prefLower = canonicalWord.lowercase(Locale.ROOT)
                    val prefIsStandardLower = isStandardLowercaseEnglishWord(prefLower)
                    val displayWord = applyLearnedCase(
                        canonicalWord = canonicalWord,
                        rawPrefix = trimmed,
                        isStandardLowerDictWord = prefIsStandardLower
                    )
                    val lenDelta = (displayWord.length - trimmed.length).coerceAtLeast(0)
                    val prefScore = min(229.5, 223.0 + freqBoost - lenDelta * 0.55)
                    upsertCaseInsensitive(
                        RichCandidate(
                            id = "en_user_pref_${uIdx}_$displayWord",
                            text = displayWord,
                            score = prefScore,
                            source = "en_user_dict"
                        )
                    )
                }
                uIdx++
            }
        }
    }

    val cleanPrevWord = prevWord.trim()
        .lowercase(Locale.ROOT)
        .trim { !it.isLetterOrDigit() && it != '\'' }
    val nextWordBoostSet: Set<String> = if (cleanPrevWord.isEmpty()) {
        emptySet()
    } else {
        val set = HashSet<String>(16)
        WUBI_ENGLISH_BIGRAMS[cleanPrevWord]?.forEach { set.add(it.lowercase(Locale.ROOT)) }
        WUBI_ENGLISH_BIGRAMS[cleanPrevWord.replace("'", "")]?.forEach { set.add(it.lowercase(Locale.ROOT)) }
        if (userBigramLookup != null) {
            runCatching { userBigramLookup.invoke(cleanPrevWord) }.getOrDefault(emptyList())
                .forEach { (w, _) -> set.add(w.lowercase(Locale.ROOT)) }
        }
        set
    }

    val lowBound = queryPrefix
    val highBound = queryPrefix + "\uffff"
    var hasExternalExact = false
    var hasDbExact = ambiguousContraction != null || isProtectedUserWord || learnedExact != null
    val activeAcIndex = getActiveEnglishAutocorrectIndex()

    fun scorePrefixCandidate(
        dbWord: String,
        weight: Long,
        isExact: Boolean,
        matchesApostrophePrefix: Boolean,
        exactNoAposScore: Double = 230.0,
        exactAposScore: Double = 234.0
    ): Double {
        val lenDelta = (dbWord.length - trimmed.length).coerceAtLeast(0)
        val weightBoost = min(14.5, log10(weight.coerceAtLeast(1L).toDouble()) * 2.45)
        val bigramBoost = if (dbWord.lowercase(Locale.ROOT) in nextWordBoostSet) 3.2 else 0.0
        val baseScore = if (isExact) {
            if (hasApostrophe) exactAposScore else exactNoAposScore
        } else {
            min(229.2, 212.5 + weightBoost + bigramBoost - min(lenDelta, 9) * 0.18)
        }
        return if (matchesApostrophePrefix) baseScore else baseScore - 25.0
    }

    withDbs(needBase = true, needUser = true) { bDb, uDb ->
        if (uDb != null && hasExternalWords && queryPrefix.isNotEmpty()) {
            runCatching {
                uDb.rawQuery(
                    "SELECT code, word, weight FROM external_words WHERE kind = 'en' AND code >= ? AND code < ? ORDER BY weight DESC LIMIT 48",
                    arrayOf(lowBound, highBound)
                ).use { c ->
                    var idx = 0
                    while (c.moveToNext()) {
                        val dbCode = c.getString(0) ?: continue
                        val dbWord = c.getString(1) ?: continue
                        if (dbWord.isEmpty()) continue
                        val weight = c.getLong(2).coerceAtLeast(1L)
                        val casedWord = applyCase(dbWord, trimmed)
                        val matchesApostrophePrefix = !hasApostrophe ||
                            dbWord.lowercase(Locale.ROOT).startsWith(lowerPrefix)
                        val isExact = dbWord.equals(trimmed, ignoreCase = true) ||
                            (!hasApostrophe && dbCode == queryPrefix)
                        if (isExact && matchesApostrophePrefix) {
                            hasExternalExact = true
                        }
                        val score = scorePrefixCandidate(
                            dbWord = dbWord,
                            weight = weight,
                            isExact = isExact,
                            matchesApostrophePrefix = matchesApostrophePrefix,
                            exactNoAposScore = 231.0,
                            exactAposScore = 235.0
                        )
                        upsertCaseInsensitive(
                            RichCandidate(
                                id = "en_ext_${idx}_$casedWord",
                                text = casedWord,
                                score = score,
                                source = "external_dict"
                            )
                        )
                        idx++
                    }
                }
            }
        }

        val canUseFastMemPrefix = !hasApostrophe &&
            queryPrefix.length in 1..2 &&
            activeAcIndex !== WubiAndEnglishEngine.FALLBACK_EN_AUTOCORRECT_INDEX
        if (canUseFastMemPrefix) {
            if (activeAcIndex.isExactValidWord(queryPrefix) && lowerPrefix !in EnglishAutocorrectEngine.CURATED_TYPOS) {
                hasDbExact = true
            }
            val fastHits = activeAcIndex.queryFastPrefixEntries(queryPrefix, limit = 64)
            for ((idx, pair) in fastHits.withIndex()) {
                val (dbWord, weight) = pair
                val casedWord = applyCase(dbWord, trimmed)
                val isExact = dbWord.equals(trimmed, ignoreCase = true)
                val score = scorePrefixCandidate(
                    dbWord = dbWord,
                    weight = weight,
                    isExact = isExact,
                    matchesApostrophePrefix = true
                )
                val variantKey = if (isExact && casedWord != trimmed && !hasDeliberateCase) {
                    "__canon_case__:$casedWord"
                } else {
                    null
                }
                upsertCaseInsensitive(
                    RichCandidate(
                        id = "en_db_${idx}_$casedWord",
                        text = casedWord,
                        score = if (variantKey != null) 229.6 else score,
                        source = "en_lexicon"
                    ),
                    allowExactCaseVariantKey = variantKey
                )
            }
        } else if (bDb != null && hasEnWords && queryPrefix.isNotEmpty()) {
            runCatching {
                bDb.rawQuery(
                    "SELECT code, word, weight FROM en_words WHERE code >= ? AND code < ? ORDER BY weight DESC LIMIT 64",
                    arrayOf(lowBound, highBound)
                ).use { c ->
                    var idx = 0
                    while (c.moveToNext()) {
                        val dbCode = c.getString(0) ?: continue
                        val dbWord = c.getString(1) ?: continue
                        if (dbWord.isEmpty()) continue
                        val weight = c.getLong(2).coerceAtLeast(1L)
                        val casedWord = applyCase(dbWord, trimmed)
                        val matchesApostrophePrefix = !hasApostrophe ||
                            dbWord.lowercase(Locale.ROOT).startsWith(lowerPrefix)
                        val isExact = dbWord.equals(trimmed, ignoreCase = true) ||
                            (!hasApostrophe && dbCode == queryPrefix)
                        if (isExact && matchesApostrophePrefix && lowerPrefix !in EnglishAutocorrectEngine.CURATED_TYPOS) {
                            hasDbExact = true
                        }
                        // Damped adult/offensive words (`weight <= 2`): protect literal exact match, never suggest as completions
                        if (!isExact && weight <= 2L) continue

                        val score = scorePrefixCandidate(
                            dbWord = dbWord,
                            weight = weight,
                            isExact = isExact,
                            matchesApostrophePrefix = matchesApostrophePrefix
                        )
                        val variantKey = if (isExact && casedWord != trimmed && !hasDeliberateCase) {
                            "__canon_case__:$casedWord"
                        } else {
                            null
                        }
                        upsertCaseInsensitive(
                            RichCandidate(
                                id = "en_db_${idx}_$casedWord",
                                text = casedWord,
                                score = if (variantKey != null) 229.6 else score,
                                source = "en_lexicon"
                            ),
                            allowExactCaseVariantKey = variantKey
                        )
                        idx++
                    }
                }
            }
        } else if (queryPrefix.isNotEmpty()) {
            var idx = 0
            for ((fbWord, fbWeight) in WUBI_FALLBACK_ENGLISH_WORDS) {
                val fbCode = fbWord.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
                if (fbCode.startsWith(queryPrefix)) {
                    val casedWord = applyCase(fbWord, trimmed)
                    val matchesApostrophePrefix = !hasApostrophe ||
                        fbWord.lowercase(Locale.ROOT).startsWith(lowerPrefix)
                    val isExact = fbWord.equals(trimmed, ignoreCase = true) ||
                        (!hasApostrophe && fbCode == queryPrefix)
                    if (isExact && matchesApostrophePrefix) {
                        hasDbExact = true
                    }
                    val score = scorePrefixCandidate(
                        dbWord = fbWord,
                        weight = fbWeight,
                        isExact = isExact,
                        matchesApostrophePrefix = matchesApostrophePrefix
                    )
                    upsertCaseInsensitive(
                        RichCandidate(
                            id = "en_fb_${idx}_$casedWord",
                            text = casedWord,
                            score = score,
                            source = "en_lexicon"
                        )
                    )
                    idx++
                    if (idx >= 64) break
                }
            }
        }
    }

    // Case 3: NexIME QWERTY-Weighted SymSpell + Skeleton + Edit-2 + Run-Together English Autocorrect
    val isAlphaOrSingleApos = (apostropheCount == 0 && alphaOnlyPrefix == lowerPrefix) ||
        (apostropheCount == 1 && lowerPrefix.all { it in 'a'..'z' || it == '\'' })
    if (
        autocorrectAllowed &&
        contractionFixed == null &&
        isAlphaOrSingleApos &&
        lowerPrefix.length >= 2 &&
        !hasExternalExact
    ) {
        if (!hasApostrophe) {
            val shorthandExpansion = EnglishAutocorrectEngine.SECONDARY_SHORTHANDS[lowerPrefix]
            if (shorthandExpansion != null) {
                val casedExp = applyCase(shorthandExpansion, trimmed)
                upsertCaseInsensitive(
                    RichCandidate(
                        id = "en_shorthand_$casedExp",
                        text = casedExp,
                        score = 227.5,
                        source = "en_lexicon"
                    )
                )
            }
        }

        if (!hasDbExact) {
            val matches = activeAcIndex.suggest(
                rawInput = trimmed,
                maxResults = 4,
                externalExactExists = false,
                userWords = userWords,
                nextWordBoostSet = nextWordBoostSet
            )
            if (matches.isNotEmpty()) {
                val top = matches[0]
                if (top.shouldAutoReplace && !hasDeliberateCase) {
                    val casedTop = applyCase(top.word, trimmed)
                    if (casedTop != trimmed) {
                        upsertCaseInsensitive(
                            RichCandidate(
                                id = "en_ac_0_$casedTop",
                                text = casedTop,
                                score = 236.0,
                                source = "en_autocorrect"
                            )
                        )
                        val rawDedupKey = if (casedTop.equals(trimmed, ignoreCase = true)) {
                            "__raw_literal__:$trimmed"
                        } else {
                            null
                        }
                        upsertCaseInsensitive(
                            RichCandidate(
                                id = "en_raw_$trimmed",
                                text = trimmed,
                                score = 233.5,
                                source = "en_raw"
                            ),
                            allowExactCaseVariantKey = rawDedupKey
                        )
                    }
                    for (i in 1 until matches.size) {
                        val alt = matches[i]
                        val casedAlt = applyCase(alt.word, trimmed)
                        upsertCaseInsensitive(
                            RichCandidate(
                                id = "en_ac_${i}_$casedAlt",
                                text = casedAlt,
                                score = 229.0 - i * 1.2,
                                source = "en_autocorrect_alt"
                            )
                        )
                    }
                } else {
                    val baseAltScore = if (hasDeliberateCase) 190.0 else 224.0
                    for (i in matches.indices) {
                        val alt = matches[i]
                        val casedAlt = applyCase(alt.word, trimmed)
                        val altKey = if (hasDeliberateCase && casedAlt.equals(trimmed, ignoreCase = true) && casedAlt != trimmed) {
                            "__ac_alt__:$casedAlt"
                        } else {
                            null
                        }
                        upsertCaseInsensitive(
                            RichCandidate(
                                id = "en_ac_alt_${i}_$casedAlt",
                                text = casedAlt,
                                score = baseAltScore - i * 1.5,
                                source = "en_autocorrect_alt"
                            ),
                            allowExactCaseVariantKey = altKey
                        )
                    }
                }
            }
        }
    }

    return outByDedupKey.values.sortedByDescending { it.score }.take(limit)
}

internal fun WubiAndEnglishEngine.applyLearnedCase(
    canonicalWord: String,
    rawPrefix: String,
    isStandardLowerDictWord: Boolean = false
): String {
    if (canonicalWord.isEmpty() || rawPrefix.isEmpty()) return canonicalWord
    val letters = rawPrefix.filter { it.isLetter() }
    val isAllCaps = letters.length >= 2 && letters.all { it.isUpperCase() }
    if (isAllCaps) {
        return canonicalWord.uppercase(Locale.ROOT)
    }
    val firstLetter = letters.firstOrNull()
    val isTitleCase = rawPrefix[0].isUpperCase() ||
        (rawPrefix[0] == '\'' && firstLetter?.isUpperCase() == true)
    val typedIsAllLower = rawPrefix == rawPrefix.lowercase(Locale.ROOT)

    // Preserve explicit internal uppercase or acronyms (`NexIME`, `GitHub`, `iPhone`, `API`, `OK`).
    if (hasInternalUpperOrAcronym(canonicalWord)) {
        return canonicalWord
    }
    // Never force TitleCase (`The`, `A`, `Don't`) onto all-lowercase standard dictionary words.
    if (isTitleOrSingleUpperNotI(canonicalWord)) {
        if (typedIsAllLower && isStandardLowerDictWord) {
            return canonicalWord.lowercase(Locale.ROOT)
        }
        if (!isStandardLowerDictWord) {
            return canonicalWord
        }
    } else if (!isStandardLowerDictWord && canonicalWord.any { it.isUpperCase() }) {
        return canonicalWord
    }

    if (isTitleCase) {
        return canonicalWord.replaceFirstChar { ch ->
            if (ch.isLowerCase()) ch.titlecase(Locale.ROOT) else ch.toString()
        }
    }
    return canonicalWord.lowercase(Locale.ROOT)
}

internal fun WubiAndEnglishEngine.applyCase(word: String, rawPrefix: String): String {
    if (word.isEmpty() || rawPrefix.isEmpty()) return word
    val lowerWord = word.lowercase(Locale.ROOT)
    val alphaWord = lowerWord.filter { it in 'a'..'z' }
    val base = WUBI_EXPLICIT_APOSTROPHE_CONTRACTIONS[lowerWord]
        ?: WUBI_AUTO_CONTRACTION_FIXES[lowerWord]
        ?: (if (!word.contains('\'')) WUBI_AUTO_CONTRACTION_FIXES[alphaWord] else null)
        ?: word

    val letters = rawPrefix.filter { it.isLetter() }
    val isAllCaps = letters.length >= 2 && letters.all { it.isUpperCase() }
    if (isAllCaps) {
        return base.uppercase(Locale.ROOT)
    }

    val firstLetter = letters.firstOrNull()
    val isTitleCase = rawPrefix[0].isUpperCase() ||
        (rawPrefix[0] == '\'' && firstLetter?.isUpperCase() == true)
    if (isTitleCase) {
        return base.replaceFirstChar { ch ->
            if (ch.isLowerCase()) ch.titlecase(Locale.ROOT) else ch.toString()
        }
    }

    return base
}

internal fun buildWubiEnglishAutocorrectIndex(bDb: SQLiteDatabase): EnglishAutocorrectIndex {
    val words = ArrayList<Pair<String, Long>>(135_500)
    val glideWords = ArrayList<Pair<String, Long>>(20_500)
    val seenLower = HashSet<String>(180_000)
    runCatching {
        bDb.rawQuery(
            "SELECT word, weight FROM en_words WHERE rank = 0 ORDER BY weight DESC LIMIT 135000",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val word = c.getString(0) ?: continue
                if (word.isEmpty()) continue
                val weight = c.getLong(1).coerceAtLeast(1L)
                words.add(word to weight)
                seenLower.add(word.lowercase(Locale.ROOT))
                if (word.length >= 2 && weight > 2L && glideWords.size < 20_000) {
                    glideWords.add(word to weight)
                }
            }
        }
    }
    if (words.isEmpty()) {
        return WubiAndEnglishEngine.FALLBACK_EN_AUTOCORRECT_INDEX
    }
    // Feed top 20,000 Zipf-weighted clean English words into GlideTypingEngine on the background thread
    runCatching { GlideTypingEngine.loadEnglishVocabulary(glideWords, maxWords = 20_000) }
    // Only backfill fallback entries missing from `en_words` so true Zipf weights are never distorted
    for ((fbWord, fbWeight) in WUBI_FALLBACK_ENGLISH_WORDS) {
        if (seenLower.add(fbWord.lowercase(Locale.ROOT))) {
            words.add(fbWord to min(fbWeight, 5_000L))
        }
    }
    return EnglishAutocorrectIndex.build(rawWords = words, maxWords = 115_000)
}
