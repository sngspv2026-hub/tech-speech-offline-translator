package com.offline.translate.engine.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class VoskAutoLidScorerTest {

    @Test
    fun `parses valid Vosk word-level JSON for Russian and computes average confidence`() {
        val rawJson = """
            {
              "result": [
                {"conf": 0.96, "end": 0.60, "start": 0.12, "word": "проверьте"},
                {"conf": 0.88, "end": 1.15, "start": 0.62, "word": "давление"}
              ],
              "text": "проверьте давление"
            }
        """.trimIndent()

        val hyp = VoskAutoLidScorer.parseHypothesis("ru", rawJson)
        assertEquals("ru", hyp.languageCode)
        assertEquals("проверьте давление", hyp.text)
        assertEquals(2, hyp.wordCount)
        assertEquals(0.92, hyp.averageConfidence, 0.001)
    }

    @Test
    fun `picks Russian over Turkish when parallel Vosk recognizers score Russian higher`() {
        val ruJson = """
            {
              "result": [
                {"conf": 0.94, "word": "давление"},
                {"conf": 0.88, "word": "пять"},
                {"conf": 0.91, "word": "мегапаскалей"}
              ],
              "text": "давление пять мегапаскалей"
            }
        """.trimIndent()
        val trJson = """
            {
              "result": [
                {"conf": 0.34, "word": "da"}
              ],
              "text": "da"
            }
        """.trimIndent()

        val ruHyp = VoskAutoLidScorer.parseHypothesis("ru", ruJson)
        val trHyp = VoskAutoLidScorer.parseHypothesis("tr", trJson)
        val winner = VoskAutoLidScorer.pickBestCandidate(listOf(ruHyp, trHyp))

        assertNotNull(winner)
        assertEquals("ru", winner!!.languageCode)
        assertEquals("давление пять мегапаскалей", winner.text)
    }

    @Test
    fun `picks Turkish over Russian when Turkish recognizer has higher confidence with diacritics`() {
        val ruJson = """
            {
              "result": [{"conf": 0.29, "word": "тут"}],
              "text": "тут"
            }
        """.trimIndent()
        val trJson = """
            {
              "result": [
                {"conf": 0.90, "word": "basınç"},
                {"conf": 0.86, "word": "ölçümü"},
                {"conf": 0.88, "word": "gerekli"}
              ],
              "text": "basınç ölçümü gerekli"
            }
        """.trimIndent()

        val winner = VoskAutoLidScorer.pickBestCandidate(
            listOf(
                VoskAutoLidScorer.parseHypothesis("ru", ruJson),
                VoskAutoLidScorer.parseHypothesis("tr", trJson)
            )
        )

        assertNotNull(winner)
        assertEquals("tr", winner!!.languageCode)
        assertEquals("basınç ölçümü gerekli", winner.text)
    }

    @Test
    fun `handles empty and malformed JSON gracefully`() {
        val empty = VoskAutoLidScorer.parseHypothesis("en", """{"text": ""}""")
        val broken = VoskAutoLidScorer.parseHypothesis("ru", "not-valid-json")
        val nullInput = VoskAutoLidScorer.parseHypothesis("tr", null)

        assertNull(VoskAutoLidScorer.pickBestCandidate(listOf(empty, broken, nullInput)))
    }

    @Test
    fun `falls back gracefully when result array is absent`() {
        val fallback = VoskAutoLidScorer.parseHypothesis("en", """{"text": "check voltage now"}""")
        assertEquals("en", fallback.languageCode)
        assertEquals("check voltage now", fallback.text)
        assertEquals(3, fallback.wordCount)
        assertEquals(0.55, fallback.averageConfidence, 0.001)
    }
}
