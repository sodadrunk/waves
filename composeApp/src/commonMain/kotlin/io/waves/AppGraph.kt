package io.waves

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.cache.HttpCache
import io.ktor.client.plugins.cache.storage.CacheStorage
import io.waves.data.EpisodeCaching
import io.waves.data.SettingsStore
import io.waves.data.SqlArtworkColorStore
import io.waves.data.SqlFeedFetchLog
import io.waves.data.SqlLibraryRepository
import io.waves.data.SqlPlaybackSessionStore
import io.waves.data.SqlDirectoryCacheStore
import io.waves.data.SqlDigestStore
import io.waves.data.SqlRefreshPlanStore
import io.waves.data.SqlSettingsStore
import io.waves.download.DownloadManager
import io.waves.download.PlaybackCache as ListeningCache
import io.waves.model.EpisodeId
import io.waves.net.ResponseCache
import io.waves.offline.HistoryMediaPurge
import io.waves.offline.LocalMediaCleaner
import io.waves.offline.PlaybackCache
import io.waves.offline.SqlPlaybackCache
import io.waves.youtube.YoutubeChannels
import io.waves.youtube.YoutubeFeedRepository
import io.waves.youtube.YoutubeUrls
import io.waves.player.AudioPlayer
import io.waves.refresh.FeedRefresher
import io.waves.refresh.InMemoryRefreshStateStore
import io.waves.refresh.NewEpisodeAnnouncer
import io.waves.refresh.RefreshNotifier
import io.waves.refresh.RefreshResult
import io.waves.refresh.RefreshStateStore
import io.waves.search.ApplePodcastDirectory
import io.waves.search.CachingPodcastDirectory
import io.waves.sync.DefaultSyncService
import io.waves.sync.DriveCloudStore
import io.waves.sync.GoogleAuth
import io.waves.sync.RateLimitedSyncService
import io.waves.sync.SyncScheduler
import io.waves.ui.AppDependencies
import io.waves.update.GitHubReleases
import io.waves.update.UpdateInstaller
import io.waves.ui.AppState
import io.waves.ui.STARTUP_SETTLE_MS
import io.waves.ui.STARTUP_WAIT_MS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Shared Ktor setup for the one per-process [HttpClient]; the platform supplies the engine and [httpCache]
 * (on-disk, so feeds are revalidated with ETag / If-Modified-Since by both the UI and background refresh).
 * Only publicly cacheable responses are stored; private ones (Google Drive / OAuth) are never cached.
 */
fun HttpClientConfig<*>.wavesDefaults(httpCache: CacheStorage? = null) {
    followRedirects = true
    expectSuccess = false // callers inspect status codes themselves
    install(HttpTimeout) {
        connectTimeoutMillis = 15_000
        socketTimeoutMillis = 30_000
        requestTimeoutMillis = 120_000 // large feeds on slow networks
    }
    if (httpCache != null) {
        install(HttpCache) {
            publicStorage(httpCache)
            privateStorage(CacheStorage.Disabled)
        }
    }
}

/** What the UI needs once the graph is ready: the dependencies and the process-wide state holders. */
class AppSession(val deps: AppDependencies, val state: AppState)

/**
 * Composition root shared by Android and desktop: built once per process from the platform pieces.
 *
 * Local changes reach the sync scheduler only through [AppDependencies.onLocalChange] (the UI calls it after
 * every write to subscriptions, progress and history). [SyncScheduler.watchLibrary] is deliberately not used:
 * it would fire for the same writes a second time and additionally after every import done by sync itself.
 */
