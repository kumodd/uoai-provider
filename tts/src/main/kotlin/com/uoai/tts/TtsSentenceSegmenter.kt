package com.uoai.tts

/**
 * Splits long text into natural short sentences and clauses for low-latency incremental TTS
 * synthesis and bounded native ONNX memory usage.
 */
object TtsSentenceSegmenter {
    private const val DEFAULT_MAX_CHARS = 140
    private const val MIN_CLAUSE_SPLIT_CHARS = 48

    private val SENTENCE_END_CHARS = charArrayOf('.', '!', '?', '।', '。', '؟', '！', '？')
    private val CLAUSE_PAUSE_CHARS = charArrayOf(';', ':', ',', '—', '–')

    /**
     * Returns speakable segments trimmed and stripped of pure-punctuation fragments.
     * Trailing punctuation is preserved so VITS / Kokoro / Pocket TTS produce natural prosody pauses.
     */
    fun split(
        text: String,
        maxSegmentChars: Int = DEFAULT_MAX_CHARS,
        firstSegmentMaxChars: Int = maxSegmentChars,
    ): List<String> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList()
        val limit = maxSegmentChars.coerceAtLeast(60)
        val firstLimit = firstSegmentMaxChars.coerceIn(48, limit)

        val paragraphs = trimmed.split(Regex("\\r?\\n+"))
        val out = ArrayList<String>(paragraphs.size * 2)

        for (rawParagraph in paragraphs) {
            val paragraph = rawParagraph.replace(Regex("\\s+"), " ").trim()
            if (paragraph.isEmpty() || !hasSpeakableContent(paragraph)) continue
            splitParagraphIntoSentences(paragraph, limit, firstLimit, out)
        }
        return out
    }

    private fun splitParagraphIntoSentences(
        paragraph: String,
        maxChars: Int,
        firstMaxChars: Int,
        out: MutableList<String>,
    ) {
        var start = 0
        var i = 0
        val len = paragraph.length
        while (i < len) {
            val ch = paragraph[i]
            val isSentenceEnd = ch in SENTENCE_END_CHARS && isTrueSentenceBoundary(paragraph, i)
            if (isSentenceEnd) {
                var end = i + 1
                while (end < len && paragraph[end] in charArrayOf('"', '\'', ')', ']', '”', '’', '.', '!', '?')) {
                    end++
                }
                val slice = paragraph.substring(start, end).trim()
                if (slice.isNotEmpty() && hasSpeakableContent(slice)) {
                    val activeLimit = if (out.isEmpty()) firstMaxChars else maxChars
                    splitOverlongClause(slice, activeLimit, maxChars, out)
                }
                start = end
                while (start < len && paragraph[start].isWhitespace()) start++
                i = start
                continue
            }
            i++
        }
        if (start < len) {
            val tail = paragraph.substring(start).trim()
            if (tail.isNotEmpty() && hasSpeakableContent(tail)) {
                val activeLimit = if (out.isEmpty()) firstMaxChars else maxChars
                splitOverlongClause(tail, activeLimit, maxChars, out)
            }
        }
    }

    private fun isTrueSentenceBoundary(text: String, dotIndex: Int): Boolean {
        val ch = text[dotIndex]
        if (ch != '.') return true
        // Avoid splitting numbers like 3.14 or version numbers v1.2
        val prev = text.getOrNull(dotIndex - 1)
        val next = text.getOrNull(dotIndex + 1)
        if (prev != null && next != null && prev.isDigit() && next.isDigit()) return false
        // Require whitespace or end-of-string (or quote/bracket before whitespace) after '.'
        return next == null || next.isWhitespace() || next in charArrayOf('"', '\'', ')', ']', '”', '’')
    }

    private fun splitOverlongClause(
        sentence: String,
        firstChunkMaxChars: Int,
        restMaxChars: Int,
        out: MutableList<String>,
    ) {
        val initialLimit = if (out.isEmpty()) firstChunkMaxChars else restMaxChars
        if (sentence.length <= initialLimit) {
            out += sentence
            return
        }
        var remaining = sentence.trim()
        while (remaining.isNotEmpty()) {
            val currentLimit = if (out.isEmpty()) firstChunkMaxChars else restMaxChars
            if (remaining.length <= currentLimit) break
            val splitAt = findBestClauseSplitIndex(remaining, currentLimit)
            val head = remaining.substring(0, splitAt).trim()
            if (head.isNotEmpty() && hasSpeakableContent(head)) {
                out += head
            }
            remaining = remaining.substring(splitAt).trim()
        }
        if (remaining.isNotEmpty() && hasSpeakableContent(remaining)) {
            out += remaining
        }
    }

    private fun findBestClauseSplitIndex(text: String, maxChars: Int): Int {
        // 1. Prefer natural clause pause punctuation between MIN_CLAUSE_SPLIT_CHARS..maxChars
        for (i in maxChars.coerceAtMost(text.length - 1) downTo MIN_CLAUSE_SPLIT_CHARS) {
            if (text[i] in CLAUSE_PAUSE_CHARS) {
                return (i + 1).coerceAtMost(text.length)
            }
        }
        // 2. Otherwise split cleanly at the last whitespace before maxChars
        for (i in maxChars.coerceAtMost(text.length - 1) downTo MIN_CLAUSE_SPLIT_CHARS / 2) {
            if (text[i].isWhitespace()) {
                return i
            }
        }
        // 3. Fallback hard split (e.g. a single giant unspaced token)
        return maxChars.coerceAtMost(text.length)
    }

    private fun hasSpeakableContent(text: String): Boolean =
        text.any { it.isLetterOrDigit() }
}
