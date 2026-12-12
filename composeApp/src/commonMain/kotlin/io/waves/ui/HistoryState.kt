package io.waves.ui

import io.waves.currentTimeMillis
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import io.waves.model.EpisodeId
import io.waves.download.DownloadStatus
import io.waves.download.DownloadInfo
import io.waves.data.LibraryRepository
import io.waves.model.HistoryEntry
import io.waves.model.PlaybackProgress
import io.waves.sync.ListeningRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.isoDayNumber
import kotlinx.datetime.minus
import kotlinx.datetime.toLocalDateTime
import kotlin.coroutines.CoroutineContext

data class HistoryDay(val date: LocalDate, val entries: List<HistoryEntry>)

data class HistoryUiState(
    /** The history, or with [downloadedOnly] just the entries with a download here. */
    val days: List<HistoryDay> = emptyList(),
    val loaded: Boolean = false,
    /** Listening time this week (since Monday), on every device. */
    val listenedThisWeekMs: Long = 0,
    /** How many episodes are downloaded on this device. */
    val downloaded: Int = 0,
    /** Whether the list is narrowed to the entries with a download here. */
    val downloadedOnly: Boolean = false,
    /** How much of each episode has been played, in percent ([HistoryState.percentPlayed]); none for one with no telling. */
    val played: Map<EpisodeId, Int> = emptyMap(),
    /** How much of each episode under way is left to play, in ms; none for one not started, done, or of unknown length. */
    val left: Map<EpisodeId, Long> = emptyMap(),
    /** The clock when this was worked out; ticks over with the minutes, for ages shown beside the list. */
    val now: Long = currentTimeMillis(),
)

/**
 * Listening history from all devices, newest first, grouped by local calendar day. Each episode is listed once, at
 * its latest session; the library keeps every session (sync and show affinity count them). Also this week's listening
 * time, counted afresh every minute so it starts over on Monday: measured where a device has measured it
 * ([LibraryRepository.listening]), else estimated from the history ([estimatedListening]). The list can be narrowed
 * to the episodes with a download here ([toggleDownloadedOnly]).
 */
