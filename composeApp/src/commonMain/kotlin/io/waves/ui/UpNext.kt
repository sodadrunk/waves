package io.waves.ui

import io.waves.model.Episode
import io.waves.model.EpisodeId
import io.waves.model.HistoryEntry
import io.waves.model.PlaybackProgress
import io.waves.model.Podcast
import io.waves.shows.ShowCadence
import io.waves.shows.ShowInterest
import kotlin.math.ln
import kotlin.math.pow

/** Why an episode is in "Up next"; shown as a short label on the row. */
enum class UpNextReason { ContinueListening, New, FrequentShow, Downloaded, Latest }

data class UpNextItem(val podcast: Podcast, val row: EpisodeRow, val reason: UpNextReason)

/**
 * Personalised ordering for the Library: the shelf of subscribed shows ([orderShelf]) and the "Up next" episode list
 * ([rank]). Uses only local data: subscriptions, stored episodes, playback progress and listening history.
 *
 * Up next:
 *
 * - Show affinity: listening sessions (and, at half weight, episodes heard to the end) per show, each decaying with a
 *   30-day half-life, then log-damped so a binge doesn't drown everything else. An episode marked played unheard
 *   adds nothing.
 * - Play rate ([ShowInterest.playRate]): the share of the show's recent episodes that were played rather than passed
 *   over. A show whose episodes are all played counts for up to half as much again, one whose episodes go unplayed
 *   or get marked played unheard for down to half as much; a show with nothing to go by is left as it is.
 * - Episode score: freshness on the publish date times (1 + affinity) times the play rate's weight. Freshness halves
 *   over twice the show's usual gap between episodes, between 2 and 14 days: yesterday's daily news is staler than
 *   last week's weekly.
 * - Unfinished episodes get a small boost that fades with a 7-day half-life since they were last played. An episode
 *   just out, not yet played, gets a bigger one (by the play rate's weight too) that halves every day and a half, so
 *   what just came out is listed before what was left half played, and first of all from the shows that get played.
 *   One barely started (a tenth or less) and left for a month counts as not started; one the player would count as
 *   finished ([PlaybackController.isCompleted]: its last 30 seconds, or 95%) counts as done.
 * - Completed episodes are left out. Each show contributes its unfinished episodes plus unplayed ones. A show still
 *   going offers its unplayed ones from the last six of its gaps or three weeks, whichever is longer: at most
 *   `perShowCandidates` (only [UNFOLLOWED_CANDIDATES] from a show never listened to), or, on a break with nothing
 *   recent left, its newest unplayed when nothing is under way. A show silent for half a year or twenty of its gaps
 *   counts as finished: it offers the episodes after the newest one completed (or from its start), [ENDED_CANDIDATES]
 *   at most, as fresh as the listener's last visit to the show. Undated episodes don't count either way. Every
 *   further pick from the same show is halved, so one prolific show can't fill the list.
 * - A trailer (a short episode called one) counts for little.
 * - Downloaded episodes (downloaded by hand, in any download state) rank high: a boost that fades with a 7-day
 *   half-life since the download, down to a small lasting one. They're always listed, after the ranked ones if
 *   `limit` cut them off: Home is where downloads are found.
 */
