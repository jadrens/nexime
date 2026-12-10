package dev.nexime.ime

import kotlin.math.log10

private const val T9_CORRECTION_MARGIN = 8.0
private const val T9_CORRECTION_LIMIT = 4
private const val T9_SENTENCE_MIN_DIGITS = 12
private const val T9_SENTENCE_BEAM = 4
private const val T9_WORD_MAX_DIGITS = 18

internal const val T9_CORRECTION_SOURCE = "t9_autocorrect"
internal const val T9_SENTENCE_SOURCE = "t9_sentence"

internal fun RichCandidate.isT9Supplement(): Boolean =
    source == T9_CORRECTION_SOURCE || source == T9_SENTENCE_SOURCE

internal fun rankT9Suggestions(
    candidates: List<RichCandidate>,
    orderTyped: (List<RichCandidate>) -> List<RichCandidate> = { it }
): List<RichCandidate> {
    if (candidates.none { it.isT9Supplement() }) return orderTyped(candidates)
    val typed = orderTyped(candidates.filterNot { it.isT9Supplement() })
    val first = typed.firstOrNull()
    val corrections = candidates.filter { it.source == T9_CORRECTION_SOURCE && it.text != first?.text }
        .sortedByDescending { it.score }
    val best = corrections.firstOrNull()
    val promote = best != null && (first == null || best.score > first.score + T9_CORRECTION_MARGIN)
    val sentence = candidates.firstOrNull {
        it.source == T9_SENTENCE_SOURCE && it.text != first?.text && it.text != best?.text
    }
    val seen = HashSet<String>()
    return buildList {
        fun append(candidate: RichCandidate?) {
            if (candidate != null && seen.add(candidate.text)) add(candidate)
        }
        if (promote) append(best)
        append(first)
        append(sentence)
        corrections.forEach { append(it) }
        val shownSupplements = filter { it.isT9Supplement() }.associateBy { it.text }
        typed.drop(1).filterNotTo(this) {
            val supplement = shownSupplements[it.text]
            supplement != null && supplement.consumedRawLength == it.consumedRawLength
        }
    }
}

private fun adjacentT9Digits(digit: Char): String = when (digit) {
    '2' -> "35"
    '3' -> "26"
    '4' -> "57"
    '5' -> "2468"
    '6' -> "359"
    '7' -> "48"
    '8' -> "579"
    '9' -> "68"
    else -> ""
}

internal fun AndroidPhaseZeroLexicon.t9Corrections(digits: String): List<RichCandidate> {
    if (digits.length !in 4..T9_WORD_MAX_DIGITS + 1) return emptyList()
    val keys = LinkedHashSet<String>()
    for (i in digits.indices) {
        val head = digits.substring(0, i)
        val tail = digits.substring(i + 1)
        keys.add(head + tail)
        for (neighbor in adjacentT9Digits(digits[i])) keys.add(head + neighbor + tail)
    }
    if (digits.length < T9_WORD_MAX_DIGITS) {
        for (i in 0..digits.length) {
            val head = digits.substring(0, i)
            val tail = digits.substring(i)
            for (missing in '2'..'9') keys.add(head + missing + tail)
        }
    }
    return keys.asSequence().filter { it.length <= T9_WORD_MAX_DIGITS }.flatMap { key ->
        lookupT9Words(key).asSequence().take(2).mapIndexedNotNull { rank, entry ->
            if (entry.syls.size < 2 || !entry.hasExactT9Reading(key)) return@mapIndexedNotNull null
            RichCandidate(
                id = "t9_fix_${entry.word}",
                text = entry.word,
                score = (166.0 + 6.0 * t9LogWeight(entry.weight) - rank * 2.5).coerceAtMost(208.0),
                source = T9_CORRECTION_SOURCE,
                consumedSyllables = entry.syls.size,
                matchedSyllables = entry.syls,
                consumedRawLength = digits.length
            )
        }
    }.sortedByDescending { it.score }.distinctBy { it.text }.take(T9_CORRECTION_LIMIT).toList()
}

