package io.waves.shows

/**
 * How often a show puts out episodes, read from the dates of its newest ones. Home's ranking and the feed refresh
 * both go by it: what counts as fresh, which shows have ended, and when the next episode is to be looked for.
 */
object ShowCadence {
    const val DAY_MS = 24 * 60 * 60 * 1000L
    private const val HOUR_MS = 60 * 60 * 1000L

    /** The newest episodes a show's rhythm is read from: eleven dates, so ten gaps. */
    private const val DATES = 11

    /** The gap taken for a show too new to tell (fewer than three dated episodes). */
    const val UNKNOWN_GAP_DAYS = 7.0

    /** How long a show goes without a new episode before it counts as finished: half a year, or twenty of its gaps. */
    private const val ENDED_MIN_DAYS = 180.0
    private const val ENDED_GAPS = 20

    /**
     * The gaps between the show's newest episodes, newest first, in milliseconds: ten at most. Episodes that came
     * out together (within the hour) leave no gap.
     */
    fun gaps(publishedAt: Collection<Long>): List<Long> =
        publishedAt.sortedDescending().take(DATES).zipWithNext { a, b -> a - b }.filter { it >= HOUR_MS }

    /** The show's usual gap between episodes, in days: the median of [gaps], or a week when it can't tell. */
    fun usualGapDays(publishedAt: Collection<Long>): Double {
        if (publishedAt.size < 3) return UNKNOWN_GAP_DAYS
        val gaps = gaps(publishedAt).sorted()
        if (gaps.isEmpty()) return UNKNOWN_GAP_DAYS
        return gaps[gaps.size / 2].toDouble() / DAY_MS
    }

    /** Whether a show whose newest episode came out at [newest] has gone silent: no longer expected to publish. */
    fun hasEnded(newest: Long, gapDays: Double, now: Long): Boolean =
        now - newest > maxOf(ENDED_MIN_DAYS, ENDED_GAPS * gapDays) * DAY_MS
}