object UpNextRanking {
    private const val DAY = 24 * 60 * 60 * 1000L
    private const val HOUR = 60 * 60 * 1000L
    private const val AFFINITY_HALF_LIFE_DAYS = 30.0
    private const val FRESHNESS_HALF_LIFE_DAYS = 14.0
    private const val RESUME_HALF_LIFE_DAYS = 7.0
    private const val NEW_WITHIN_MS = 3 * DAY
    private const val SAME_SHOW_PENALTY = 0.5
    private const val UNDATED_FRESHNESS = 0.1
    private const val COMPLETION_WEIGHT = 0.5
    private const val RESUME_BASE = 0.3
    private const val RESUME_RECENT = 0.5
    /** What a just-published episode gets on top, halving every [NEW_HALF_LIFE_DAYS]: more than a resume boost. */
    private const val NEW_BONUS = 1.0
    private const val NEW_HALF_LIFE_DAYS = 1.5
    private const val DOWNLOAD_BASE = 0.5
    private const val DOWNLOAD_RECENT = 2.0
    private const val DOWNLOAD_HALF_LIFE_DAYS = 7.0
    /** About three recent sessions or more. */
    private val FREQUENT_AFFINITY = ln(4.0)
    private const val MIN_FRESHNESS_HALF_LIFE_DAYS = 2.0
    private const val CADENCE_HALF_LIVES = 2.0
    private const val BACKLOG_GAPS = 6
    private const val BACKLOG_MIN_DAYS = 21.0
    private const val UNFOLLOWED_CANDIDATES = 3
    private const val ENDED_CANDIDATES = 3
    /** The play rate's weight runs from this (nothing played) to a whole more (everything played); a half is neutral. */
    private const val RATE_WEIGHT_BASE = 0.5
    private const val NEUTRAL_RATE = 0.5
    /**
     * On the shelf, what a show with something new counts for beside one that is listened to: a new episode from a
     * show played now and then comes before a favourite with nothing new, one from a show left unplayed doesn't.
     */
    private const val SHELF_NEW_WEIGHT = 1.5
    /** What a show just followed gets on the shelf, halving every [SHELF_FOLLOWED_HALF_LIFE_DAYS]. */
    private const val SHELF_FOLLOWED_BONUS = 4.0
    private const val SHELF_FOLLOWED_HALF_LIFE_DAYS = 2.0
    private const val ABANDONED_SHARE = 0.1
    private const val ABANDONED_AFTER_MS = 30 * DAY
    private const val TRAILER_MAX_SECONDS = 5 * 60L
    private const val TRAILER_WEIGHT = 0.2

