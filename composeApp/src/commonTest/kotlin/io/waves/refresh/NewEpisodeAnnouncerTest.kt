package io.waves.refresh

import io.waves.data.NewEpisodeNotifications
import io.waves.data.UserSettings
import io.waves.model.Episode
import io.waves.model.HistoryEntry
import io.waves.model.PlaybackProgress
import io.waves.model.Podcast
import io.waves.sync.ShowSettingsRecord
import io.waves.ui.fake.InMemoryLibraryRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class NewEpisodeAnnouncerTest {
    private val hour = 60 * 60 * 1000L
    private val day = 24 * hour

    /** Midnight UTC of some day; the tests' clock runs from here. */
    private val midnight = 20_000 * day
    private var now = midnight + 10 * hour

    private val a = Podcast("https://a.example/feed", "Alpha")
    private val b = Podcast("https://b.example/feed", "Beta")
    private val c = Podcast("https://c.example/feed", "Gamma")

    private fun episode(podcast: Podcast, n: Int, ageDays: Double = 0.0) = Episode(
        guid = "g$n", podcastFeedUrl = podcast.feedUrl, title = "${podcast.title} #$n", audioUrl = "https://x/$n.mp3",
        publishedAtEpochMs = now - (ageDays * day).toLong(), durationSeconds = 1800, description = "Notes",
    )

    private fun update(podcast: Podcast, vararg n: Int) = PodcastUpdate(podcast, n.map { episode(podcast, it) })

    /** What reached the user: "alert", "quiet" or "summary", with the feeds' episode guids. */
    private class Sent : RefreshNotifier {
        val log = mutableListOf<Pair<String, Map<String, List<String>>>>()
        var cleared = 0
        private fun guids(updates: List<PodcastUpdate>) = updates.associate { it.podcast.title to it.newEpisodes.map { e -> e.guid } }
        override fun notifyNewEpisodes(updates: List<PodcastUpdate>, quiet: Boolean) {
            log += (if (quiet) "quiet" else "alert") to guids(updates)
        }
        override fun notifySummary(updates: List<PodcastUpdate>) {
            log += "summary" to guids(updates)
        }
        var kept = emptySet<String>()
        override fun clear(keep: Set<String>) {
            cleared++
            kept = keep
        }
    }

    private var settings = UserSettings(newEpisodes = NewEpisodeNotifications.EveryShow)
    private val library = InMemoryLibraryRepository(clock = { now })
    private val sent = Sent()
    private val digest = InMemoryDigestStore()

    /** Set, the next read of what's held is cut short, as by Home going out of view just then. */
    private var cutShort = false
    private val store = object : DigestStore {
        override suspend fun load(): DigestState {
            if (cutShort) {
                cutShort = false
                throw CancellationException("Home left")
            }
            return digest.load()
        }
        override suspend fun save(state: DigestState) = digest.save(state)
    }
    private var attended = true
    private val announcer =
        NewEpisodeAnnouncer(library, { settings }, sent, store, clock = { now }, timeZone = { TimeZone.UTC }, attended = { attended })

    @Test
    fun everyShowAlertsButNotOneWithItsBellOffNorAnEpisodeAlreadyPlayed() = runTest {
        library.setShowSettings(ShowSettingsRecord(b.feedUrl, notify = false, updatedAtEpochMs = now))
        // Heard on another device before this one found it.
        library.saveProgress(PlaybackProgress(episode(a, 2).id, 60_000, 1_800_000, updatedAtEpochMs = now))

        announcer.announce(listOf(update(a, 1, 2), update(b, 1)))
        announcer.announce(listOf(update(b, 2)))
        announcer.announce(emptyList())

        assertEquals(listOf("alert" to mapOf("Alpha" to listOf("g1"))), sent.log)
    }

    @Test
    fun offSendsNothing() = runTest {
        settings = UserSettings(newEpisodes = NewEpisodeNotifications.Off)
        announcer.announce(listOf(update(a, 1)))
        assertTrue(sent.log.isEmpty())
    }

    @Test
    fun showsYouPlayAlertAndTheOthersComeQuietly() = runTest {
        settings = UserSettings(newEpisodes = NewEpisodeNotifications.ShowsYouPlay)
        // Both followed two months back. Alpha's episodes get played; Beta's have gone unplayed since.
        now -= 60 * day
        library.subscribe(a)
        library.subscribe(b)
        now += 60 * day
        val alphas = (1..4).map { episode(a, it, ageDays = 10.0 * it) }
        val betas = (1..4).map { episode(b, it, ageDays = 10.0 * it) }
        library.upsertEpisodes(a.feedUrl, alphas)
        library.upsertEpisodes(b.feedUrl, betas)
        alphas.forEach { library.saveProgress(PlaybackProgress(it.id, 1_800_000, 1_800_000, completed = true, updatedAtEpochMs = now)) }

        announcer.announce(listOf(update(a, 9), update(b, 9)))

        assertEquals(listOf("alert" to mapOf("Alpha" to listOf("g9")), "quiet" to mapOf("Beta" to listOf("g9"))), sent.log)
    }

    @Test
    fun aShowJustFollowedAndOnePlayedLatelyBothCountAsPlayed() = runTest {
        settings = UserSettings(newEpisodes = NewEpisodeNotifications.ShowsYouPlay)
        library.subscribe(a) // just now: nothing to go by yet
        now -= 60 * day
        library.subscribe(b)
        now += 60 * day
        // Beta's newest go unplayed, but two older ones were listened to this month.
        library.upsertEpisodes(b.feedUrl, (1..4).map { episode(b, it, ageDays = 10.0 * it) })
        repeat(2) { library.addHistory(HistoryEntry(episode(b, 50 + it).id, "Old", b.title, now - (it + 1) * day, "d")) }

        announcer.announce(listOf(update(a, 9), update(b, 9)))

        assertEquals(listOf("alert" to mapOf("Alpha" to listOf("g9"), "Beta" to listOf("g9"))), sent.log)
    }

    @Test
    fun nothingIsSentWhileHomeIsInViewAndSeeingHomeClearsWhatWasSent() = runTest {
        announcer.homeInView = true
        announcer.announce(listOf(update(a, 1)))
        assertTrue(sent.log.isEmpty())

        // Home on a screen nobody is at shows nobody anything.
        attended = false
        announcer.announce(listOf(update(a, 2)))
        assertEquals(1, sent.log.size)

        attended = true
        announcer.homeInView = false
        announcer.announce(listOf(update(a, 3)))
        assertEquals(2, sent.log.size)
        announcer.seen()
        assertEquals(1, sent.cleared)
    }

    @Test
    fun seeingHomeCutShortIsDoneTheNextTime() = runTest {
        announcer.announce(listOf(update(a, 1)))
        cutShort = true
        assertFailsWith<CancellationException> { announcer.seen() }
        assertEquals(0, sent.cleared)

        announcer.seen()
        assertEquals(1, sent.cleared)
        // Done, it isn't done over.
        announcer.seen()
        assertEquals(1, sent.cleared)
    }

    @Test
    fun aShowKeptOutOfHomeIsToldOfWhileHomeIsInViewAndStaysWhenHomeIsSeen() = runTest {
        library.setShowSettings(ShowSettingsRecord(b.feedUrl, inHome = false, updatedAtEpochMs = now))
        announcer.homeInView = true
        announcer.announce(listOf(update(a, 1), update(b, 1)))
        assertEquals(listOf("alert" to mapOf("Beta" to listOf("g1"))), sent.log)

        announcer.seen()
        assertEquals(setOf(b.feedUrl), sent.kept)

        // Held for the summary, Beta's stay held when Home is seen.
        settings = UserSettings(newEpisodes = NewEpisodeNotifications.DailySummary, summaryHour = 8)
        announcer.homeInView = false
        announcer.announce(listOf(update(a, 2), update(b, 2)))
        announcer.seen()
        assertEquals(listOf("Beta"), digest.load().held.map { it.podcast.title })
    }

    @Test
    fun theDailySummaryHoldsEpisodesUntilItsHourThenSendsThemAsOne() = runTest {
        settings = UserSettings(newEpisodes = NewEpisodeNotifications.DailySummary, summaryHour = 8)
        library.subscribe(a)
        library.subscribe(b)
        // 10:00, the summary only just chosen: the first one is tomorrow's.
        announcer.announce(listOf(update(a, 1)))
        now += 5 * hour
        announcer.announce(listOf(update(b, 1), update(a, 2)))
        now += 5 * hour // 20:00
        announcer.announce(emptyList())
        assertTrue(sent.log.isEmpty())
        // The notes aren't kept.
        assertTrue(digest.load().held.all { u -> u.newEpisodes.all { it.description == null } })

        // 08:05 the next day: out they go, with the one found just then.
        now = midnight + day + 8 * hour + 5 * 60_000
        announcer.announce(listOf(update(b, 2)))
        assertEquals(listOf("summary" to mapOf("Beta" to listOf("g2", "g1"), "Alpha" to listOf("g2", "g1"))), sent.log)
        assertTrue(digest.load().held.isEmpty())

        // Found after the summary went out: for tomorrow's.
        now += hour
        announcer.announce(listOf(update(a, 3)))
        assertEquals(1, sent.log.size)
        now = midnight + 2 * day + 9 * hour
        announcer.announce(emptyList())
        assertEquals("summary" to mapOf("Alpha" to listOf("g3")), sent.log.last())

        // A day with nothing to tell of sends nothing; nor does the same hour send twice.
        now = midnight + 3 * day + 9 * hour
        announcer.announce(emptyList())
        now += hour
        announcer.announce(listOf(update(b, 3)))
        assertEquals(2, sent.log.size)
        now = midnight + 5 * day + 8 * hour
        announcer.announce(emptyList())
        assertEquals("summary" to mapOf("Beta" to listOf("g3")), sent.log.last())
        // Nothing held when the hour comes, but something found right then: it goes out.
        now = midnight + 6 * day + 8 * hour
        announcer.announce(listOf(update(a, 4)))
        assertEquals("summary" to mapOf("Alpha" to listOf("g4")), sent.log.last())
    }

    @Test
    fun theSummaryLeavesOutWhatGotPlayedSilencedOrUnfollowedWhileItWasHeld() = runTest {
        settings = UserSettings(newEpisodes = NewEpisodeNotifications.DailySummary, summaryHour = 8)
        listOf(a, b, c).forEach { library.subscribe(it) }
        announcer.announce(listOf(update(a, 1, 2), update(b, 1), update(c, 1)))
        // Played on another device, Beta's bell turned off and Gamma unfollowed, before the hour came.
        library.saveProgress(PlaybackProgress(episode(a, 1).id, 1_800_000, 1_800_000, completed = true, updatedAtEpochMs = now))
        library.setShowSettings(ShowSettingsRecord(b.feedUrl, notify = false, updatedAtEpochMs = now))
        library.unsubscribe(c.feedUrl)

        now = midnight + day + 9 * hour
        announcer.announce(emptyList())
        assertEquals(listOf("summary" to mapOf("Alpha" to listOf("g2"))), sent.log)
    }

    @Test
    fun aSummaryWhoseHourComesWithHomeInViewLeavesOutWhatHomeLists() = runTest {
        settings = UserSettings(newEpisodes = NewEpisodeNotifications.DailySummary, summaryHour = 8)
        library.subscribe(a)
        library.subscribe(b)
        library.setShowSettings(ShowSettingsRecord(b.feedUrl, inHome = false, updatedAtEpochMs = now))
        announcer.announce(listOf(update(a, 1), update(b, 1)))

        // 08:05 the next day, the app just opened on Home: the look comes before Home counts as seen.
        now = midnight + day + 8 * hour + 5 * 60_000
        announcer.homeInView = true
        announcer.announce(listOf(update(a, 2)))
        assertEquals(listOf("summary" to mapOf("Beta" to listOf("g1"))), sent.log)
        assertTrue(digest.load().held.isEmpty())

        // Before its hour, what's held of the shows Home lists goes the same way, without a summary.
        announcer.homeInView = false
        now += hour
        announcer.announce(listOf(update(a, 3), update(b, 2)))
        announcer.homeInView = true
        announcer.announce(emptyList())
        assertEquals(listOf("Beta"), digest.load().held.map { it.podcast.title })
        assertEquals(1, sent.log.size)
    }

    @Test
    fun seeingHomeEmptiesTheSummaryAndChoosingAnotherWayStartsItOver() = runTest {
        settings = UserSettings(newEpisodes = NewEpisodeNotifications.DailySummary, summaryHour = 8)
        announcer.announce(listOf(update(a, 1)))
        announcer.seen()
        now = midnight + day + 9 * hour
        announcer.announce(emptyList())
        assertTrue(sent.log.isEmpty())

        announcer.announce(listOf(update(a, 2)))
        settings = UserSettings(newEpisodes = NewEpisodeNotifications.EveryShow)
        announcer.announce(emptyList())
        assertEquals(DigestState(), digest.load())
        assertTrue(sent.log.isEmpty())

        // Chosen again days later, past its hour: what's found waits for the next one all the same.
        now = midnight + 4 * day + 10 * hour
        settings = UserSettings(newEpisodes = NewEpisodeNotifications.DailySummary, summaryHour = 8)
        announcer.announce(listOf(update(a, 3)))
        assertTrue(sent.log.isEmpty())
        assertEquals(listOf("g3"), digest.load().held.single().newEpisodes.map { it.guid })
    }

    @Test
    fun theSummaryTimeIsTodaysHourOnceItHasComeElseYesterdays() {
        val zone = TimeZone.UTC
        assertEquals(midnight + 8 * hour, NewEpisodeAnnouncer.lastSummaryTime(midnight + 8 * hour, 8, zone))
        assertEquals(midnight + 8 * hour, NewEpisodeAnnouncer.lastSummaryTime(midnight + 23 * hour, 8, zone))
        assertEquals(midnight - 16 * hour, NewEpisodeAnnouncer.lastSummaryTime(midnight + 7 * hour, 8, zone))
        // In a zone eight hours ahead, 08:00 there is midnight UTC.
        assertEquals(midnight, NewEpisodeAnnouncer.lastSummaryTime(midnight + hour, 8, TimeZone.of("Asia/Shanghai")))
    }
}