private fun AndroidPhaseZeroLexicon.T9IndexEntry.hasExactT9Reading(key: String): Boolean =
    syls.isNotEmpty() && syls.all { it in T9PinyinEngine.exactSyllablesForDigits(T9PinyinEngine.wordToT9Digits(it)) } &&
        T9PinyinEngine.wordToT9Digits(syls.joinToString("")) == key &&
        word.codePointCount(0, word.length) == syls.size && word.codePoints().allMatch {
            Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN
        }

private fun t9LogWeight(weight: Double): Double = log10(weight.coerceAtLeast(1.0))

private data class T9SentencePath(
    val text: String,
    val syllables: List<String>,
    val score: Double,
    val words: Int
)

internal fun AndroidPhaseZeroLexicon.t9WholeSentences(
    digits: String,
    parsed: T9PinyinEngine.T9ParseResult,
    typedFirst: String?
): List<RichCandidate> {
    if (digits.length < T9_SENTENCE_MIN_DIGITS) return emptyList()
    val lockedEnds = parsed.lockedDigitChunks.runningFold(0) { end, chunk -> end + chunk.length }.drop(1)
    if (lockedEnds.size != parsed.lockedSyllables.size || (lockedEnds.lastOrNull() ?: 0) > digits.length) return emptyList()
    val boundaries = BooleanArray(digits.length + 1)
    var digitOffset = 0
    for (key in parsed.digits) {
        if (key == '\'') boundaries[digitOffset] = true else digitOffset++
    }
    val beam = Array(digits.length + 1) { ArrayList<T9SentencePath>(T9_SENTENCE_BEAM) }
    beam[0].add(T9SentencePath("", emptyList(), 0.0, 0))
    for (start in digits.indices) {
        if (beam[start].isEmpty()) continue
        for (end in start + 1..minOf(digits.length, start + T9_WORD_MAX_DIGITS)) {
            if (start == 0 && end == digits.length) continue
            val key = digits.substring(start, end)
            val entries = lookupT9Words(key).asSequence().take(3).filter { it.hasExactT9Reading(key) }
            val chars = if (key.length <= 6) T9PinyinEngine.exactSyllablesForDigits(key).asSequence().flatMap { syl ->
                lookupSingleCharPool(syl).asSequence().take(1).map {
                    AndroidPhaseZeroLexicon.T9IndexEntry(it.ch, it.weight, listOf(syl))
                }
            }.filter { it.hasExactT9Reading(key) } else emptySequence()
            for (entry in entries + chars) {
                var offset = start
                if (entry.syls.any { syl ->
                        val lockIndex = lockedEnds.indexOfFirst { it > offset }
                        val actualEnd = offset + T9PinyinEngine.wordToT9Digits(syl).length
                        val crossesBoundary = (offset + 1 until actualEnd).any { boundaries[it] }
                        offset = actualEnd
                        crossesBoundary || (lockIndex >= 0 &&
                            (parsed.lockedSyllables[lockIndex] != syl || lockedEnds[lockIndex] != actualEnd))
                    }) continue
                val bucket = beam[end]
                for (prefix in beam[start]) {
                    val path = T9SentencePath(
                        prefix.text + entry.word,
                        prefix.syllables + entry.syls,
                        prefix.score + entry.syls.size * (t9LogWeight(entry.weight).coerceAtMost(8.0) - 4.0) - 3.0,
                        prefix.words + 1
                    )
                    val duplicate = bucket.indexOfFirst { it.text == path.text }
                    if (duplicate >= 0) {
                        if (bucket[duplicate].score >= path.score) continue
                        bucket.removeAt(duplicate)
                    }
                    val index = bucket.indexOfFirst { it.score < path.score }.let { if (it < 0) bucket.size else it }
                    if (index >= T9_SENTENCE_BEAM) continue
                    bucket.add(index, path)
                    if (bucket.size > T9_SENTENCE_BEAM) bucket.removeAt(bucket.lastIndex)
                }
            }
        }
    }
    val sentence = beam.last().firstOrNull { it.words >= 2 && it.syllables.size >= 4 && it.text != typedFirst }
        ?: return emptyList()
    return listOf(
        RichCandidate(
            id = "t9_sentence_${sentence.text}",
            text = sentence.text,
            score = 188.0,
            source = T9_SENTENCE_SOURCE,
            consumedSyllables = sentence.syllables.size,
            matchedSyllables = sentence.syllables,
            consumedRawLength = digits.length
        )
    )
}