class HistoryState(
    private val library: LibraryRepository,
    private val scope: CoroutineScope,
    private val timeZone: TimeZone = TimeZone.currentSystemDefault(),
    private val clock: () -> Long = ::currentTimeMillis,
    /** This device's downloads, for the count and the downloaded-only list. */
    downloads: Flow<List<DownloadInfo>> = flowOf(emptyList()),
    /** Told of a removal, so it syncs. */
    private val onLocalChange: () -> Unit = {},
    /**
     * Where the days and the listening are worked out: off the main thread. It is done again whenever a position is
     * saved, every few seconds while an episode plays, over the whole history each time.
     */
    private val workContext: CoroutineContext = Dispatchers.Default,
) {
    private val downloadedOnly = MutableStateFlow(false)

    /** Narrows the list to the entries with a download here, or widens it again. */
    fun toggleDownloadedOnly() {
        downloadedOnly.update { !it }
    }

    /** Takes [entry]'s episode out of the history, here and (synced) on the other devices; its progress stays. */
    fun remove(entry: HistoryEntry) {
        scope.launch {
            // No earlier than its newest session (the one listed), which may come from a device whose clock is ahead.
            library.removeFromHistory(entry.episodeId, maxOf(clock(), entry.playedAtEpochMs))
            onLocalChange()
        }
    }

    /** Widens the list again: the narrowing is for a look, not kept once History is left. */
    fun showAll() {
        downloadedOnly.value = false
    }

    private val downloadFilter = combine(downloads, downloadedOnly) { list, only ->
        list.filter { it.status == DownloadStatus.Done }.map { it.episodeId }.toSet() to only
    }

    private val minutes = flow {
        while (true) {
            emit(Unit)
            delay(60_000)
        }
    }

    val state: StateFlow<HistoryUiState> =
        combine(library.history, library.listening, library.allProgress, minutes, downloadFilter) { history, listening, progress, _, (downloaded, only) ->
            val now = clock()
            val all = withEstimates(listening, estimatedListening(history, progress, now, timeZone))
            val days = groupByDay(history, timeZone)
            HistoryUiState(
                days = if (only) days.onlyDownloaded(downloaded) else days,
                loaded = true,
                listenedThisWeekMs = thisWeek(all, now, timeZone),
                downloaded = downloaded.size,
                downloadedOnly = only,
                played = progress.mapNotNull { p -> percentPlayed(p)?.let { p.episodeId to it } }.toMap(),
                left = progress.mapNotNull { p -> timeLeftMs(p)?.let { p.episodeId to it } }.toMap(),
                now = now,
            )
        }.flowOn(workContext).stateIn(scope, SharingStarted.Eagerly, HistoryUiState())

    private fun List<HistoryDay>.onlyDownloaded(ids: Set<EpisodeId>): List<HistoryDay> = mapNotNull { day ->
        day.entries.filter { it.episodeId in ids }.takeIf { it.isNotEmpty() }?.let { HistoryDay(day.date, it) }
    }

    companion object {
        /** What's left of an episode under way, in ms: none when it isn't started, is done, or its length isn't known. */
        fun timeLeftMs(progress: PlaybackProgress): Long? = when {
            progress.completed || progress.positionMs <= 0 || progress.durationMs <= 0 -> null
            else -> (progress.durationMs - progress.positionMs).coerceAtLeast(0)
        }

        /**
         * How far an episode has been played, in percent: 100 only once it is completed, and null when its length
         * isn't known.
         */
        fun percentPlayed(progress: PlaybackProgress): Int? = when {
            progress.completed -> 100
            progress.durationMs <= 0 -> null
            else -> (progress.positionMs * 100 / progress.durationMs).toInt().coerceIn(0, 99)
        }

        fun groupByDay(entries: List<HistoryEntry>, timeZone: TimeZone): List<HistoryDay> =
            entries
                .sortedByDescending { it.playedAtEpochMs }
                .distinctBy { it.episodeId }
                .groupBy { localDate(it.playedAtEpochMs, timeZone) }
                .map { (date, list) -> HistoryDay(date, list) }

        /**
         * Listening estimated from [history], per device and day, for the time before listening was measured. Each session
         * counts until the device's next session started (or [now]), but no more than the episode had left to give: how
         * far it has got ([PlaybackProgress.positionMs], all of it once completed), shared out over its sessions in
         * order. An episode that never got going (a download, say, which is in the history too) counts nothing.
         */
        fun estimatedListening(
            history: List<HistoryEntry>,
            progress: List<PlaybackProgress>,
            now: Long,
            timeZone: TimeZone,
        ): List<ListeningRecord> {
            val left = progress.associate { p -> p.episodeId to if (p.completed) p.durationMs else p.positionMs }.toMutableMap()
            val sessions = history.distinctBy { Triple(it.episodeId, it.playedAtEpochMs, it.deviceId) }.sortedBy { it.playedAtEpochMs }
            val next = sessions.groupBy { it.deviceId }.flatMap { (_, own) ->
                own.zipWithNext { a, b -> a to b.playedAtEpochMs } + (own.last() to now)
            }.toMap()
            val totals = mutableMapOf<Pair<String, String>, Long>()
            for (s in sessions) {
                val remaining = left[s.episodeId] ?: 0L
                val spent = minOf(remaining, (next[s] ?: now) - s.playedAtEpochMs).coerceAtLeast(0L)
                if (spent == 0L) continue
                left[s.episodeId] = remaining - spent
                val key = s.deviceId to localDate(s.playedAtEpochMs, timeZone).toString()
                totals[key] = (totals[key] ?: 0L) + spent
            }
            return totals.map { (key, ms) -> ListeningRecord(key.first, key.second, ms) }
        }

        /** [measured] listening, with [estimated] for the days before each device began measuring. */
        fun withEstimates(measured: List<ListeningRecord>, estimated: List<ListeningRecord>): List<ListeningRecord> {
            val firstMeasured = measured.groupBy { it.deviceId }.mapValues { (_, days) -> days.minOf { it.day } }
            return measured + estimated.filter { e -> firstMeasured[e.deviceId]?.let { e.day < it } ?: true }
        }

        /** Listening on every device since this week's Monday (local), as of [now]. */
        fun thisWeek(listening: List<ListeningRecord>, now: Long, timeZone: TimeZone): Long {
            val today = localDate(now, timeZone)
            val monday = today.minus(DatePeriod(days = today.dayOfWeek.isoDayNumber - 1)).toString()
            return listening.filter { it.day >= monday }.sumOf { it.listenedMs }
        }

        fun localDate(epochMs: Long, timeZone: TimeZone): LocalDate =
            Instant.fromEpochMilliseconds(epochMs).toLocalDateTime(timeZone).date
    }
}
