package io.waves.refresh

import io.waves.currentTimeMillis
import io.waves.data.FeedFetchLog
import io.waves.data.LibraryRepository
import io.waves.feed.FeedFetchException
import io.waves.feed.FeedRepository
import io.waves.model.Episode
import io.waves.model.EpisodeId
import io.waves.model.Podcast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * Fetches subscribed feeds' recent episodes and stores them, reporting which episodes are new.
 *
 * An episode is *new* when its guid was not in the library before this refresh AND it was published after the
 * feed's previous successful refresh (minus [lateArrivalSlack], since feeds often appear on the CDN a while after
 * their pubDate). On a feed's first refresh the cutoff is [firstRefreshWindow] ago, so subscribing to a podcast
 * doesn't announce its whole backlog. Episodes without a pubDate are never announced.
 *
 * Feeds are fetched with at most [concurrency] in flight; each has its own [perFeedTimeout] and failures are
 * isolated (reported in [RefreshResult.failures]). Calls are serialized: concurrent refreshes queue up.
 *
 * Every feed checked gets a time to be checked next ([RefreshPlan], kept in [plans]): [refreshDue] fetches only the
 * feeds whose time has come, [refreshAll] every one of them whatever its time.
 */
class FeedRefresher(
    private val feeds: FeedRepository,
    private val library: LibraryRepository,
    private val stateStore: RefreshStateStore = InMemoryRefreshStateStore(),
    /** Complete fetches only, so a recent prefix doesn't prevent a show page from loading its full history. */
    private val fetchLog: FeedFetchLog? = null,
    /** When each feed is next due. In memory by default: every feed is due once per run of the app, then by its plan. */
    private val plans: RefreshPlanStore = InMemoryRefreshPlanStore(),
    private val concurrency: Int = 4,
    private val perFeedTimeout: Duration = 30.seconds,
    private val firstRefreshWindow: Duration = 7.days,
    private val lateArrivalSlack: Duration = 12.hours,
    private val clock: () -> Long = ::currentTimeMillis,
) {
    init {
        require(concurrency >= 1) { "concurrency must be >= 1" }
    }

    private val _status = MutableStateFlow<RefreshStatus>(RefreshStatus.Idle())
    val status: StateFlow<RefreshStatus> = _status.asStateFlow()

    private val mutex = Mutex()

    /**
     * Episodes that were stored for a feed and are missing from a successful, complete, non-empty fetch.
     * Empty or partial fetches report nothing, so unread episodes cannot lose local audio.
     */
    @Volatile
    var onEpisodesAbsent: ((Set<EpisodeId>) -> Unit)? = null

    /** Refreshes every current subscription, due or not (a pull to refresh). */
    suspend fun refreshAll(): RefreshResult = mutex.withLock {
        run(library.subscriptions.first())
    }

    /**
     * Refreshes the subscriptions that are due by their [RefreshPlan]: the ones a new episode is expected from about
     * now, the ones not looked at for a while, and any never checked. With none due, nothing is fetched.
     */
    suspend fun refreshDue(): RefreshResult = mutex.withLock {
        val now = clock()
        val planned = plans.load()
        run(library.subscriptions.first().filter { (planned[it.feedUrl]?.nextCheckAt ?: Long.MIN_VALUE) <= now })
    }

    /** Refreshes one feed (e.g. right after subscribing or on pull-to-refresh in a podcast screen). */
    suspend fun refresh(feedUrl: String): RefreshResult = mutex.withLock {
        val podcast = library.subscriptions.first().firstOrNull { it.feedUrl == feedUrl }
            ?: Podcast(feedUrl = feedUrl, title = feedUrl)
        run(listOf(podcast))
    }

    private suspend fun run(podcasts: List<Podcast>): RefreshResult {
        val startedAt = clock()
        val previous = _status.value.lastResult
        if (podcasts.isEmpty()) return RefreshResult(startedAt, startedAt, 0, emptyList(), emptyList())
        _status.value = RefreshStatus.Refreshing(0, podcasts.size, previous)
        try {
            val semaphore = Semaphore(concurrency)
            val outcomes = coroutineScope {
                podcasts.map { podcast ->
                    async {
                        semaphore.withPermit { refreshOne(podcast) }.also {
                            _status.update { s ->
                                if (s is RefreshStatus.Refreshing) s.copy(done = s.done + 1) else s
                            }
                        }
                    }
                }.awaitAll()
            }
            plan(podcasts, outcomes)
            val result = RefreshResult(
                startedAtEpochMs = startedAt,
                finishedAtEpochMs = clock(),
                total = podcasts.size,
                updates = outcomes.mapNotNull { (it as? Outcome.Ok)?.update },
                failures = outcomes.mapNotNull { (it as? Outcome.Failed)?.failure },
            )
            _status.value = RefreshStatus.Idle(result)
            return result
        } catch (e: Throwable) {
            _status.value = RefreshStatus.Idle(previous)
            throw e
        }
    }

    /**
     * Sets when each of [podcasts] is due next, by how its check went, and forgets the feeds no longer followed.
     * With no answer from any server it is the connection, as far as can be told, not the feeds: they stay due as
     * they were. A feed whose server answered with an error has failed on its own, as has one that got no answer
     * while another feed did.
     *
     * So a feed whose server is gone is tried at every look for as long as it is the only one due, and waits longer
     * each time it fails next to a feed that answers. Counting its lone failures instead would have every feed wait
     * hours after a night on a network that connects nowhere.
     */
    private suspend fun plan(podcasts: List<Podcast>, outcomes: List<Outcome>) {
        val connectionDown = outcomes.all { it is Outcome.Failed && it.unanswered }
        val followed = library.subscriptions.first().mapTo(HashSet()) { it.feedUrl }
        val planned = plans.load().toMutableMap()
        podcasts.forEachIndexed { i, podcast ->
            when (val outcome = outcomes[i]) {
                is Outcome.Ok -> planned[podcast.feedUrl] = FeedPlan(RefreshPlan.nextCheckAt(outcome.publishedAt, outcome.checkedAt))
                is Outcome.Failed -> if (!connectionDown) {
                    val failures = (planned[podcast.feedUrl]?.failures ?: 0) + 1
                    planned[podcast.feedUrl] = FeedPlan(RefreshPlan.retryAt(failures, outcome.attemptedAt), failures)
                }
            }
        }
        plans.save(planned.filterKeys { it in followed })
    }

    private sealed interface Outcome {
        /** [publishedAt]: when the show's newest episodes came out, for its [RefreshPlan]. */
        class Ok(val update: PodcastUpdate?, val checkedAt: Long, val publishedAt: List<Long>) : Outcome

        /** [unanswered]: its server was never heard from (a timeout, no route), which may as well be the connection. */
        class Failed(val failure: FeedFailure, val attemptedAt: Long, val unanswered: Boolean) : Outcome
    }

    private suspend fun refreshOne(podcast: Podcast): Outcome {
        val feedUrl = podcast.feedUrl
        val fetchedAt = clock()
        return try {
            val feed = withTimeoutOrNull(perFeedTimeout) { feeds.fetchLatest(feedUrl) }
                ?: return Outcome.Failed(FeedFailure(feedUrl, "Timed out after $perFeedTimeout"), fetchedAt, unanswered = true)
            val episodes = feed.episodes.map { if (it.podcastFeedUrl == feedUrl) it else it.copy(podcastFeedUrl = feedUrl) }
            val known = if (feed.isComplete) {
                library.episodes(feedUrl).first().mapTo(HashSet()) { it.guid }
            } else {
                episodes.mapNotNullTo(HashSet()) { episode ->
                    episode.guid.takeIf { library.episode(episode.id) != null }
                }
            }
            val last = stateStore.lastRefreshedAt(feedUrl)
            val cutoff = if (last == null) fetchedAt - firstRefreshWindow.inWholeMilliseconds
            else last - lateArrivalSlack.inWholeMilliseconds
            val fresh = newEpisodes(episodes, known, cutoff)

            library.upsertEpisodes(feedUrl, episodes)
            onEpisodesAbsent?.invoke(absentEpisodeIds(feedUrl, known, episodes, feed.isComplete))
            stateStore.setLastRefreshedAt(feedUrl, fetchedAt)
            if (feed.isComplete) fetchLog?.record(feedUrl, fetchedAt)

            val display = mergeMetadata(podcast, feed.podcast)
            if (display != podcast) library.updatePodcastMetadata(display)
            Outcome.Ok(if (fresh.isEmpty()) null else PodcastUpdate(display, fresh), fetchedAt, publishDates(feedUrl, episodes))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The feed repositories wrap what the network threw as the cause; an HTTP error or a feed that doesn't
            // read has none.
            val unanswered = e is FeedFetchException && e.cause != null
            Outcome.Failed(FeedFailure(feedUrl, e.message ?: e::class.simpleName ?: "error"), fetchedAt, unanswered)
        }
    }

    /**
     * When the show's newest episodes came out: as just [fetched], or, from a feed that lists only a few, as stored
     * (which holds the ones it listed before).
     */
    private suspend fun publishDates(feedUrl: String, fetched: List<Episode>): List<Long> {
        val dates = fetched.mapNotNull { it.publishedAtEpochMs }
        return if (dates.size >= ENOUGH_DATES) dates else library.newestPublishDates(feedUrl, ENOUGH_DATES)
    }

    companion object {
        /** Dated episodes in a fetch that tell a show's rhythm without the stored ones: the ten gaps it's read from. */
        private const val ENOUGH_DATES = 11

        /**
         * [stored] updated with what the feed says now. Fields the feed omits keep their stored value, and a
         * title equal to the feed URL (the parser's fallback for a missing `<title>`) is ignored.
         */
        fun mergeMetadata(stored: Podcast, fromFeed: Podcast): Podcast = stored.copy(
            title = fromFeed.title.takeIf { it.isNotBlank() && it != stored.feedUrl } ?: stored.title,
            author = fromFeed.author?.takeIf { it.isNotBlank() } ?: stored.author,
            description = fromFeed.description?.takeIf { it.isNotBlank() } ?: stored.description,
            artworkUrl = fromFeed.artworkUrl?.takeIf { it.isNotBlank() } ?: stored.artworkUrl,
        )

        /**
         * Guids that were stored and are missing from [fetched]. Empty or incomplete fetches return nothing:
         * a feed that hasn't listed all its episodes must not be treated as having removed them.
         */
        fun absentEpisodeIds(
            feedUrl: String,
            knownGuids: Set<String>,
            fetched: List<Episode>,
            isComplete: Boolean = true,
        ): Set<EpisodeId> {
            if (!isComplete || fetched.isEmpty()) return emptySet()
            val stillThere = fetched.mapTo(HashSet()) { it.guid }
            return (knownGuids - stillThere).mapTo(HashSet()) { EpisodeId(feedUrl, it) }
        }

        /** Pure "new episode" rule; [cutoffEpochMs] is exclusive. Result is newest first. */
        fun newEpisodes(fetched: List<Episode>, knownGuids: Set<String>, cutoffEpochMs: Long): List<Episode> =
            fetched
                .asSequence()
                .filter { it.guid !in knownGuids }
                .filter { (it.publishedAtEpochMs ?: Long.MIN_VALUE) > cutoffEpochMs }
                .distinctBy { it.guid }
                .sortedByDescending { it.publishedAtEpochMs }
                .toList()
    }
}
