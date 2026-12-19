package com.offline.translate.engine.asr

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class VoskCandidateHypothesis(
    val languageCode: String,
    val text: String,
    val averageConfidence: Double,
    val wordCount: Int
)

/**
 * Pure Kotlin confidence scorer for Parallel Offline Auto-LID using Vosk word-level JSON output:
 * `{"result":[{"conf":0.95,"word":"привет"}, ...], "text":"привет"}`.
 *
 * When 2 Vosk recognizers run concurrently on the same 16 kHz microphone stream (e.g., RU + TR or RU + EN),
 * this scorer deterministically selects the spoken language with higher acoustic & language-model confidence.
 */
object VoskAutoLidScorer {

    private val json = Json { ignoreUnknownKeys = true }

    fun parseHypothesis(languageCode: String, rawVoskJson: String?): VoskCandidateHypothesis {
        if (rawVoskJson.isNullOrBlank()) {
            return VoskCandidateHypothesis(languageCode, "", 0.0, 0)
        }
        return runCatching {
            val root = json.parseToJsonElement(rawVoskJson).jsonObject
            val text = root["text"]?.jsonPrimitive?.content?.trim().orEmpty()
            val words = root["result"]?.jsonArray.orEmpty()
            if (text.isEmpty()) {
                return VoskCandidateHypothesis(languageCode, "", 0.0, 0)
            }
            if (words.isEmpty()) {
                // Fallback heuristic if recognizer didn't emit word-level confidences
                val wc = text.split(Regex("""\s+""")).size
                return VoskCandidateHypothesis(languageCode, text, 0.55, wc)
            }
            val confs = words.mapNotNull { it.jsonObject["conf"]?.jsonPrimitive?.doubleOrNull }
            val avg = if (confs.isEmpty()) 0.55 else confs.average()
            VoskCandidateHypothesis(
                languageCode = languageCode,
                text = text,
                averageConfidence = avg,
                wordCount = words.size
            )
        }.getOrElse {
            VoskCandidateHypothesis(languageCode, "", 0.0, 0)
        }
    }

    /**
     * Picks the winning language hypothesis among parallel Vosk recognizers.
     * Combines average word confidence with a small bonus for multi-word coherence to filter out 1-syllable noise.
     */
    fun pickBestCandidate(candidates: List<VoskCandidateHypothesis>): VoskCandidateHypothesis? {
        val valid = candidates.filter { it.text.isNotBlank() }
        if (valid.isEmpty()) return null
        if (valid.size == 1) return valid.first()

        return valid.maxByOrNull { hyp ->
            val lengthFactor = minOf(hyp.wordCount, 5) * 0.015
            hyp.averageConfidence + lengthFactor
        }
    }
}
