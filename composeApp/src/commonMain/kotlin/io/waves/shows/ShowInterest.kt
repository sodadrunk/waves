package io.waves.shows

import io.waves.model.Episode
import io.waves.model.EpisodeId
import io.waves.model.HistoryEntry
import io.waves.model.PlaybackProgress

/**
 * What the listener makes of a show's episodes as they come out: played, or passed over. Home ranks by it and the
 * "shows you play" notifications go by it.
 *
 * An episode counts as *played* once a fair part of it was heard (a tenth, or any of one whose length isn't known),
 * and as *passed over* when it was marked played unheard, or was left unplayed for [GRACE_DAYS] after coming out
 * while the show was followed. Episodes still within those days, and ones from before the show was followed, say
 * nothing either way.
 */
object ShowInterest {
    /** The newest episodes looked at. */
    private const val RECENT = 12

    /** How long an unplayed episode has before it counts as passed over. */
    private const val GRACE_DAYS = 7

    /** A share heard that counts as having played the episode. */
    private const val HEARD_SHARE = 0.1

    /** Weight of the assumption that half of a show's episodes get played, in episodes each way. */
    private const val PRIOR = 1.0

    /** A [playRate] from which a show counts as one the listener plays. */
    private const val PLAYS_FROM = 0.3

    /** Listening sessions within [LATELY_DAYS] that make a show one the listener plays, whatever its [playRate]. */
    private const val LATELY_SESSIONS = 2
    private const val LATELY_DAYS = 30

    /**
     * The share of the show's recent episodes that were played, from 0 to 1, pulled towards a half while there is
     * little to go by: one played and none passed over gives two thirds, twelve played gives 0.93, twelve passed
     * over 0.07. Null with nothing to go by.
     *
     * @param heard episodes with a listening session in the history, for those without a saved position.
     * @param followedAt when the show was followed. Unknown (null), only episodes since the oldest one played count
     *   as passed over.
     */
    fun playRate(
        episodes: List<Episode>,
        progress: Map<EpisodeId, PlaybackProgress>,
        heard: Set<EpisodeId>,
        now: Long,
        followedAt: Long?,
    ): Double? {
        val recent = episodes.filter { it.publishedAtEpochMs != null }.sortedByDescending { it.publishedAtEpochMs }.take(RECENT)
        fun played(e: Episode): Boolean = progress[e.id]?.let { wasHeard(it, e) } ?: (e.id in heard)
        val since = followedAt ?: recent.filter(::played).minOfOrNull { it.publishedAtEpochMs!! } ?: Long.MAX_VALUE
        var played = 0
        var passed = 0
        for (e in recent) {
            val published = e.publishedAtEpochMs!!
            when {
                played(e) -> played++
                progress[e.id]?.completed == true -> passed++
                published >= since && now - published > GRACE_DAYS * ShowCadence.DAY_MS -> passed++
            }
        }
        if (played + passed == 0) return null
        return (played + PRIOR) / (played + passed + 2 * PRIOR)
    }

    /**
     * Whether the listener plays this show: most of what it puts out ([playRate], a show with nothing to go by
     * counting as played), or something of it lately (two sessions within a month).
     */
    fun plays(
        feedUrl: String,
        episodes: List<Episode>,
        progress: Map<EpisodeId, PlaybackProgress>,
        history: List<HistoryEntry>,
        now: Long,
        followedAt: Long?,
    ): Boolean {
        val sessions = history.filter { it.episodeId.feedUrl == feedUrl }
        val lately = sessions.count { now - it.playedAtEpochMs <= LATELY_DAYS * ShowCadence.DAY_MS }
        if (lately >= LATELY_SESSIONS) return true
        val rate = playRate(episodes, progress, sessions.mapTo(HashSet()) { it.episodeId }, now, followedAt)
        return rate == null || rate >= PLAYS_FROM
    }

    /** Whether a fair part of [episode] was heard: more than a tenth, or any of one whose length isn't known. */
    fun wasHeard(p: PlaybackProgress, episode: Episode): Boolean {
        if (p.positionMs <= 0) return false
        val length = p.durationMs.takeIf { it > 0 } ?: episode.durationSeconds?.times(1000)?.takeIf { it > 0 } ?: return true
        return p.positionMs.toDouble() / length > HEARD_SHARE
    }
}
