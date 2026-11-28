package de.mimuc.senseeverything.contentextraction

/**
 * Detects greedy constrained-decoding loops during streaming so a stuck call can be aborted in a
 * few seconds instead of burning the entire output token budget:
 * - excessive consecutive whitespace (e.g. endless `\n    ` padding), or
 * - a short repeating non-whitespace cycle at the tail (e.g. `", "` or `"a":1,` repeated 20+ times).
 */
class RunawayLoopDetector(
    private val maxConsecutiveWhitespace: Int = DEFAULT_MAX_WHITESPACE,
    private val minRepeatCount: Int = DEFAULT_MIN_REPEAT_COUNT,
    private val maxPeriodChars: Int = DEFAULT_MAX_PERIOD_CHARS
) {
    companion object {
        const val DEFAULT_MAX_WHITESPACE = 80
        const val DEFAULT_MIN_REPEAT_COUNT = 20
        const val DEFAULT_MAX_PERIOD_CHARS = 16
    }

    private var consecutiveWhitespace = 0
    private val tail = StringBuilder()
    private val maxTailLen = minRepeatCount * maxPeriodChars

    /** Returns a human-readable reason if a runaway loop is detected, else null. */
    fun feedReason(chunk: String): String? {
        for (ch in chunk) {
            if (ch.isWhitespace()) {
                consecutiveWhitespace++
                if (consecutiveWhitespace >= maxConsecutiveWhitespace) {
                    return "runaway whitespace loop (>=$maxConsecutiveWhitespace consecutive whitespace chars)"
                }
            } else {
                consecutiveWhitespace = 0
            }
        }
        if (chunk.isNotEmpty() && minRepeatCount > 0 && maxPeriodChars > 0) {
            tail.append(chunk)
            if (tail.length > maxTailLen * 2) {
                tail.delete(0, tail.length - maxTailLen)
            }
            val n = tail.length
            for (period in 1..maxPeriodChars) {
                val needed = period * minRepeatCount
                if (n < needed) break
                val start = n - needed
                var repeated = true
                for (i in period until needed) {
                    if (tail[start + i] != tail[start + (i % period)]) {
                        repeated = false
                        break
                    }
                }
                if (repeated) {
                    return "runaway repetition loop (${period}-char unit repeated ${minRepeatCount}x)"
                }
            }
        }
        return null
    }

    /** Convenience boolean wrapper around [feedReason]. */
    fun feed(chunk: String): Boolean = feedReason(chunk) != null
}
