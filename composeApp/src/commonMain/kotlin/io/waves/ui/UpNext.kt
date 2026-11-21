package io.waves.ui

import io.waves.model.Episode
import io.waves.model.EpisodeId
import io.waves.model.HistoryEntry
import io.waves.model.PlaybackProgress
import io.waves.model.Podcast
import kotlin.math.ln
import kotlin.math.pow

/** Why an episode is in "Up next"; shown as a short label on the row. */
enum class UpNextReason { ContinueListening, New, FrequentShow, Downloaded, Latest }

data class UpNextItem(val podcast: Podcast, val row: EpisodeRow, val reason: UpNextReason)

/**
 * Personalised ordering for the Library: the shelf of subscribed shows and the "Up next" episode list.
 * Uses only local data: subscriptions, stored episodes, playback progress and listening history.
 *
 * - Show affinity: listening sessions (and, at half weight, completed episodes) per show, each decaying with a
 *   30-day half-life, then log-damped so a binge doesn't drown everything else.
 * - Episode score: freshness on the publish date times (1 + affinity). Freshness halves over twice the show's usual
 *   gap between episodes, between 2 and 14 days: yesterday's daily news is staler than last week's weekly.
 * - Unfinished episodes get a boost that fades with a 7-day half-life since they were last played. One barely
 *   started (under a tenth) and left for a month counts as not started; one played to its last two minutes (or 95%)
 *   counts as done.
 * - Completed episodes are left out. Each show contributes its unfinished episodes plus its newest unplayed ones:
 *   at most `perShowCandidates` (only [UNFOLLOWED_CANDIDATES] from a show never listened to), and none older than
 *   six of its gaps or three weeks, whichever is longer, but always the newest. Every further pick from the same
 *   show is halved, so one prolific show can't fill the list.
 * - A trailer (a short episode called one) counts for little.
 * - Downloaded episodes (downloaded by hand, in any download state) rank high: a boost just under an unfinished
 *   episode's that fades with a 7-day half-life since the download, down to a small lasting one. They're always listed, after the ranked ones if
 *   `limit` cut them off: Home is where downloads are found.
 */
