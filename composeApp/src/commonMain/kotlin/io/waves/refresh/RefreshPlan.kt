package io.waves.refresh

import io.waves.shows.ShowCadence
import kotlinx.serialization.Serializable

/**
 * When a feed is next worth checking, from when its episodes have come out so far, so that a show is looked at
 * often about when its next episode is expected and seldom otherwise:
 *
 * - **Expected about now**: around each gap the show has left between its last ten episodes (a daily show's day, and
 *   the three days from a Friday's to a Monday's), from a tenth of the gap before to a quarter after, the feed is
 *   checked every twenty-fourth of that gap: hourly for a daily show, every three hours for a weekly one.
 * - **In between**: every quarter of its usual gap, from three hours to twelve; sooner if the next expected time
 *   comes first.
 * - **Gone silent** (nothing for half a year, or twenty of its gaps): once a day.
 * - **Too new to tell** (fewer than three dated episodes): every three hours.
 *
 * A feed that fails is tried again after a quarter of an hour, then twice as long each time, up to six hours.
 */
object RefreshPlan {
    private const val MINUTE = 60_000L
    private const val HOUR = 60 * MINUTE

    private const val UNKNOWN_EVERY = 3 * HOUR
    private const val SILENT_EVERY = 24 * HOUR
    private const val BETWEEN_MIN = 3 * HOUR
    private const val BETWEEN_MAX = 12 * HOUR
    private const val EXPECTED_MIN = HOUR
    private const val EXPECTED_MAX = 3 * HOUR
    private const val EARLY_MIN = HOUR
    private const val EARLY_MAX = 12 * HOUR
    private const val LATE_MIN = 3 * HOUR
    private const val LATE_MAX = 36 * HOUR
    private const val RETRY_FIRST = 15 * MINUTE
    private const val RETRY_MAX = 6 * HOUR

    /**
     * When to check next a feed checked at [checkedAt] whose episodes came out at [publishedAt] (in any order; only
     * the newest matter).
     */
    fun nextCheckAt(publishedAt: Collection<Long>, checkedAt: Long): Long {
        // A date still to come (a premiere announced ahead) is as good as now.
        val dates = publishedAt.map { minOf(it, checkedAt) }
        val gaps = ShowCadence.gaps(dates)
        if (dates.size < 3 || gaps.isEmpty()) return checkedAt + UNKNOWN_EVERY
        val newest = dates.max()
        val usual = gaps.sorted()[gaps.size / 2]
        if (ShowCadence.hasEnded(newest, usual.toDouble() / ShowCadence.DAY_MS, checkedAt)) return checkedAt + SILENT_EVERY

        val expected = gaps.distinct().map { gap ->
            Expected(
                from = newest + gap - (gap / 10).coerceIn(EARLY_MIN, EARLY_MAX),
                until = newest + gap + (gap / 4).coerceIn(LATE_MIN, LATE_MAX),
                every = (gap / 24).coerceIn(EXPECTED_MIN, EXPECTED_MAX),
            )
        }
        val now = expected.filter { checkedAt >= it.from && checkedAt <= it.until }
        if (now.isNotEmpty()) return checkedAt + now.minOf { it.every }
        val between = checkedAt + (usual / 4).coerceIn(BETWEEN_MIN, BETWEEN_MAX)
        val opening = expected.map { it.from }.filter { it > checkedAt }.minOrNull() ?: Long.MAX_VALUE
        return minOf(between, opening)
    }

    /** When to try again a feed that has failed [failures] times in a row, the last time at [attemptedAt]. */
    fun retryAt(failures: Int, attemptedAt: Long): Long {
        val doublings = (failures - 1).coerceIn(0, 10)
        return attemptedAt + (RETRY_FIRST shl doublings).coerceAtMost(RETRY_MAX)
    }

    /** A stretch of time in which a new episode is expected, and how often the feed is checked through it. */
    private class Expected(val from: Long, val until: Long, val every: Long)
}

/**
 * Where one feed stands with [RefreshPlan]: when it is next due, and how many times in a row it has failed (0 after
 * a success).
 */
@Serializable
data class FeedPlan(val nextCheckAt: Long, val failures: Int = 0)

/** Keeps every feed's [FeedPlan] by feed URL. A feed without one is due at once. */
interface RefreshPlanStore {
    suspend fun load(): Map<String, FeedPlan>
    suspend fun save(plans: Map<String, FeedPlan>)
}

class InMemoryRefreshPlanStore(initial: Map<String, FeedPlan> = emptyMap()) : RefreshPlanStore {
    @Volatile private var plans = initial
    override suspend fun load(): Map<String, FeedPlan> = plans
    override suspend fun save(plans: Map<String, FeedPlan>) {
        this.plans = plans
    }
}
