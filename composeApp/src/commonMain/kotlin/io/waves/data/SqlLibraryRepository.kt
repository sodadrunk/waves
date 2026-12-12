package io.waves.data

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOneOrNull
import app.cash.sqldelight.db.SqlDriver
import io.waves.currentTimeMillis
import io.waves.data.db.WavesDatabase
import io.waves.model.Episode
import io.waves.model.EpisodeId
import io.waves.model.HistoryEntry
import io.waves.model.PlaybackProgress
import io.waves.model.Podcast
import io.waves.sync.HistoryRemoval
import io.waves.sync.ListeningRecord
import io.waves.sync.ShowSettingsRecord
import io.waves.sync.SubscriptionRecord
import io.waves.sync.SyncMerge
import io.waves.sync.SyncState
import io.waves.youtube.YoutubeUrls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import io.waves.data.db.Episode as EpisodeRow
import io.waves.data.db.History as HistoryRow
import io.waves.data.db.Progress as ProgressRow

/**
 * SQLDelight-backed [LibraryRepository]. The [driver] must already have the schema created
 * (use [WavesDatabase.Schema] / the platform `createLibraryRepository` factories).
 */
class SqlLibraryRepository(
    /** The underlying driver, exposed so other stores (e.g. downloads) share this connection. */
    val driver: SqlDriver,
    private val ioContext: CoroutineContext = Dispatchers.IO,
    /**
     * Feeds that only ever list their newest few episodes (a YouTube live archive), so the older ones stored here
     * are the archive. A followed one's episodes go out with sync ([SyncState.archive]).
     */
    private val archivedFeed: (String) -> Boolean = YoutubeUrls::isLiveArchive,
    private val clock: () -> Long = ::currentTimeMillis,
) : LibraryRepository {

    private val db = WavesDatabase(driver)
    private val podcasts = db.podcastQueries
    private val episodesQ = db.episodeQueries
    private val progressQ = db.progressQueries
    private val historyQ = db.historyQueries
    private val settings = db.settingQueries

    /**
     * Serializes write transactions. The desktop JDBC driver uses one SQLite connection per thread, and two
     * concurrent read-then-write transactions on different connections fail with SQLITE_BUSY (lock upgrade
     * deadlock, which SQLite reports immediately instead of waiting).
     */
    private val writeLock = Mutex()

    private suspend fun <T> write(block: () -> T): T = writeLock.withLock { withContext(ioContext) { block() } }

    override val subscriptions: Flow<List<Podcast>> =
        podcasts.subscribed(::podcastFromColumns).asFlow().mapToList(ioContext)

    override val subscribedAt: Flow<Map<String, Long>> =
        podcasts.subscribed { feedUrl, _, _, _, _, _, _, updatedAt -> feedUrl to updatedAt }.asFlow().mapToList(ioContext)
            .map { rows -> rows.mapNotNull { (feedUrl, at) -> at?.let { feedUrl to it } }.toMap() }
            // The podcast table is written with every feed's metadata, which changes none of this.
            .distinctUntilChanged()

    /**
     * How many times each feed's episodes have been written (rows added or changed), by feed URL. [episodes] reads a
     * feed again when its count moves. SQLDelight's own notifications are per table: with those, one feed's refresh
     * had every show on screen read all its episodes again, Home's whole library for each feed checked.
     */
    private val episodeWrites = MutableStateFlow<Map<String, Int>>(emptyMap())

    private fun episodesWritten(feedUrls: Collection<String>) {
        if (feedUrls.isEmpty()) return
        episodeWrites.update { counts -> counts + feedUrls.associateWith { (counts[it] ?: 0) + 1 } }
    }

    override fun episodes(feedUrl: String): Flow<List<Episode>> =
        episodeWrites.map { it[feedUrl] ?: 0 }.distinctUntilChanged()
            .map { withContext(ioContext) { episodesQ.byFeed(feedUrl).executeAsList().map { it.toModel() } } }

    override suspend fun newestPublishDates(feedUrl: String, limit: Int): List<Long> = withContext(ioContext) {
        episodesQ.newestDates(feedUrl, limit.toLong()).executeAsList()
    }

    override fun progress(episodeId: EpisodeId): Flow<PlaybackProgress?> =
        progressQ.byId(episodeId.feedUrl, episodeId.guid).asFlow().mapToOneOrNull(ioContext).map { it?.toModel() }

    override val allProgress: Flow<List<PlaybackProgress>> =
        progressQ.all().asFlow().mapToList(ioContext).mapList { it.toModel() }

    override val history: Flow<List<HistoryEntry>> =
        historyQ.all().asFlow().mapToList(ioContext).mapList { it.toModel() }

    override val showSettings: Flow<Map<String, ShowSettingsRecord>> =
        setting(SHOW_SETTINGS_KEY).map { decodeShowSettings(it).associateBy { r -> r.feedUrl } }

    /**
     * What is stored under [key], anew only when it changes. The settings table tells of every write to it, whatever
     * the key, and one is written each second an episode plays (where it has got to, should the app be killed):
     * without this, everything that watches a setting would work it all out again each second.
     */
    private fun setting(key: String): Flow<String?> =
        settings.get(key).asFlow().mapToOneOrNull(ioContext).distinctUntilChanged()

    override suspend fun setShowSettings(record: ShowSettingsRecord) = write {
        settings.transaction { putShowSettings(listOf(record), force = true) }
    }

    /** Stores [records] over the stored ones, each only if it wins under [SyncMerge.supersedes] unless [force]d. */
    private fun putShowSettings(records: List<ShowSettingsRecord>, force: Boolean) {
        if (records.isEmpty()) return
        val stored = decodeShowSettings(settings.get(SHOW_SETTINGS_KEY).executeAsOneOrNull()).associateBy { it.feedUrl }.toMutableMap()
        for (r in records) {
            val old = stored[r.feedUrl]
            if (force || old == null || SyncMerge.supersedes(r, old)) stored[r.feedUrl] = r
        }
        putIfChanged(SHOW_SETTINGS_KEY, showSettingsJson.encodeToString(showSettingsSerializer, stored.values.sortedBy { it.feedUrl }))
    }

    /** Stores [value] under [key] unless it is there already: a write wakes everything that watches the settings. */
    private fun putIfChanged(key: String, value: String) {
        if (settings.get(key).executeAsOneOrNull() != value) settings.put(key, value)
    }

    override val listening: Flow<List<ListeningRecord>> =
        setting(LISTENING_KEY).map { decodeListening(it) }

    override suspend fun addListening(deviceId: String, day: String, ms: Long) {
        if (ms <= 0) return
        write {
            settings.transaction {
                val stored = decodeListening(settings.get(LISTENING_KEY).executeAsOneOrNull())
                val before = stored.firstOrNull { it.deviceId == deviceId && it.day == day }?.listenedMs ?: 0L
                putListening(stored + ListeningRecord(deviceId, day, before + ms))
            }
        }
    }

    private fun putListening(records: List<ListeningRecord>) {
        putIfChanged(LISTENING_KEY, showSettingsJson.encodeToString(listeningSerializer, SyncMerge.mergeListening(records)))
    }

    override suspend fun subscribe(podcast: Podcast) = write {
        podcasts.upsertPodcast(podcast, subscribed = true, updatedAt = clock())
    }

    override suspend fun updatePodcastMetadata(podcast: Podcast) = write {
        podcasts.updateMetadata(
            title = podcast.title,
            author = podcast.author,
            description = podcast.description,
            artworkUrl = podcast.artworkUrl,
            appleId = podcast.appleId,
            feedUrl = podcast.feedUrl,
        )
    }

    override suspend fun rememberPodcast(podcast: Podcast) = write {
        podcasts.transaction {
            val row = podcasts.byFeedUrl(podcast.feedUrl).executeAsOneOrNull()
            when {
                row == null -> podcasts.insertUnsubscribedIfAbsent(
                    podcast.feedUrl, podcast.title, podcast.author, podcast.description, podcast.artworkUrl, podcast.appleId,
                )
                row.subscribed == 0L -> podcasts.updateMetadata(
                    title = podcast.title.ifBlank { row.title },
                    author = podcast.author ?: row.author,
                    description = podcast.description ?: row.description,
                    artworkUrl = podcast.artworkUrl ?: row.artworkUrl,
                    appleId = podcast.appleId,
                    feedUrl = podcast.feedUrl,
                )
            }
        }
    }

    override suspend fun podcast(feedUrl: String): Podcast? = withContext(ioContext) {
        podcasts.byFeedUrl(feedUrl, ::podcastFromColumns).executeAsOneOrNull()
    }

    override suspend fun unsubscribe(feedUrl: String) = write {
        // Keep the row as a tombstone so the unsubscribe propagates through sync.
        podcasts.markUnsubscribed(updatedAt = clock(), feedUrl = feedUrl)
    }

    override suspend fun upsertEpisodes(feedUrl: String, episodes: List<Episode>) {
        if (episodes.isEmpty()) return
        write {
            val changed = episodesQ.transactionWithResult {
                // Rows that already say the same are left alone: most refreshes bring nothing new, and nothing
                // written means nothing read again by the screens showing the feed.
                val stored: (String) -> EpisodeRow? = if (episodes.size > POINT_LOOKUPS_AT_MOST) {
                    episodesQ.byFeed(feedUrl).executeAsList().associateBy { it.guid }::get
                } else {
                    { guid -> episodesQ.byId(feedUrl, guid).executeAsOneOrNull() }
                }
                var changed = false
                for (e in episodes) {
                    if (stored(e.guid)?.holds(e) == true) continue
                    episodesQ.upsert(
                        feedUrl, e.guid, e.title, e.audioUrl, e.publishedAtEpochMs,
                        e.durationSeconds, e.description, e.artworkUrl,
                    )
                    changed = true
                }
                changed
            }
            // Told of in here: a caller cancelled meanwhile gets no further than this block, with its rows stored.
            if (changed) episodesWritten(listOf(feedUrl))
        }
    }

    override suspend fun episode(episodeId: EpisodeId): Episode? = withContext(ioContext) {
        episodesQ.byId(episodeId.feedUrl, episodeId.guid).executeAsOneOrNull()?.toModel()
    }

    override suspend fun saveProgress(progress: PlaybackProgress) = write {
        progressQ.insertProgress(progress)
    }

    override suspend fun addHistory(entry: HistoryEntry) = write {
        historyQ.insertHistory(entry)
    }

    override val historyRemovals: Flow<List<HistoryRemoval>> =
        setting(HISTORY_REMOVED_KEY).map { decodeHistoryRemoved(it) }

    override suspend fun removeFromHistory(episodeId: EpisodeId, atEpochMs: Long) = write {
        db.transaction { applyHistoryRemovals(listOf(HistoryRemoval(episodeId, atEpochMs))) }
    }

    /** Records [removals] with those kept, and deletes the sessions they take out. In a transaction. */
    private fun applyHistoryRemovals(removals: List<HistoryRemoval>): List<HistoryRemoval> {
        val stored = decodeHistoryRemoved(settings.get(HISTORY_REMOVED_KEY).executeAsOneOrNull())
        if (removals.isEmpty()) return stored
        val merged = SyncMerge.mergeHistoryRemovals(stored + removals)
        if (merged != stored) settings.put(HISTORY_REMOVED_KEY, showSettingsJson.encodeToString(historyRemovedSerializer, merged))
        for (r in removals) historyQ.deleteEpisodeUpTo(r.episodeId.feedUrl, r.episodeId.guid, r.removedAtEpochMs)
        return merged
    }

    override suspend fun exportSyncState(): SyncState = withContext(ioContext) {
        db.transactionWithResult {
            SyncState(
                subscriptions = podcasts.subscriptionRecords { feedUrl, title, author, description, artworkUrl, appleId, subscribed, updatedAt ->
                    SubscriptionRecord(
                        podcast = Podcast(feedUrl, title, author, description, artworkUrl, appleId),
                        subscribed = subscribed != 0L,
                        updatedAtEpochMs = updatedAt ?: 0L,
                    )
                }.executeAsList(),
                progress = progressQ.all().executeAsList().map { it.toModel() },
                history = historyQ.all().executeAsList().map { it.toModel() },
                archive = podcasts.subscribed(::podcastFromColumns).executeAsList()
                    .filter { archivedFeed(it.feedUrl) }
                    .flatMap { p -> episodesQ.byFeed(p.feedUrl).executeAsList().map { it.toModel() } },
                showSettings = decodeShowSettings(settings.get(SHOW_SETTINGS_KEY).executeAsOneOrNull()),
                listening = decodeListening(settings.get(LISTENING_KEY).executeAsOneOrNull()),
                historyRemoved = decodeHistoryRemoved(settings.get(HISTORY_REMOVED_KEY).executeAsOneOrNull()),
            )
        }
    }

    /**
     * Merges [state] into local data (deleting only history another device removed): subscriptions and progress are applied per key only if
     * they win under [SyncMerge.supersedes] (the same order the sync merge uses), history is unioned, less what
     * was removed from it.
     * Runs in one transaction, so a concurrent local write either lands before (and is compared against)
     * or after (and is kept as is).
     */
    override suspend fun importSyncState(state: SyncState) = write {
        episodesWritten(db.transactionWithResult { import(state) })
    }

    /** [importSyncState]'s work, in its transaction. Returns the feeds whose episodes it added to or changed. */
    private fun import(state: SyncState): Set<String> {
        for (record in state.subscriptions) {
            val row = podcasts.byFeedUrl(record.podcast.feedUrl).executeAsOneOrNull()
            if (row == null) {
                podcasts.upsertPodcast(record.podcast, record.subscribed, record.updatedAtEpochMs)
                continue
            }
            val local = Podcast(row.feedUrl, row.title, row.author, row.description, row.artworkUrl, row.appleId)
            // A podcast row without subscriptionUpdatedAt has no subscription history, so anything wins.
            val stored = row.subscriptionUpdatedAt?.let { SubscriptionRecord(local, row.subscribed != 0L, it) }
            // Metadata comes from each device's own feed refresh: keep ours, only filling blanks.
            val metadata = SyncMerge.keepLocalMetadata(local, record.podcast)
            if (stored == null || SyncMerge.supersedes(record, stored)) {
                podcasts.upsertPodcast(metadata, record.subscribed, record.updatedAtEpochMs)
            } else if (metadata != local) {
                podcasts.upsertPodcast(metadata, row.subscribed != 0L, stored.updatedAtEpochMs)
            }
        }
        for (incoming in state.progress) {
            val stored = progressQ.byId(incoming.episodeId.feedUrl, incoming.episodeId.guid).executeAsOneOrNull()?.toModel()
            if (stored == null || SyncMerge.supersedes(incoming, stored)) progressQ.putProgress(incoming)
        }
        // What another device removed goes here too, and no copy of it comes back in.
        val removed = applyHistoryRemovals(state.historyRemoved)
        // Only the sessions not stored yet: history comes whole with every sync, and a write has it read again.
        val known = historyQ.all().executeAsList().mapTo(HashSet()) { Session(it.feedUrl, it.guid, it.playedAt, it.deviceId) }
        SyncMerge.withoutRemoved(state.history, removed).forEach { entry ->
            val session = Session(entry.episodeId.feedUrl, entry.episodeId.guid, entry.playedAtEpochMs, entry.deviceId)
            if (known.add(session)) historyQ.insertHistory(entry)
        }
        putShowSettings(state.showSettings, force = false)
        if (state.listening.isNotEmpty()) {
            putListening(decodeListening(settings.get(LISTENING_KEY).executeAsOneOrNull()) + state.listening)
        }
        // Only what is missing is written: the archive comes whole with every sync, mostly as stored already.
        val feedsWritten = HashSet<String>()
        for ((feedUrl, incoming) in state.archive.filter { archivedFeed(it.podcastFeedUrl) }.groupBy { it.podcastFeedUrl }) {
            val lengths = HashMap<String, Long?>()
            episodesQ.lengthsByFeed(feedUrl).executeAsList().associateTo(lengths) { it.guid to it.durationSeconds }
            for (e in incoming) {
                when {
                    e.guid !in lengths -> episodesQ.insertIfAbsent(
                        feedUrl, e.guid, e.title, e.audioUrl, e.publishedAtEpochMs,
                        e.durationSeconds, e.description, e.artworkUrl,
                    )
                    lengths[e.guid] == null && e.durationSeconds != null -> episodesQ.fillDuration(e.durationSeconds, feedUrl, e.guid)
                    else -> continue
                }
                lengths[e.guid] = e.durationSeconds
                feedsWritten += feedUrl
            }
        }
        return feedsWritten
    }

    /** Stable per-install identifier (random UUID generated on first call and persisted). */
    @OptIn(ExperimentalUuidApi::class)
    suspend fun deviceId(): String = write {
        settings.transactionWithResult {
            settings.insertIfAbsent(DEVICE_ID_KEY, Uuid.random().toString())
            settings.get(DEVICE_ID_KEY).executeAsOne()
        }
    }

    private fun io.waves.data.db.PodcastQueries.upsertPodcast(p: Podcast, subscribed: Boolean, updatedAt: Long) =
        upsert(p.feedUrl, p.title, p.author, p.description, p.artworkUrl, p.appleId, if (subscribed) 1L else 0L, updatedAt)

    /** Last-writer-wins: overwrite only when the incoming update is at least as new as the stored one. */
    private fun io.waves.data.db.ProgressQueries.insertProgress(p: PlaybackProgress) = transaction {
        val stored = storedUpdatedAt(p.episodeId.feedUrl, p.episodeId.guid).executeAsOneOrNull()
        if (stored == null || p.updatedAtEpochMs >= stored) putProgress(p)
    }

    private fun io.waves.data.db.ProgressQueries.putProgress(p: PlaybackProgress) = put(
        p.episodeId.feedUrl, p.episodeId.guid, p.positionMs, p.durationMs,
        if (p.completed) 1L else 0L, p.updatedAtEpochMs,
    )

    private fun io.waves.data.db.HistoryQueries.insertHistory(h: HistoryEntry) =
        insertIgnore(h.episodeId.feedUrl, h.episodeId.guid, h.episodeTitle, h.podcastTitle, h.playedAtEpochMs, h.deviceId)

    companion object {
        const val DEVICE_ID_KEY = "deviceId"
        const val SHOW_SETTINGS_KEY = "showSettings"
        const val LISTENING_KEY = "listening"
        const val HISTORY_REMOVED_KEY = "historyRemoved"

        private val showSettingsJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        private val showSettingsSerializer = kotlinx.serialization.builtins.ListSerializer(ShowSettingsRecord.serializer())

        private val listeningSerializer = kotlinx.serialization.builtins.ListSerializer(ListeningRecord.serializer())

        private val historyRemovedSerializer = kotlinx.serialization.builtins.ListSerializer(HistoryRemoval.serializer())

        private fun decodeHistoryRemoved(value: String?): List<HistoryRemoval> =
            value?.let { runCatching { showSettingsJson.decodeFromString(historyRemovedSerializer, it) }.getOrNull() }.orEmpty()

        private fun decodeListening(value: String?): List<ListeningRecord> =
            value?.let { runCatching { showSettingsJson.decodeFromString(listeningSerializer, it) }.getOrNull() }.orEmpty()

        private fun decodeShowSettings(value: String?): List<ShowSettingsRecord> =
            value?.let { runCatching { showSettingsJson.decodeFromString(showSettingsSerializer, it) }.getOrNull() }.orEmpty()
    }
}

