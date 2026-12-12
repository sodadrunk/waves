package io.waves.shows

import io.waves.model.Episode
import io.waves.model.EpisodeId
import io.waves.model.HistoryEntry
import io.waves.model.PlaybackProgress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ShowInterestTest {
    private val day = 24 * 60 * 60 * 1000L
    private val now = 1_000 * day
    private val feed = "https://a.example/feed"

    private fun ep(n: Int, ageDays: Double) = Episode(
        guid = "g$n", podcastFeedUrl = feed, title = "#$n", audioUrl = "$feed/$n.mp3",
        publishedAtEpochMs = now - (ageDays * day).toLong(), durationSeconds = 1800,
    )

    /** One a week, the newest three days old. */
    private val weekly = (0..11).map { ep(it, 3.0 + 7 * it) }

    private fun heard(e: Episode, share: Double = 1.0, completed: Boolean = share >= 1.0) =
        PlaybackProgress(e.id, (1_800_000 * share).toLong(), 1_800_000, completed, now)

    private fun rate(progress: List<PlaybackProgress>, followedAt: Long?, heard: Set<EpisodeId> = emptySet()) =
        ShowInterest.playRate(weekly, progress.associateBy { it.episodeId }, heard, now, followedAt)

    @Test
    fun theRateIsTheShareOfRecentEpisodesPlayedPulledTowardsAHalf() {
        val followedLongAgo = now - 400 * day
        // The newest, three days old, isn't passed over yet: eleven count.
        assertEquals(1.0 / 13, rate(emptyList(), followedLongAgo))
        assertEquals(13.0 / 14, rate(weekly.map { heard(it) }, followedLongAgo))
        assertEquals(4.0 / 13, rate(weekly.drop(1).take(3).map { heard(it) }, followedLongAgo))
    }

    @Test
    fun episodesFromBeforeTheShowWasFollowedAreNotHeldAgainstIt() {
        // Followed five weeks ago: four came out since and went unplayed.
        assertEquals(1.0 / 6, rate(emptyList(), followedAt = now - 35 * day))
        // Just followed: nothing to go by.
        assertNull(rate(emptyList(), followedAt = now))
        // An older one played all the same counts for the show.
        assertEquals(2.0 / 3, rate(listOf(heard(weekly[8])), followedAt = now))
    }

    @Test
    fun withoutAFollowTimeOnlyEpisodesSinceTheOldestPlayedCount() {
        assertNull(rate(emptyList(), followedAt = null))
        // #4 played; #1 to #3 since then unplayed (the newest, #0, has its days yet).
        assertEquals(2.0 / 6, rate(listOf(heard(weekly[4])), followedAt = null))
    }

    @Test
    fun markedPlayedUnheardIsPassedOverAtOnceAndBarelyStartedIsNotPlayed() {
        val dismissed = PlaybackProgress(weekly[0].id, 0, 1_800_000, completed = true, updatedAtEpochMs = now)
        assertEquals(1.0 / 3, rate(listOf(dismissed), followedAt = now))
        // A twentieth heard: not played, and inside its days not passed over either.
        assertNull(rate(listOf(heard(weekly[0], share = 0.05)), followedAt = now))
        // Half heard, then marked played: played.
        assertEquals(2.0 / 3, rate(listOf(heard(weekly[0], share = 0.5, completed = true)), followedAt = now))
        // No saved position (a stream that was on air), but a session in the history: played.
        assertEquals(2.0 / 3, rate(emptyList(), followedAt = now, heard = setOf(weekly[0].id)))
    }

    @Test
    fun aShowCountsAsPlayedByItsRateOrByListeningLately() {
        val followedLongAgo = now - 400 * day
        fun plays(progress: List<PlaybackProgress>, history: List<HistoryEntry> = emptyList(), followedAt: Long? = followedLongAgo) =
            ShowInterest.plays(feed, weekly, progress.associateBy { it.episodeId }, history, now, followedAt)
        fun session(n: Int, ageDays: Int) = HistoryEntry(EpisodeId(feed, "old$n"), "Old", "Show", now - ageDays * day, "d")

        assertFalse(plays(emptyList()))
        assertTrue(plays(weekly.drop(1).take(4).map { heard(it) }))
        assertFalse(plays(weekly.drop(1).take(2).map { heard(it) }))
        // Nothing to go by: counted in.
        assertTrue(plays(emptyList(), followedAt = now))
        // Its new episodes go unplayed, but two old ones were listened to this month.
        assertTrue(plays(emptyList(), history = listOf(session(1, 2), session(2, 20))))
        assertFalse(plays(emptyList(), history = listOf(session(1, 2), session(2, 40))))
        // Sessions of another show don't count.
        assertFalse(plays(emptyList(), history = List(3) { HistoryEntry(EpisodeId("https://b.example/feed", "x$it"), "X", "B", now - day, "d") }))
    }
}