    fun rank(
        podcasts: List<Podcast>,
        episodesByFeed: Map<String, List<Episode>>,
        progress: Map<EpisodeId, PlaybackProgress>,
        history: List<HistoryEntry>,
        now: Long,
        limit: Int = 50,
        perShowCandidates: Int = 10,
        downloaded: Set<EpisodeId> = emptySet(),
        /** When each of [downloaded] was asked for; one missing counts as just now. */
        downloadedAt: Map<EpisodeId, Long> = emptyMap(),
        /** Listed whatever the caps (unplayed), without a boost: what can play offline, while offline. */
        keep: Set<EpisodeId> = emptySet(),
        /**
         * Every stored episode by feed, where [episodesByFeed] holds only some (offline, just what can play): a show's
         * schedule is read from them all, so it doesn't change with the connection.
         */
        allEpisodesByFeed: Map<String, List<Episode>> = episodesByFeed,
        /** When each show was followed, by feed URL: episodes from before aren't held against it as passed over. */
        followedAt: Map<String, Long> = emptyMap(),
    ): List<UpNextItem> {
        val affinity = showAffinity(history, progress.values, now)
        val lastPlayed = history.groupBy { it.episodeId.feedUrl }.mapValues { (_, entries) -> entries.maxOf { it.playedAtEpochMs } }
        val heard = history.mapTo(HashSet()) { it.episodeId }
        val remaining = podcasts.sortedBy { it.title.lowercase() }.flatMap { podcast ->
            val a = affinity[podcast.feedUrl] ?: 0.0
            val all = episodesByFeed[podcast.feedUrl].orEmpty()
            val stored = allEpisodesByFeed[podcast.feedUrl].orEmpty().ifEmpty { all }
            val rate = ShowInterest.playRate(stored, progress, heard, now, followedAt[podcast.feedUrl]) ?: NEUTRAL_RATE
            val rateWeight = RATE_WEIGHT_BASE + rate
            val gapDays = cadenceDays(stored)
            val halfLife = (gapDays * CADENCE_HALF_LIVES).coerceIn(MIN_FRESHNESS_HALF_LIFE_DAYS, FRESHNESS_HALF_LIFE_DAYS)
            val unplayed = all
                .filter { !isDone(progress[it.id], it) }
                .sortedByDescending { it.publishedAtEpochMs ?: Long.MIN_VALUE }
            val (started, fresh) = unplayed.partition { isStarted(progress[it.id], now, it) }
            val cap = if (a > 0.0) perShowCandidates else minOf(perShowCandidates, UNFOLLOWED_CANDIDATES)
            val window = maxOf(BACKLOG_MIN_DAYS, BACKLOG_GAPS * gapDays) * DAY
            // Undated episodes say nothing of whether the show still publishes, nor count as recent.
            fun recent(e: Episode) = e.publishedAtEpochMs?.let { now - it <= window } == true
            val newest = stored.mapNotNull { it.publishedAtEpochMs }.maxOrNull()
            val ended = newest != null && ShowCadence.hasEnded(newest, gapDays, now)
            // A finished series is gone through in order: after the newest one completed, or from its start.
            val inOrder = if (ended && started.isEmpty() && cap > 0) {
                val lastDone = stored.filter { progress[it.id]?.completed == true }.mapNotNull { it.publishedAtEpochMs }.maxOrNull()
                val oldestFirst = fresh.asReversed()
                (if (lastDone == null) oldestFirst else oldestFirst.filter { (it.publishedAtEpochMs ?: Long.MIN_VALUE) > lastDone }
                    .ifEmpty { oldestFirst }).take(minOf(cap, ENDED_CANDIDATES))
            } else {
                emptyList()
            }
            val offered = when {
                ended -> inOrder
                // Its recent ones; on a break (nothing recent left unplayed), its newest unplayed.
                else -> fresh.filter(::recent).take(cap).ifEmpty { if (started.isEmpty()) fresh.take(minOf(cap, 1)) else emptyList() }
            }.toSet()
            val kept = fresh.filter { e -> e in offered || e.id in downloaded || e.id in keep }
            // Picks from a finished series are as fresh as the listener's last visit to it, not as their publish dates.
            val visited = lastPlayed[podcast.feedUrl]
            (started + kept).map { episode ->
                val row = EpisodeRow(episode, progress[episode.id])
                val since = if (episode.id in downloaded) now - (downloadedAt[episode.id] ?: now) else null
                // In order: each later one an hour staler, so the next comes first.
                val freshAt = inOrder.indexOf(episode).takeIf { it >= 0 }?.let { i ->
                    (visited ?: (now - FRESHNESS_HALF_LIFE_DAYS.toLong() * 3 * DAY)) - i * HOUR
                }
                Candidate(UpNextItem(podcast, row, reason(row, a, now, since != null)), score(row, a, now, halfLife, since, freshAt, rateWeight))
            }
        }.toMutableList()

        val picked = mutableListOf<UpNextItem>()
        val pickedPerShow = mutableMapOf<String, Int>()
        while (picked.size < limit && remaining.isNotEmpty()) {
            var bestIndex = 0
            var bestScore = Double.NEGATIVE_INFINITY
            remaining.forEachIndexed { i, c ->
                val s = c.score * SAME_SHOW_PENALTY.pow(pickedPerShow[c.item.podcast.feedUrl] ?: 0)
                if (s > bestScore) { bestScore = s; bestIndex = i }
            }
            val best = remaining.removeAt(bestIndex).item
            picked += best
            pickedPerShow[best.podcast.feedUrl] = (pickedPerShow[best.podcast.feedUrl] ?: 0) + 1
        }
        picked += remaining.filter { it.item.row.episode.id.let { id -> id in downloaded || id in keep } }
            .sortedByDescending { it.score }.map { it.item }
        return picked
    }

