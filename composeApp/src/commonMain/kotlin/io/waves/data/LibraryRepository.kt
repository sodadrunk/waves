package io.waves.data

import io.waves.model.Episode
import io.waves.model.EpisodeId
import io.waves.model.HistoryEntry
import io.waves.model.PlaybackProgress
import io.waves.model.Podcast
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/** Local source of truth for everything the user owns: subscriptions, episodes, progress, history. */
interface LibraryRepository {
    val subscriptions: Flow<List<Podcast>>
    fun episodes(feedUrl: String): Flow<List<Episode>>
    fun progress(episodeId: EpisodeId): Flow<PlaybackProgress?>
    val allProgress: Flow<List<PlaybackProgress>>
    val history: Flow<List<HistoryEntry>>

    /**
     * When each followed show was followed (epoch ms), by feed URL: on whichever device that was, as sync carries
     * it. A show missing from it has no known time. Default: none known (for fakes).
     */
    val subscribedAt: Flow<Map<String, Long>> get() = kotlinx.coroutines.flow.flowOf(emptyMap())

    /**
     * When [feedUrl]'s newest dated episodes came out, newest first, [limit] of them at most: enough to tell a
     * show's rhythm without loading its episodes. Default: read from [episodes].
     */
    suspend fun newestPublishDates(feedUrl: String, limit: Int): List<Long> =
        episodes(feedUrl).first().mapNotNull { it.publishedAtEpochMs }.sortedDescending().take(limit)

    suspend fun subscribe(podcast: Podcast)
    suspend fun unsubscribe(feedUrl: String)

    /**
     * Updates a known podcast's metadata (title, author, description, artwork; appleId only if non-null) as
     * found in its feed. Never changes the subscription state or its sync timestamp, so it isn't a user edit
     * for sync purposes. No-op if the podcast isn't stored. Default: no-op (for fakes).
     */
    suspend fun updatePodcastMetadata(podcast: Podcast) {}

    /**
     * Keeps [podcast]'s metadata without subscribing, so episodes of shows the user doesn't follow (e.g. downloads)
     * still have a title and cover. Stores a new podcast as unsubscribed with no subscription history (not synced);
     * a known unsubscribed one gets its metadata updated (fields [podcast] lacks keep their stored value), and
     * subscriptions are left to feed refreshes.
     * Default: no-op (for fakes).
     */
    suspend fun rememberPodcast(podcast: Podcast) {}

    /** Any stored podcast, subscribed or not. Default: null (for fakes). */
    suspend fun podcast(feedUrl: String): Podcast? = null
    suspend fun upsertEpisodes(feedUrl: String, episodes: List<Episode>)
    suspend fun episode(episodeId: EpisodeId): Episode?

    /** Per-show choices by feed URL; a show missing from it notifies and is listed on Home. Synced. */
    val showSettings: Flow<Map<String, io.waves.sync.ShowSettingsRecord>> get() = kotlinx.coroutines.flow.flowOf(emptyMap())

    /** Stores one show's choices (stamp [io.waves.sync.ShowSettingsRecord.updatedAtEpochMs] with the time of the change). */
    suspend fun setShowSettings(record: io.waves.sync.ShowSettingsRecord) {}

    /** Listening time per device and day, every device's (synced). */
    val listening: Flow<List<io.waves.sync.ListeningRecord>> get() = kotlinx.coroutines.flow.flowOf(emptyList())

    /** Adds [ms] to [deviceId]'s listening on [day] (ISO local date). */
    suspend fun addListening(deviceId: String, day: String, ms: Long) {}
    suspend fun saveProgress(progress: PlaybackProgress)
    suspend fun addHistory(entry: HistoryEntry)

    /**
     * Takes [episodeId] out of the history: its sessions up to [atEpochMs], on every device once synced
     * ([io.waves.sync.HistoryRemoval]). Its progress stays.
     */
    suspend fun removeFromHistory(episodeId: EpisodeId, atEpochMs: Long) {}

    /** Episodes taken out of the history, here or (synced) on other devices. */
    val historyRemovals: Flow<List<io.waves.sync.HistoryRemoval>> get() = kotlinx.coroutines.flow.flowOf(emptyList())

    /** Snapshot used by sync; includes unsubscribe tombstones. */
    suspend fun exportSyncState(): io.waves.sync.SyncState
    /**
     * Merge a snapshot from sync into local state (never a blind replace): subscriptions and progress are
     * last-writer-wins per key using the same rules as [io.waves.sync.SyncMerge], history is unioned, and archived
     * episodes are added where missing.
     * Local changes newer than the snapshot survive.
     */
    suspend fun importSyncState(state: io.waves.sync.SyncState)
}