object UpNextRanking {
    private const val DAY = 24 * 60 * 60 * 1000L
    private const val AFFINITY_HALF_LIFE_DAYS = 30.0
    private const val FRESHNESS_HALF_LIFE_DAYS = 14.0
    private const val RESUME_HALF_LIFE_DAYS = 7.0
    private const val NEW_WITHIN_MS = 3 * DAY
    private const val SAME_SHOW_PENALTY = 0.5
    private const val UNDATED_FRESHNESS = 0.1
    private const val COMPLETION_WEIGHT = 0.5
    private const val RESUME_BASE = 1.5
    private const val RESUME_RECENT = 2.0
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
    private const val NEARLY_DONE_SHARE = 0.95
    private const val NEARLY_DONE_LEFT_MS = 2 * 60 * 1000L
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
    ): List<UpNextItem> {
        val affinity = showAffinity(history, progress.values, now)
        val remaining = podcasts.sortedBy { it.title.lowercase() }.flatMap { podcast ->
            val a = affinity[podcast.feedUrl] ?: 0.0
            val all = episodesByFeed[podcast.feedUrl].orEmpty()
            val gapDays = cadenceDays(all)
            val halfLife = (gapDays * CADENCE_HALF_LIVES).coerceIn(MIN_FRESHNESS_HALF_LIFE_DAYS, FRESHNESS_HALF_LIFE_DAYS)
            val unplayed = all
                .filter { !isDone(progress[it.id], it) }
                .sortedByDescending { it.publishedAtEpochMs ?: Long.MIN_VALUE }
            val (started, fresh) = unplayed.partition { isStarted(progress[it.id], now) }
            val cap = if (a > 0.0) perShowCandidates else minOf(perShowCandidates, UNFOLLOWED_CANDIDATES)
            val window = maxOf(BACKLOG_MIN_DAYS, BACKLOG_GAPS * gapDays) * DAY
            val kept = fresh.filterIndexed { i, e ->
                e.id in downloaded || e.id in keep || (i < cap && (i == 0 || now - (e.publishedAtEpochMs ?: now) <= window))
            }
            (started + kept).map { episode ->
                val row = EpisodeRow(episode, progress[episode.id])
                val since = if (episode.id in downloaded) now - (downloadedAt[episode.id] ?: now) else null
                Candidate(UpNextItem(podcast, row, reason(row, a, now, since != null)), score(row, a, now, halfLife, since))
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

    /** Shows the user engages with, and those with fresh unplayed episodes, first; ties alphabetical. */
    fun orderShelf(
        podcasts: List<Podcast>,
        episodesByFeed: Map<String, List<Episode>>,
        progress: Map<EpisodeId, PlaybackProgress>,
        history: List<HistoryEntry>,
        now: Long,
    ): List<Podcast> {
        val affinity = showAffinity(history, progress.values, now)
        val key = podcasts.associate { p ->
            val newest = episodesByFeed[p.feedUrl].orEmpty()
                .filter { progress[it.id]?.completed != true }
                .maxOfOrNull { it.publishedAtEpochMs ?: Long.MIN_VALUE }
            val freshness = newest?.takeIf { it != Long.MIN_VALUE }?.let { decay(now - it, FRESHNESS_HALF_LIFE_DAYS) } ?: 0.0
            p.feedUrl to (affinity[p.feedUrl] ?: 0.0) + freshness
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
        progress.filter { it.completed }.forEach {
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
    ): Double {
        val published = row.episode.publishedAtEpochMs
        val freshness = if (published != null) decay(now - published, freshnessHalfLifeDays) else UNDATED_FRESHNESS
        val downloadBoost = downloadedAgoMs?.let { DOWNLOAD_BASE + DOWNLOAD_RECENT * decay(it, DOWNLOAD_HALF_LIFE_DAYS) } ?: 0.0
        val weight = if (isTrailer(row.episode)) TRAILER_WEIGHT else 1.0
        val base = freshness * (1 + affinity) * weight + downloadBoost
        val p = row.progress
        return if (p != null && isStarted(p, now)) {
            base + RESUME_BASE + RESUME_RECENT * decay(now - p.updatedAtEpochMs, RESUME_HALF_LIFE_DAYS)
        } else {
            base
        }
    }

    /** The show's usual gap between episodes, in days: the median of its newest ten's (a week when it can't tell). */
    internal fun cadenceDays(episodes: List<Episode>): Double {
        val dates = episodes.mapNotNull { it.publishedAtEpochMs }.sortedDescending().take(11)
        if (dates.size < 3) return 7.0
        val gaps = dates.zipWithNext { a, b -> (a - b).toDouble() / DAY }.filter { it > 0 }.sorted()
        if (gaps.isEmpty()) return 7.0
        return gaps[gaps.size / 2]
    }

    private fun isTrailer(episode: Episode): Boolean {
        val seconds = episode.durationSeconds ?: return false
        return seconds <= TRAILER_MAX_SECONDS && "trailer" in episode.title.lowercase()
    }

    /** Completed, or played to its last couple of minutes: nothing left to come back to. */
    private fun isDone(p: PlaybackProgress?, episode: Episode): Boolean {
        if (p == null) return false
        if (p.completed) return true
        val length = p.durationMs.takeIf { it > 0 } ?: episode.durationSeconds?.times(1000) ?: return false
        return p.positionMs >= length * NEARLY_DONE_SHARE || (p.positionMs > 0 && length - p.positionMs <= NEARLY_DONE_LEFT_MS)
    }

    private fun reason(row: EpisodeRow, affinity: Double, now: Long, downloaded: Boolean): UpNextReason {
        val published = row.episode.publishedAtEpochMs
        return when {
            isStarted(row.progress, now) -> UpNextReason.ContinueListening
            downloaded -> UpNextReason.Downloaded
            published != null && now - published <= NEW_WITHIN_MS -> UpNextReason.New
            affinity >= FREQUENT_AFFINITY -> UpNextReason.FrequentShow
            else -> UpNextReason.Latest
        }
    }

    /** Under way: played some, not to the end, and not merely tried a while ago (a tenth or less, a month back). */
    private fun isStarted(p: PlaybackProgress?, now: Long): Boolean {
        if (p == null || p.completed || p.positionMs <= 0) return false
        val share = if (p.durationMs > 0) p.positionMs.toDouble() / p.durationMs else 1.0
        return share > ABANDONED_SHARE || now - p.updatedAtEpochMs < ABANDONED_AFTER_MS
    }

    private fun decay(ageMs: Long, halfLifeDays: Double): Double =
        0.5.pow(ageMs.coerceAtLeast(0) / (halfLifeDays * DAY))
}
