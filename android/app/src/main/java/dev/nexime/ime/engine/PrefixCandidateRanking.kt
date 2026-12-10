package dev.nexime.ime

internal class PrefixCandidateRanking {
    private var previous: Snapshot? = null

    private data class Snapshot(val raw: String, val schema: String, val generation: Long, val top: RichCandidate)

    fun rank(
        candidates: List<RichCandidate>,
        raw: String,
        schema: String,
        generation: Long,
        enabled: Boolean = true
    ): List<RichCandidate> {
        val top = candidates.firstOrNull()
        val prior = previous
        previous = null
        if (!enabled || top == null || !top.isPrefixRankable() ||
            raw.any { it !in 'a'..'z' && it !in '2'..'9' && it != ';' }) return candidates

        var retained = 0
        if (prior != null && prior.schema == schema && prior.generation + 1 == generation &&
            raw.length == prior.raw.length + 1 && raw.startsWith(prior.raw) && top.text != prior.top.text
        ) {
            for (i in 1 until minOf(5, candidates.size)) {
                val candidate = candidates[i]
                if (candidate.text == prior.top.text && candidate.isPrefixRankable() &&
                    candidate.consumedSyllables == top.consumedSyllables &&
                    candidate.consumedRawLength == top.consumedRawLength &&
                    candidate.score >= top.score - 3.0
                ) {
                    retained = i
                    break
                }
            }
        }
        previous = Snapshot(raw, schema, generation, candidates[retained])
        if (retained == 0) return candidates
        return candidates.toMutableList().apply { add(0, removeAt(retained)) }
    }

    private fun RichCandidate.isPrefixRankable(): Boolean =
        source == "lexicon_exact" || source == "single_chars" || source == "lexicon_jianpin" ||
            source == "sentence_dag" || source == "t9_exact" || source == "lexicon_completion"
}
