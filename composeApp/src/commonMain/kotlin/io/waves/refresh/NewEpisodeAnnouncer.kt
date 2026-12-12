package io.waves.refresh

import io.waves.currentTimeMillis
import io.waves.data.LibraryRepository
import io.waves.data.NewEpisodeNotifications
import io.waves.data.UserSettings
import io.waves.shows.ShowInterest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.minus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable

/**
 * Tells the listener of the new episodes a background refresh finds, the way they chose
 * ([UserSettings.newEpisodes]):
 *
 * - Shows with their bell off are never told of, nor episodes already played (on another device, say).
 * - While Home is in view ([homeInView]) with someone there to see it, nothing is sent: the episodes turn up on
 *   screen. (A show kept out of Home is told of all the same.)
 * - [NewEpisodeNotifications.DailySummary] holds them (in [digest]) for one notification a day, sent by the first
 *   [announce] after [UserSettings.summaryHour] along with what that refresh found; a day with nothing to tell of
 *   sends nothing. Looking at Home ([seen]) empties what's held, and takes down the notifications still showing;
 *   an [announce] with Home in view drops what's held of the shows it lists too, rather than send it.
 *
 * Call [announce] after every background refresh, also one that found nothing: the summary goes out from there.
 */
class NewEpisodeAnnouncer(
    private val library: LibraryRepository,
    private val settings: () -> UserSettings,
    private val notifier: RefreshNotifier?,
    private val digest: DigestStore = InMemoryDigestStore(),
    private val clock: () -> Long = ::currentTimeMillis,
    private val timeZone: () -> TimeZone = { TimeZone.currentSystemDefault() },
    /**
     * Whether someone is at the device, where a screen can show Home with nobody there (a computer left on, its
     * window focused behind a locked screen): Home in view shows nothing to an empty chair.
     */
    private val attended: () -> Boolean = { true },
) {
    /** Home is on screen, in the window in front: what a refresh finds is there to be seen (by someone [attended]). */
    @Volatile
    var homeInView: Boolean = false

    /**
     * Something may be up or held that [seen] has to deal with: at first (a run before this one may have left
     * notifications up), and after each telling. Keeps [seen], which Home calls every time it comes into view, to a
     * flag's look the other times.
     */
    @Volatile
    private var unseen = true

    private val mutex = Mutex()

    suspend fun announce(found: List<PodcastUpdate>) = mutex.withLock {
        val notifier = notifier ?: return@withLock
        val chosen = settings()
        // With Home in view its episodes are on screen already: only the shows kept out of it are news (null: all are).
        val elsewhere = if (homeInView && attended()) keptOutOfHome() else null
        fun List<PodcastUpdate>.notOnScreen() = if (elsewhere == null) this else filter { it.podcast.feedUrl in elsewhere }
        val news = if (chosen.newEpisodes == NewEpisodeNotifications.Off) emptyList() else unheardOfBellShows(found.notOnScreen())
        if (news.isNotEmpty()) unseen = true
        if (chosen.newEpisodes != NewEpisodeNotifications.DailySummary) forgetSummary()
        when (chosen.newEpisodes) {
            NewEpisodeNotifications.Off -> Unit
            NewEpisodeNotifications.EveryShow -> if (news.isNotEmpty()) notifier.notifyNewEpisodes(news)
            NewEpisodeNotifications.ShowsYouPlay -> if (news.isNotEmpty()) {
                val (played, others) = splitByInterest(news)
                if (played.isNotEmpty()) notifier.notifyNewEpisodes(played)
                if (others.isNotEmpty()) notifier.notifyNewEpisodes(others, quiet = true)
            }
            NewEpisodeNotifications.DailySummary -> {
                val state = digest.load()
                val now = clock()
                // What was held while Home was out of view is on screen too by now.
                val held = state.held.notOnScreen()
                val all = merged(held, news)
                when {
                    // Only just chosen: the first summary is for the next time its hour comes.
                    state.sentAtEpochMs == 0L -> digest.save(DigestState(all, now))
                    // Its hour has come: out goes what's held, with what was found just now, less what got played
                    // since and the shows no longer followed.
                    state.sentAtEpochMs < lastSummaryTime(now, chosen.summaryHour, timeZone()) -> {
                        val followed = library.subscriptions.first().mapTo(HashSet()) { it.feedUrl }
                        val unheard = unheardOfBellShows(all.filter { it.podcast.feedUrl in followed })
                        if (unheard.isNotEmpty()) notifier.notifySummary(unheard)
                        digest.save(DigestState(sentAtEpochMs = now))
                    }
                    news.isNotEmpty() || held.size != state.held.size -> digest.save(state.copy(held = all))
                }
            }
        }
    }

    /** The listener is looking at Home: nothing listed there is news any more. Shows kept out of Home still are. */
    suspend fun seen() = mutex.withLock {
        if (!unseen) return@withLock
        val elsewhere = keptOutOfHome()
        val state = digest.load()
        val left = state.held.filter { it.podcast.feedUrl in elsewhere }
        if (left.size != state.held.size) digest.save(state.copy(held = left))
        notifier?.clear(keep = elsewhere)
        // Only now: cut short part way (Home left again), it is all still to do the next time.
        unseen = false
    }

    /** The shows whose episodes Home doesn't list. */
    private suspend fun keptOutOfHome(): Set<String> =
        library.showSettings.first().values.filterNot { it.inHome }.mapTo(HashSet()) { it.feedUrl }

    /** Another way was chosen: nothing is held, and the summary starts over when it's chosen again. */
    private suspend fun forgetSummary() {
        if (digest.load() != DigestState()) digest.save(DigestState())
    }

    /** [found] less the shows with their bell off and the episodes played, or marked played, already. */
    private suspend fun unheardOfBellShows(found: List<PodcastUpdate>): List<PodcastUpdate> {
        if (found.isEmpty()) return emptyList()
        val silenced = library.showSettings.first().values.filterNot { it.notify }.mapTo(HashSet()) { it.feedUrl }
        val touched = library.allProgress.first().filter { it.completed || it.positionMs > 0 }.mapTo(HashSet()) { it.episodeId }
        return found.filter { it.podcast.feedUrl !in silenced }
            .map { update -> update.copy(newEpisodes = update.newEpisodes.filter { it.id !in touched }) }
            .filter { it.newEpisodes.isNotEmpty() }
    }

    /** [news] of the shows the listener plays, and of the others. */
    private suspend fun splitByInterest(news: List<PodcastUpdate>): Pair<List<PodcastUpdate>, List<PodcastUpdate>> {
        val progress = library.allProgress.first().associateBy { it.episodeId }
        val history = library.history.first()
        val followedAt = library.subscribedAt.first()
        val now = clock()
        return news.partition { update ->
            val feedUrl = update.podcast.feedUrl
            ShowInterest.plays(feedUrl, library.episodes(feedUrl).first(), progress, history, now, followedAt[feedUrl])
        }
    }

    companion object {
        /** Episodes held for a summary, at most: one that long says "and more" anyway. */
        private const val MAX_HELD = 200

        /** [held] with [news] added, by podcast, newest first; without the show notes, which a notification has no use for. */
        internal fun merged(held: List<PodcastUpdate>, news: List<PodcastUpdate>): List<PodcastUpdate> {
            val byFeed = LinkedHashMap<String, PodcastUpdate>()
            for (update in news + held) {
                val episodes = update.newEpisodes.map { it.copy(description = null) }
                val earlier = byFeed[update.podcast.feedUrl]
                byFeed[update.podcast.feedUrl] = if (earlier == null) {
                    PodcastUpdate(update.podcast.copy(description = null), episodes)
                } else {
                    earlier.copy(newEpisodes = (earlier.newEpisodes + episodes).distinctBy { it.guid })
                }
            }
            var room = MAX_HELD
            return byFeed.values.mapNotNull { update ->
                val kept = update.newEpisodes.take(room)
                room -= kept.size
                if (kept.isEmpty()) null else update.copy(newEpisodes = kept)
            }
        }

        /** The latest time the summary was to go out at or before [now]: today's [hour] o'clock, or yesterday's before it. */
        internal fun lastSummaryTime(now: Long, hour: Int, zone: TimeZone): Long {
            val today = Instant.fromEpochMilliseconds(now).toLocalDateTime(zone).date
            val at = LocalTime(hour.coerceIn(0, 23), 0)
            val todays = LocalDateTime(today, at).toInstant(zone).toEpochMilliseconds()
            return if (todays <= now) todays else LocalDateTime(today.minus(DatePeriod(days = 1)), at).toInstant(zone).toEpochMilliseconds()
        }
    }
}

/**
 * New episodes held for the day's summary ([held]), and when a summary last went out or its hour passed with none
 * to send ([sentAtEpochMs]; 0 until the first refresh after the summary was chosen).
 */
@Serializable
data class DigestState(val held: List<PodcastUpdate> = emptyList(), val sentAtEpochMs: Long = 0)

/** Keeps the [DigestState] between refreshes. */
interface DigestStore {
    suspend fun load(): DigestState
    suspend fun save(state: DigestState)
}

class InMemoryDigestStore(initial: DigestState = DigestState()) : DigestStore {
    @Volatile private var state = initial
    override suspend fun load(): DigestState = state
    override suspend fun save(state: DigestState) {
        this.state = state
    }
}