    /**
     * The shelf's order: the shows the listener is likeliest to open, first.
     *
     * - **Something new**: the show's newest episode isn't played yet. It counts by how fresh it is (as in [rank]:
     *   halving over twice the show's usual gap, 2 to 14 days, and more while just out) and by how much of the show
     *   gets played ([ShowInterest.playRate]), so a show whose episodes go unplayed doesn't come to the front with
     *   each new one. A listener who has played the newest is caught up: nothing new, however recent it is.
     * - **Listened to**: the show's affinity ([showAffinity]), recent sessions and episodes heard to the end.
     * - **Just followed**: at hand for its first days ([SHELF_FOLLOWED_HALF_LIFE_DAYS]).
     *
     * Ties are alphabetical, so the shows that are none of these (dormant ones, mostly) end the shelf by name.
     *
     * @param followedAt when each show was followed, by feed URL.
     */
    fun orderShelf(
        podcasts: List<Podcast>,
        episodesByFeed: Map<String, List<Episode>>,
        progress: Map<EpisodeId, PlaybackProgress>,
        history: List<HistoryEntry>,
        now: Long,
        followedAt: Map<String, Long> = emptyMap(),
    ): List<Podcast> {
        val affinity = showAffinity(history, progress.values, now)
        val heard = history.mapTo(HashSet()) { it.episodeId }
        val key = podcasts.associate { p ->
            val episodes = episodesByFeed[p.feedUrl].orEmpty()
            val newest = episodes.filter { it.publishedAtEpochMs != null }.maxByOrNull { it.publishedAtEpochMs!! }
            val news = if (newest != null && !isDone(progress[newest.id], newest)) {
                val age = now - newest.publishedAtEpochMs!!
                val halfLife = (cadenceDays(episodes) * CADENCE_HALF_LIVES).coerceIn(MIN_FRESHNESS_HALF_LIFE_DAYS, FRESHNESS_HALF_LIFE_DAYS)
                val rate = ShowInterest.playRate(episodes, progress, heard, now, followedAt[p.feedUrl]) ?: NEUTRAL_RATE
                val weight = (if (isTrailer(newest)) TRAILER_WEIGHT else 1.0) * (RATE_WEIGHT_BASE + rate)
                SHELF_NEW_WEIGHT * weight * (decay(age, halfLife) + NEW_BONUS * decay(age, NEW_HALF_LIFE_DAYS))
            } else {
                0.0
            }
            val followed = followedAt[p.feedUrl]?.let { SHELF_FOLLOWED_BONUS * decay(now - it, SHELF_FOLLOWED_HALF_LIFE_DAYS) } ?: 0.0
            p.feedUrl to (affinity[p.feedUrl] ?: 0.0) + news + followed
        }
        return podcasts.sortedWith(
            compareByDescending<Podcast> { key[it.feedUrl] ?: 0.0 }.thenBy { it.title.lowercase() },
        )
    }

    /** Log-damped, time-decayed engagement per feed URL. */
    fun showAffinity(history: List<HistoryEntry>, progress: Collection<PlaybackProgress>, now: Long): Map<String, Double> {
        val raw = mutableMapOf<String, Double>()
        fun add(feedUrl: String, weight: Double) { raw[feedUrl] = (raw[feedUrl] ?: 0.0) + weight }
        history.forEach { add(it.episodeId.feedUrl, decay(now - it.playedAtEpochMs, AFFINITY_HALF_LIFE_DAYS)) }
        // Heard to the end, that is: one marked played without a second of it heard says nothing for the show.
        progress.filter { it.completed && it.positionMs > 0 }.forEach {
            add(it.episodeId.feedUrl, COMPLETION_WEIGHT * decay(now - it.updatedAtEpochMs, AFFINITY_HALF_LIFE_DAYS))
        }
        return raw.mapValues { ln(1 + it.value) }
    }

    private class Candidate(val item: UpNextItem, val score: Double)

