package io.waves.ui

import io.waves.currentTimeMillis
import io.waves.data.LibraryRepository
import io.waves.download.DownloadInfo
import io.waves.feed.FeedRepository
import io.waves.model.Episode
import io.waves.model.EpisodeId
import io.waves.model.Podcast
import io.waves.offline.PlaybackCacheEntry
import io.waves.offline.offlinePlayableIds
import io.waves.refresh.FeedRefresher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

data class HomeUiState(
    /** Alphabetical. */
    val subscriptions: List<Podcast> = emptyList(),
    /** Subscriptions in shelf order, see [UpNextRanking.orderShelf]; held still as [HomeState] describes. */
    val shelf: List<Podcast> = emptyList(),
    /** Personalised episode list, see [UpNextRanking.rank]. */
    val upNext: List<UpNextItem> = emptyList(),
    /** True once any subscribed show has stored episodes. */
    val hasEpisodes: Boolean = false,
    val loaded: Boolean = false,
    val refreshing: Boolean = false,
    /** Message summarising feeds that failed during the last refresh-all. */
    val error: String? = null,
    /** While true, [upNext] contains only downloaded and fully cached episodes. */
    val offline: Boolean = false,
)

/**
 * Home: a shelf of subscribed shows plus a personalised "Up next" list ranked by [UpNextRanking] (which also
 * carries every unplayed download), with
 * refresh-all (fetch each feed's recent episodes, upsert them: [FeedRefresher.refreshAll]). Refreshes automatically
 * once if subscriptions exist but no episodes are stored yet (e.g. subscriptions that just arrived through sync).
 *
 * While [offline] is true, "Up next" keeps only episodes with a completed download or a fully cached file, and
 * refresh-all does nothing (feeds are fetched again once offline mode is off).
 *
 * The order on screen holds still while the user acts on it (playing, pausing, marking played): rows update in
 * place, new ones slot in at their ranked position and finished ones drop out. The shelf holds still likewise: a
 * show moves only when a new episode of it arrives (to its ranked place then), not for what is listened to
 * meanwhile. [releaseOrder] adopts the fresh ranking of both; it is called while Home is off screen (another tab or
 * screen, the app in the background) and after a refresh.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeState(
    private val library: LibraryRepository,
    private val feeds: FeedRepository,
    private val scope: CoroutineScope,
    private val parallelism: Int = 4,
    private val onLocalChange: () -> Unit = {},
    private val clock: () -> Long = ::currentTimeMillis,
    private val upNextLimit: Int = 50,
    private val offline: StateFlow<Boolean> = MutableStateFlow(false),
    /** Every known download; episodes with one (in any state) are always listed in Up next until played. */
    private val downloads: Flow<List<DownloadInfo>> = flowOf(emptyList()),
    private val playbackCache: Flow<List<PlaybackCacheEntry>> = flowOf(emptyList()),
    /** Whole-file playback cache (listened for a minute), separate from explicit downloads. */
    private val cachedEpisodeIds: Flow<Set<EpisodeId>> = flowOf(emptySet()),
    private val onEpisodesAbsent: (Set<EpisodeId>) -> Unit = {},
    /** Feeds whose episodes are kept off the list; their shows stay on the shelf. */
    private val hiddenFeeds: Flow<Set<String>> = flowOf(emptySet()),
    /**
     * Where ranking and episode bookkeeping run: off the main thread. A refresh lands one show at a time, and
     * re-ranking every episode on each would stutter the pull's spinner.
     */
    private val workContext: CoroutineContext = Dispatchers.Default,
    /**
     * Fetches the feeds for [refreshAll]. The app passes the one its background refresh uses, so a pull also sets
     * when each feed is next due; by default one of this state's own, over [feeds] and [library].
     */
    refresher: FeedRefresher? = null,
) {
    private val refresher = refresher
        ?: FeedRefresher(feeds, library, concurrency = parallelism.coerceAtLeast(1)).also { it.onEpisodesAbsent = onEpisodesAbsent }

    private val refreshing = MutableStateFlow(false)
    private val error = MutableStateFlow<String?>(null)
    private val orderEpoch = MutableStateFlow(0)
    private var shownOrder: List<EpisodeId> = emptyList()
    private var shownShelf: List<ShelfSpot> = emptyList()
    private var shownEpoch = -1

    /**
     * A show's place on the shelf belongs to it as of its newest episode: a newer one makes it a newcomer, which
     * takes its ranked place.
     */
    private data class ShelfSpot(val feedUrl: String, val newestAt: Long?)

    // Data, so a ranking worked out again with the same result isn't taken for a new one (and the rows aren't redrawn).
    private data class Ranked(
        val subscriptions: List<Podcast>,
        val shelf: List<Podcast>,
        /** When each followed show's newest episode came out, by feed URL. */
        val newestAt: Map<String, Long>,
        val upNext: List<UpNextItem>,
        val hasEpisodes: Boolean,
    )

    /**
     * The followed shows, anew only when they change: the library tells of them again with every write to its
     * shows (a refresh updating a feed's description, a sync), and each telling would be ranked again.
     */
    private val subscriptions = library.subscriptions.distinctUntilChanged()

    // By the feeds followed, not the shows as described: a show's new artwork doesn't have every episode read again.
    private val episodesByFeed: Flow<Map<String, List<Episode>>> =
        subscriptions.map { shows -> shows.map { it.feedUrl } }.distinctUntilChanged().flatMapLatest { feedUrls ->
            if (feedUrls.isEmpty()) flowOf(emptyMap())
            else combine(feedUrls.map { url -> library.episodes(url).map { url to it } }) { it.toMap() }
        }

    private val downloadedIds = downloads.map { list -> list.map { it.episodeId }.toSet() }.distinctUntilChanged()

    /** When each download was asked for, which Up next weighs. */
    private val downloadedAt = downloads.map { list -> list.associate { it.episodeId to it.createdAtEpochMs } }.distinctUntilChanged()

    /** Downloaded episodes of shows the user doesn't subscribe to, by show. */
    private val otherDownloads: Flow<Map<Podcast, List<Episode>>> =
        combine(subscriptions.map { subs -> subs.map { it.feedUrl }.toSet() }, downloadedIds) { subscribed, ids ->
            ids.filter { it.feedUrl !in subscribed }.groupBy { it.feedUrl }
        }.distinctUntilChanged().transformLatest { byFeed ->
            val episodes = byFeed.mapValues { (_, ids) -> ids.mapNotNull { library.episode(it) } }.filterValues { it.isNotEmpty() }
            val stored = episodes.keys.associateWith { library.podcast(it) }
            // List them right away; shows missing from the library get their name from the feed afterwards.
            emit(episodes.mapKeys { (url, _) -> stored[url] ?: placeholderShow(url) })
            if (stored.values.any { it == null }) {
                emit(episodes.mapKeys { (url, _) -> stored[url] ?: fetchShow(url) ?: placeholderShow(url) })
            }
        }

    private class Sources(
        val subscriptions: List<Podcast>,
        val episodes: Map<String, List<Episode>>,
        val others: Map<Podcast, List<Episode>>,
        val hidden: Set<String>,
        val followedAt: Map<String, Long>,
    )

    private val sources = combine(subscriptions, episodesByFeed, otherDownloads, hiddenFeeds, library.subscribedAt, ::Sources)

    /**
     * Null while online (every stored episode is eligible). A set while offline: only those ids are listed. Anew
     * only when it changes: a download under way and audio being cached write their progress all the time, and
     * online none of it changes what is listed.
     */
    private val playable: Flow<Set<EpisodeId>?> =
        combine(offline, downloads, playbackCache, cachedEpisodeIds) { off, items, entries, cached ->
            if (!off) null else offlinePlayableIds(items, entries, cached)
        }.distinctUntilChanged()

    private val ranked: StateFlow<Ranked?> =
        combine(sources, library.allProgress, library.history, downloadedAt, playable) { src, progress, history, downloadedAt, playable ->
            val subs = src.subscriptions
            val others = src.others
            val now = clock()
            val byId = progress.associateBy { it.episodeId }
            val subscribed = src.episodes.filterKeys { url -> subs.any { it.feedUrl == url } }
            val listed = (subscribed + others.mapKeys { it.key.feedUrl }).filterKeys { it !in src.hidden }
            val visible = if (playable == null) listed else listed.mapValues { (_, eps) -> eps.filter { it.id in playable } }
            Ranked(
                subscriptions = subs.sortedBy { it.title.lowercase() },
                shelf = UpNextRanking.orderShelf(subs, subscribed, byId, history, now, src.followedAt),
                newestAt = subscribed.mapNotNull { (url, eps) -> eps.mapNotNull { it.publishedAtEpochMs }.maxOrNull()?.let { url to it } }.toMap(),
                upNext = UpNextRanking.rank(subs + others.keys, visible, byId, history, now, limit = upNextLimit,
                    downloaded = downloadedAt.keys, downloadedAt = downloadedAt.filterValues { it > 0 },
                    // Offline, everything that can play is listed: there's nothing else.
                    keep = playable.orEmpty(),
                    allEpisodesByFeed = listed,
                    followedAt = src.followedAt,
                ),
                hasEpisodes = subscribed.values.any { it.isNotEmpty() },
            )
        }.flowOn(workContext).stateIn(scope, SharingStarted.Eagerly, null)

    val state: StateFlow<HomeUiState> =
        combine(ranked, refreshing, error, offline, orderEpoch) { r, refreshing, e, off, epoch ->
            val fresh = r?.upNext.orEmpty()
            val held = r != null && epoch == shownEpoch
            val upNext = if (held) keepOrder(fresh, shownOrder) { it.row.episode.id } else fresh
            val spot = { show: Podcast -> ShelfSpot(show.feedUrl, r?.newestAt?.get(show.feedUrl)) }
            val shelf = r?.shelf.orEmpty().let { if (held) keepOrder(it, shownShelf, spot) else it }
            if (r != null) {
                shownOrder = upNext.map { it.row.episode.id }
                shownShelf = shelf.map(spot)
                shownEpoch = epoch
            }
            HomeUiState(
                subscriptions = r?.subscriptions.orEmpty(),
                shelf = shelf,
                upNext = upNext,
                hasEpisodes = r?.hasEpisodes == true,
                loaded = r != null,
                refreshing = refreshing,
                error = e,
                offline = off,
            )
        }.stateIn(scope, SharingStarted.Eagerly, HomeUiState(offline = offline.value))

    init {
        scope.launch {
            val first = ranked.first { it != null }!!
            if (!offline.value && first.subscriptions.isNotEmpty() && !first.hasEpisodes) refreshAll()
        }
    }

    /** Re-sorts Up next and the shelf by the current ranking. */
    fun releaseOrder() {
        orderEpoch.value++
    }

    fun refreshAll() {
        if (offline.value || refreshing.value) return
        refreshing.value = true
        error.value = null
        scope.launch {
            try {
                val result = withContext(workContext) { refresher.refreshAll() }
                if (result.failures.isNotEmpty()) {
                    val titles = library.subscriptions.first().associate { it.feedUrl to it.title }
                    error.value = "Couldn't refresh: " + result.failures.joinToString(", ") { titles[it.feedUrl] ?: it.feedUrl }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error.value = "Couldn't refresh: " + (e.message ?: e::class.simpleName ?: "error")
            } finally {
                refreshing.value = false
                releaseOrder()
            }
        }
    }

    /** The show as its feed describes it, remembered in the library; null offline or when the feed can't be fetched. */
    private suspend fun fetchShow(feedUrl: String): Podcast? = if (offline.value) null else try {
        feeds.fetchLatest(feedUrl).podcast.copy(feedUrl = feedUrl).also { library.rememberPodcast(it) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /** A show known only by its feed URL, named from listening history when it was played before. */
    private suspend fun placeholderShow(feedUrl: String): Podcast {
        val title = library.history.first().firstOrNull { it.episodeId.feedUrl == feedUrl }?.podcastTitle
        return Podcast(feedUrl, title.orEmpty())
    }

    fun clearError() { error.value = null }
}

/** [fresh] in the order of [shown] (by [key]); the ones not shown before take their ranked index. */
internal fun <T : Any, K> keepOrder(fresh: List<T>, shown: List<K>, key: (T) -> K): List<T> {
    val byKey = fresh.associateBy(key)
    val result = shown.mapNotNullTo(ArrayList(fresh.size)) { byKey[it] }
    val kept = shown.toSet()
    fresh.forEachIndexed { index, item ->
        if (key(item) !in kept) result.add(index.coerceAtMost(result.size), item)
    }
    return result
}