class AppGraph(
    val http: HttpClient,
    val library: SqlLibraryRepository,
    /** Offline downloads, sharing [library]'s database connection. */
    val downloads: DownloadManager,
    /** The platform player, already wrapped in a DownloadAwareAudioPlayer. */
    val player: AudioPlayer,
    val auth: GoogleAuth,
    val appScope: CoroutineScope,
    /** Null where the app can't update itself. */
    private val updateInstaller: UpdateInstaller? = null,
    private val closeResources: () -> Unit = {},
    /** Per-device preferences, stored in [library]'s database (read once, synchronously, on construction). */
    val settings: SettingsStore = SqlSettingsStore(library.driver),
    /** Streamed audio. Android passes one that also deletes ExoPlayer cache bytes. */
    val playbackCache: PlaybackCache = SqlPlaybackCache(library.driver),
    /** Whether the Internet is reachable, from the platform's detector (`androidOnline` / `desktopOnline`). */
    online: StateFlow<Boolean> = MutableStateFlow(true),
    /** Whether the connection is Wi-Fi or a cable rather than mobile data (`androidUnmetered`); always on a Mac. */
    private val unmetered: StateFlow<Boolean> = MutableStateFlow(true),
    /** Where [ResponseCache] keeps responses; null leaves it off. */
    private val responseCacheDir: String? = null,
    /** When each feed was last refreshed, which decides what counts as a new episode. The platform's, kept on disk. */
    refreshState: RefreshStateStore = InMemoryRefreshStateStore(),
    /** Shows this device's "new episodes" notifications; null where there are none. */
    notifier: RefreshNotifier? = null,
    /** Whether someone is at the device ([NewEpisodeAnnouncer]); where a focused window says so already, always. */
    attended: () -> Boolean = { true },
) {
    val directory = CachingPodcastDirectory(ApplePodcastDirectory(http), SqlDirectoryCacheStore(library.driver))
    val youtube = YoutubeChannels(http)
    val feeds = YoutubeFeedRepository(http)
    val sync = RateLimitedSyncService(DefaultSyncService(library, DriveCloudStore(http, auth)))
    /**
     * Offline mode, entered and left with the connection: Home lists only downloaded and fully cached episodes,
     * feed refresh and sync wait, and local audio is not cleaned up automatically.
     */
    val offline: StateFlow<Boolean> = online.map { !it }.stateIn(appScope, SharingStarted.Eagerly, !online.value)
    private val activeEpisode = player.state
        .map { playback -> playback.episode?.id?.takeUnless { playback.isEnded } }
        .stateIn(
            appScope, SharingStarted.Eagerly,
            player.state.value.episode?.id?.takeUnless { player.state.value.isEnded },
        )
    /** Drops cached audio and downloads of episodes that left a feed, except while offline. */
    val cleaner = LocalMediaCleaner(
        downloads = downloads,
        cache = playbackCache,
        offline = offline,
        activeEpisode = activeEpisode,
        scope = appScope,
    )
    /** Keeps this device's audio to the episodes in the history: removed ones lose theirs, and orphans are swept. */
    val historyMedia = HistoryMediaPurge(
        history = library.history,
        removals = library.historyRemovals,
        downloads = downloads,
        cache = playbackCache,
        activeEpisode = activeEpisode,
        offline = offline,
        scope = appScope,
    )
    val scheduler = SyncScheduler(
        sync, auth, appScope,
        enabled = combine(settings.settings, offline) { s, off -> s.syncEnabled && !off },
    )

    /**
     * Fetches followed feeds for the background refresh and for Home's pull alike, each feed when it is due
     * ([io.waves.refresh.RefreshPlan]); episodes a feed no longer lists go to [noteEpisodesAbsent].
     */
    val refresher = FeedRefresher(
        feeds, library, refreshState,
        fetchLog = SqlFeedFetchLog(library.driver),
        plans = SqlRefreshPlanStore(library.driver),
    ).also { it.onEpisodesAbsent = ::noteEpisodesAbsent }

    /** Tells of the new episodes a background refresh finds, as Settings says. */
    val newEpisodes = NewEpisodeAnnouncer(
        library, { settings.settings.value }, notifier, SqlDigestStore(library.driver), attended = attended,
    )

    /**
     * Feed refresh reports episodes a non-empty fetch no longer lists. A live archive's feed only lists its newest
     * streams, so one leaving it is still in the archive: its download stays.
     */
    fun noteEpisodesAbsent(ids: Set<EpisodeId>) =
        cleaner.noteRemoved(ids.filterTo(HashSet()) { !YoutubeUrls.isLiveArchive(it.feedUrl) })

    private val _session = MutableStateFlow<AppSession?>(null)
    /** Null until the device id has been read from the database (a few ms after [start]). */
    val session: StateFlow<AppSession?> = _session.asStateFlow()

    private var started = false

    /** Call once, on the main thread. */
    fun start() {
        if (started) return
        started = true
        responseCacheDir?.let { dir -> appScope.launch(Dispatchers.Default) { ResponseCache.install(dir) } }
        cleaner.start()
        historyMedia.start()
        scheduler.start()
        // Whole-file cache after a minute of listening. Its eviction waits while offline.
        ListeningCache(
            player.state, downloads, appScope, enabled = offline.map { !it },
            allowed = combine(settings.settings, unmetered) { s, wifi ->
                when (s.episodeCaching) {
                    EpisodeCaching.AnyNetwork -> true
                    EpisodeCaching.WifiOnly -> wifi
                    EpisodeCaching.Never -> false
                }
            },
        ).start()
        appScope.launch {
            val deps = AppDependencies(
                directory = directory,
                youtube = youtube,
                feeds = feeds,
                library = library,
                player = player,
                auth = auth,
                sync = sync,
                deviceId = library.deviceId(),
                onLocalChange = scheduler::requestSync,
                appScope = appScope,
                downloads = downloads,
                settings = settings,
                playbackSession = SqlPlaybackSessionStore(library.driver),
                artworkColors = SqlArtworkColorStore(library.driver),
                feedFetches = SqlFeedFetchLog(library.driver),
                releases = updateInstaller?.let { GitHubReleases(http) },
                updateInstaller = updateInstaller,
                playbackCache = playbackCache,
                onEpisodesAbsent = ::noteEpisodesAbsent,
                offline = offline,
                refresher = refresher,
                newEpisodes = newEpisodes,
            )
            _session.value = AppSession(deps, AppState(deps, appScope))
        }
    }

    /** App returned to the foreground. */
    fun onForeground() {
        scheduler.onResume()
        refreshDueFeeds()
    }

    /**
     * The app is in front of its user: fetches the feeds that are due, so Home is up to date without a pull. Waits
     * for Home to have its rows up first (a cold start has the screen to put up). What it finds is told of like any
     * look's ([lookForNewEpisodes]): not while Home is showing it, but on another screen it is news.
     */
    fun refreshDueFeeds() {
        appScope.launch {
            val home = session.filterNotNull().first().state.home
            withTimeoutOrNull(STARTUP_WAIT_MS) { home.state.first { it.loaded } }
            delay(STARTUP_SETTLE_MS)
            if (offline.value) return@launch
            try {
                lookForNewEpisodes()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Each feed's failure is its own; anything else waits for the next look.
            }
        }
    }

    /**
     * A look for new episodes: fetches the feeds that are due and tells of what they bring as Settings says
     * ([newEpisodes]; also with nothing new, since the day's summary goes out from there). It runs in the app's
     * scope, to its end: a caller cancelled part way (WorkManager stopping its worker) doesn't leave episodes
     * stored, and so no longer new, that were never told of.
     */
    suspend fun lookForNewEpisodes(): RefreshResult = appScope.async(Dispatchers.Default) {
        val result = refresher.refreshDue()
        try {
            newEpisodes.announce(result.updates)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The episodes are stored and on Home; only their notification is lost.
        }
        result
    }.await()

    /** App went to the background: Home re-sorts now, while nobody is looking, rather than on return. */
    fun onBackground() {
        _session.value?.state?.home?.releaseOrder()
    }

    /** App went to the background (or is closing): persist the playback position. */
    suspend fun saveProgress() {
        _session.value?.state?.playback?.saveNow()
    }

    /** Desktop exit: save, stop background work, release the player and close resources. */
    suspend fun shutdown() {
        runCatching { _session.value?.state?.playback?.onShutdown() }
        scheduler.stop()
        runCatching { player.release() }
        appScope.cancel()
        runCatching { http.close() }
        runCatching { closeResources() }
    }
}
