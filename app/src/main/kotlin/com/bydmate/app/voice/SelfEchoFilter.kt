package com.bydmate.app.voice

/**
 * Text-based self-echo filter for voice agent ASR transcripts.
 *
 * Detects and filters out ASR transcripts that are echoes of recently spoken TTS phrases.
 * Root cause: HAL audio position is unreliable on DiLink (APK 341); agent's own speech
 * is occasionally picked up by ASR despite AudioTrack isolation. This text-based filter
 * is industry-standard insurance against self-echo.
 *
 * Algorithm:
 * - Stores recent spoken phrases in a circular buffer (max 6 phrases, 20s TTL each).
 * - Normalizes both transcript and stored phrases (lowercase, remove punctuation, collapse spaces).
 * - For multi-word transcripts (2+ words): checks word containment ratio.
 *   If transcript words are 75%+ contained in any recent phrase → echo.
 * - For single-word transcripts: checks only if word length >= 4 chars and within 1.5s
 *   after playback ends (avoids filtering short driver commands like "да" / "стоп").
 * - Empty transcripts (after normalization) are always treated as garbage echo.
 * - Both the 20s TTL and the 1.5s single-word window are evaluated at capture time
 *   (`now() - captureAgeMs`) so slow cloud recognition does not shift a phrase past its window.
 */
class SelfEchoFilter(private val now: () -> Long = System::currentTimeMillis) {
    companion object {
        private const val MAX_PHRASES = 6
        private const val PHRASE_TTL_MS = 20_000L
        private const val SHORT_ECHO_WINDOW_MS = 1_500L
        private const val CONTAINMENT_THRESHOLD = 0.75
        private const val MAX_PLAYBACK_ENDS = 4
    }

    private data class SpokenPhrase(
        val text: String,
        val normalizedWords: List<String>,
        val spokenAtMs: Long
    )

    private val phraseBuffer = mutableListOf<SpokenPhrase>()
    // Written from the mic capture thread (VoiceController's frame mark). Recent ends, not only
    // the last: a streamed answer ends several parts, and slow recognition checks a phrase captured
    // after an earlier part only once a later part has ended too.
    @Volatile private var playbackEnds: List<Long> = emptyList()

    /**
     * Records a spoken TTS phrase at current time.
     * If buffer is full, oldest phrase is discarded.
     */
    fun noteSpoken(text: String) {
        if (phraseBuffer.size >= MAX_PHRASES) {
            phraseBuffer.removeAt(0)
        }
        val normalizedWords = normalize(text)
        phraseBuffer.add(SpokenPhrase(text, normalizedWords, now()))
    }

    /**
     * Marks the end of TTS playback at current time.
     * Used to enforce SHORT_ECHO_WINDOW_MS for single-word transcripts.
     */
    fun onPlaybackEnd() {
        playbackEnds = (playbackEnds + now()).takeLast(MAX_PLAYBACK_ENDS)
    }

    /**
     * Checks if the given ASR transcript is likely a self-echo at capture time
     * (`now() - captureAgeMs`).
     *
     * Returns true if:
     * - Transcript is empty after normalization (garbage), OR
     * - Transcript has 2+ words with containment ratio >= 75% in any active phrase, OR
     * - Transcript is a single word with length >= 4 chars, found in an active phrase,
     *   and within 1.5s after playback end.
     *
     * Returns false otherwise (treat as legitimate user command).
     */
    fun isEcho(transcript: String, captureAgeMs: Long = 0L): Boolean {
        val transcriptWords = normalize(transcript)

        // Empty after normalization = garbage
        if (transcriptWords.isEmpty()) {
            return true
        }

        val atMs = now() - captureAgeMs
        val inShortWindow = playbackEnds.any { (atMs - it) in 0L until SHORT_ECHO_WINDOW_MS }

        // Check each active phrase in buffer
        for (phrase in phraseBuffer) {
            // Phrase is active only within TTL and after it was spoken
            if ((atMs - phrase.spokenAtMs) !in 0L..PHRASE_TTL_MS) {
                continue
            }

            // Multi-word (2+ words) case: check containment ratio
            if (transcriptWords.size >= 2) {
                if (calculateContainment(transcriptWords, phrase.normalizedWords) >= CONTAINMENT_THRESHOLD) {
                    return true
                }
            } else {
                // Single-word case: check length >= 4 and within SHORT_ECHO_WINDOW
                val word = transcriptWords[0]
                if (inShortWindow && word.length >= 4 && phrase.normalizedWords.contains(word)) {
                    return true
                }
            }
        }

        return false
    }

    /**
     * Calculates word containment ratio: intersection / transcript word count.
     * Uses multiset semantics (counts minimum occurrence in both lists).
     */
    private fun calculateContainment(transcriptWords: List<String>, phraseWords: List<String>): Double {
        if (transcriptWords.isEmpty()) return 0.0

        // Count word frequencies in phrase
        val phraseFreq = mutableMapOf<String, Int>()
        for (word in phraseWords) {
            phraseFreq[word] = phraseFreq.getOrDefault(word, 0) + 1
        }

        // Count intersection (multiset minimum)
        var intersectionCount = 0
        for (word in transcriptWords) {
            if (phraseFreq.containsKey(word) && phraseFreq[word]!! > 0) {
                intersectionCount++
                phraseFreq[word] = phraseFreq[word]!! - 1
            }
        }

        return intersectionCount.toDouble() / transcriptWords.size
    }

    /**
     * Normalizes text with script-safe folding and splits into non-empty words.
     */
    private fun normalize(text: String): List<String> =
        VoiceText.fold(text).split(' ').filter { it.isNotEmpty() }
}