    /**
     * [freshnessHalfLifeDays]: the show's (see the class); [downloadedAgoMs]: how long ago it was downloaded by hand,
     * null when it wasn't.
     */
    private fun score(
        row: EpisodeRow,
        affinity: Double,
        now: Long,
        freshnessHalfLifeDays: Double,
        downloadedAgoMs: Long? = null,
        /** When it counts as fresh from, in place of its publish date (a finished series' next episode). */
        freshAt: Long? = null,
        /** How much the show's episodes get played ([RATE_WEIGHT_BASE] and up; 1 is neutral). */
        rateWeight: Double = 1.0,
    ): Double {
        val published = row.episode.publishedAtEpochMs
        val from = freshAt ?: published
        val freshness = if (from != null) decay(now - from, if (freshAt != null) FRESHNESS_HALF_LIFE_DAYS else freshnessHalfLifeDays)
        else UNDATED_FRESHNESS
        val downloadBoost = downloadedAgoMs?.let { DOWNLOAD_BASE + DOWNLOAD_RECENT * decay(it, DOWNLOAD_HALF_LIFE_DAYS) } ?: 0.0
        val weight = (if (isTrailer(row.episode)) TRAILER_WEIGHT else 1.0) * rateWeight
        val base = freshness * (1 + affinity) * weight + downloadBoost
        val p = row.progress
        return if (p != null && isStarted(p, now, row.episode)) {
            base + RESUME_BASE + RESUME_RECENT * decay(now - p.updatedAtEpochMs, RESUME_HALF_LIFE_DAYS)
        } else {
            base + (published?.takeIf { freshAt == null }?.let { NEW_BONUS * decay(now - it, NEW_HALF_LIFE_DAYS) * weight } ?: 0.0)
        }
    }

    /** The show's usual gap between episodes, in days ([ShowCadence.usualGapDays]). */
    internal fun cadenceDays(episodes: List<Episode>): Double =
        ShowCadence.usualGapDays(episodes.mapNotNull { it.publishedAtEpochMs })

    private fun isTrailer(episode: Episode): Boolean {
        val seconds = episode.durationSeconds?.takeIf { it > 0 } ?: return false
        return seconds <= TRAILER_MAX_SECONDS && "trailer" in episode.title.lowercase()
    }

    /** Completed, or played as far as the player counts as finished: nothing left to come back to. */
    private fun isDone(p: PlaybackProgress?, episode: Episode): Boolean {
        if (p == null) return false
        if (p.completed) return true
        val length = lengthOf(p, episode) ?: return false
        return PlaybackController.isCompleted(p.positionMs, length)
    }

    /** The episode's length as the player knows it, else as its feed gives it; null when neither does (0 included). */
    private fun lengthOf(p: PlaybackProgress, episode: Episode): Long? =
        p.durationMs.takeIf { it > 0 } ?: episode.durationSeconds?.times(1000)?.takeIf { it > 0 }

    private fun reason(row: EpisodeRow, affinity: Double, now: Long, downloaded: Boolean): UpNextReason {
        val published = row.episode.publishedAtEpochMs
        return when {
            isStarted(row.progress, now, row.episode) -> UpNextReason.ContinueListening
            downloaded -> UpNextReason.Downloaded
            published != null && now - published <= NEW_WITHIN_MS -> UpNextReason.New
            affinity >= FREQUENT_AFFINITY -> UpNextReason.FrequentShow
            else -> UpNextReason.Latest
        }
    }

    /**
     * Under way: played some, not to the end, and not merely tried a while ago (a tenth or less, a month back). Of
     * unknown length, any play counts.
     */
    private fun isStarted(p: PlaybackProgress?, now: Long, episode: Episode): Boolean {
        if (p == null || p.completed || p.positionMs <= 0) return false
        val share = lengthOf(p, episode)?.let { p.positionMs.toDouble() / it } ?: 1.0
        return share > ABANDONED_SHARE || now - p.updatedAtEpochMs < ABANDONED_AFTER_MS
    }

    private fun decay(ageMs: Long, halfLifeDays: Double): Double =
        0.5.pow(ageMs.coerceAtLeast(0) / (halfLifeDays * DAY))
}
