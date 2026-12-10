package dev.nexime.ime

import org.junit.Assert.assertEquals
import org.junit.Test

class PrefixCandidateRankingTest {
    private val previous = RichCandidate("prior", "北京", score = 197.0, consumedSyllables = 2)
    private val challenger = RichCandidate("new", "北极", score = 196.0, consumedSyllables = 2)

    @Test
    fun retainsACloseCandidateOnAppendUsingTheNewCandidateMetadata() {
        val ranking = PrefixCandidateRanking()
        val completion = previous.copy(id = "completion", score = 194.0, source = "lexicon_completion")
        ranking.rank(listOf(previous), "beij", "quanpin", 1)

        assertEquals(
            listOf(completion, challenger),
            ranking.rank(listOf(challenger, completion), "beiji", "quanpin", 2)
        )
    }

    @Test
    fun doesNotOverrideStrongerEvidenceOrCarryStateAcrossEdits() {
        val situations = listOf(
            Triple("beiji", "quanpin", previous.copy(score = 192.0)),
            Triple("beiji", "quanpin", previous.copy(consumedSyllables = 1)),
            Triple("beiji", "quanpin", previous.copy(source = "lexicon_autocorrect")),
            Triple("beqi", "quanpin", previous),
            Triple("beiji", "microsoft", previous)
        )
        for ((raw, schema, alternative) in situations) {
            val ranking = PrefixCandidateRanking()
            ranking.rank(listOf(previous), "beij", "quanpin", 10)
            val ranked = listOf(challenger, alternative)
            assertEquals(ranked, ranking.rank(ranked, raw, schema, 11))
        }
    }
}