private fun <T, R> Flow<List<T>>.mapList(transform: (T) -> R): Flow<List<R>> = map { it.map(transform) }

/** What makes a listening session one and the same (the history table's unique key). */
private data class Session(val feedUrl: String, val guid: String, val playedAt: Long, val deviceId: String)

/** Up to this many episodes are compared with the stored ones by looking each up; more, by reading the feed's once. */
private const val POINT_LOOKUPS_AT_MOST = 40

/** Whether storing [e] over this row would change nothing (an episode without a length keeps the stored one). */
private fun EpisodeRow.holds(e: Episode): Boolean =
    title == e.title && audioUrl == e.audioUrl && publishedAt == e.publishedAtEpochMs &&
        (e.durationSeconds == null || durationSeconds == e.durationSeconds) &&
        description == e.description && artworkUrl == e.artworkUrl

@Suppress("UNUSED_PARAMETER")
private fun podcastFromColumns(
    feedUrl: String, title: String, author: String?, description: String?, artworkUrl: String?,
    appleId: Long?, subscribed: Long, subscriptionUpdatedAt: Long?,
) = Podcast(feedUrl, title, author, description, artworkUrl, appleId)

private fun EpisodeRow.toModel() = Episode(
    guid = guid, podcastFeedUrl = feedUrl, title = title, audioUrl = audioUrl,
    publishedAtEpochMs = publishedAt, durationSeconds = durationSeconds,
    description = description, artworkUrl = artworkUrl,
)

private fun ProgressRow.toModel() = PlaybackProgress(
    episodeId = EpisodeId(feedUrl, guid), positionMs = positionMs, durationMs = durationMs,
    completed = completed != 0L, updatedAtEpochMs = updatedAt,
)

private fun HistoryRow.toModel() = HistoryEntry(
    episodeId = EpisodeId(feedUrl, guid), episodeTitle = episodeTitle, podcastTitle = podcastTitle,
    playedAtEpochMs = playedAt, deviceId = deviceId,
)
