package io.waves.refresh

import io.waves.model.Episode
import io.waves.model.Podcast
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

/** New episodes found for one podcast during a refresh, newest first. */
@Serializable
data class PodcastUpdate(val podcast: Podcast, val newEpisodes: List<Episode>)

/** A feed that could not be refreshed (download/parse error or timeout). */
data class FeedFailure(val feedUrl: String, val message: String)

/** Outcome of [FeedRefresher.refreshAll] / [FeedRefresher.refresh]. */
data class RefreshResult(
    val startedAtEpochMs: Long,
    val finishedAtEpochMs: Long,
    /** Feeds attempted. */
    val total: Int,
    /** Only podcasts that actually have new episodes. */
    val updates: List<PodcastUpdate>,
    val failures: List<FeedFailure>,
) {
    val succeeded: Int get() = total - failures.size
    val newEpisodeCount: Int get() = updates.sumOf { it.newEpisodes.size }
}

sealed interface RefreshStatus {
    /** Result of the most recent completed refresh, if any (survives while a new one is running). */
    val lastResult: RefreshResult?

    data class Idle(override val lastResult: RefreshResult? = null) : RefreshStatus

    /** [done] of [total] feeds finished so far. */
    data class Refreshing(val done: Int, val total: Int, override val lastResult: RefreshResult?) : RefreshStatus
}

/** Shows "new episodes" to the user, as [NewEpisodeAnnouncer] decides: only podcasts that have new episodes. */
interface RefreshNotifier {
    /**
     * One notification per podcast. [quiet] ones are listed without a sound or a banner, where the platform can do
     * that; where it can't, they aren't shown.
     */
    fun notifyNewEpisodes(updates: List<PodcastUpdate>, quiet: Boolean = false)

    /** A single notification for all of [updates]: the day's summary. */
    fun notifySummary(updates: List<PodcastUpdate>)

    /**
     * Takes down the notifications still showing: the listener has seen what's new. Not those of the shows in
     * [keep] (feed URLs), which aren't listed where the listener looked.
     */
    fun clear(keep: Set<String> = emptySet()) {}
}

/** Remembers when each feed was last refreshed successfully (epoch ms). Backs the "new episode" cutoff. */
interface RefreshStateStore {
    suspend fun lastRefreshedAt(feedUrl: String): Long?
    suspend fun setLastRefreshedAt(feedUrl: String, epochMs: Long)
}

class InMemoryRefreshStateStore(initial: Map<String, Long> = emptyMap()) : RefreshStateStore {
    private val map = initial.toMutableMap()
    private val lock = kotlinx.coroutines.sync.Mutex()
    override suspend fun lastRefreshedAt(feedUrl: String): Long? = lock.withLock { map[feedUrl] }
    override suspend fun setLastRefreshedAt(feedUrl: String, epochMs: Long) = lock.withLock {
        map[feedUrl] = epochMs
    }
}

/** Shared notification wording so Android and desktop say the same thing. */
object RefreshText {
    fun title(update: PodcastUpdate): String = update.podcast.title

    fun body(update: PodcastUpdate): String = body(update.newEpisodes.map { it.title })

    /** [titles] of one podcast's new episodes, newest first. */
    fun body(titles: List<String>): String {
        val first = titles.firstOrNull().orEmpty()
        return if (titles.size == 1) first else "${titles.size} new episodes: $first"
    }

    fun summary(updates: List<PodcastUpdate>): String {
        val episodes = updates.sumOf { it.newEpisodes.size }
        return "$episodes new episode${if (episodes == 1) "" else "s"} from ${updates.size} podcast${if (updates.size == 1) "" else "s"}"
    }

    /** The podcasts of [updates] by name, the first [listed] of them: "A, B and 3 more". */
    fun podcasts(updates: List<PodcastUpdate>, listed: Int = 2): String {
        val names = updates.map { it.podcast.title }.filter { it.isNotBlank() }
        val more = names.size - listed
        return when {
            more > 0 -> names.take(listed).joinToString(", ") + " and $more more"
            names.size > 1 -> names.dropLast(1).joinToString(", ") + " and " + names.last()
            else -> names.firstOrNull().orEmpty()
        }
    }
}
