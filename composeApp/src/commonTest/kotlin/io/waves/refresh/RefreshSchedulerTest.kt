package io.waves.refresh

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalCoroutinesApi::class)
class RefreshSchedulerTest {
    private val start = 1_000_000_000_000L

    @Test
    fun looksOnStartThenEveryPeriodAndOnDemandFetchingOnlyWhatIsDue() = runTest {
        val feeds = FakeFeeds().apply { feeds["a"] = emptyList() }
        val library = RefreshFakeLibrary(listOf(podcast("a")))
        val results = mutableListOf<RefreshResult>()
        val scheduler = RefreshScheduler(
            // The feed has no dated episodes to tell its rhythm by: due every three hours.
            FeedRefresher(feeds, library, clock = { start + currentTime }),
            backgroundScope,
            onResult = { results += it },
            period = 15.minutes,
        )

        scheduler.start()
        runCurrent()
        assertEquals(1, feeds.fetches)
        assertEquals(listOf(1), results.map { it.total })

        // Looked at every quarter of an hour, fetched once it is due.
        advanceTimeBy(2.hours + 50.minutes)
        runCurrent()
        assertEquals(1, feeds.fetches)
        assertEquals(12, results.size)
        advanceTimeBy(20.minutes)
        runCurrent()
        assertEquals(2, feeds.fetches)

        // A look asked for finds nothing due; a show followed meanwhile is.
        scheduler.refreshNow()
        runCurrent()
        assertEquals(2, feeds.fetches)
        feeds.feeds["b"] = listOf(episode("b", "new", start + currentTime - 1))
        library.subscribe(podcast("b"))
        scheduler.refreshNow()
        runCurrent()
        assertEquals(3, feeds.fetches)
        assertEquals(listOf("new"), results.last().updates.single().newEpisodes.map { it.guid })

        scheduler.stop()
        advanceTimeBy(5.hours)
        assertEquals(3, feeds.fetches)
    }

    @Test
    fun aLookOfItsOwnIsWhatTheLoopRuns() = runTest {
        val feeds = FakeFeeds().apply { feeds["a"] = emptyList() }
        val results = mutableListOf<RefreshResult>()
        val found = RefreshResult(start, start, total = 7, updates = emptyList(), failures = emptyList())
        var looks = 0
        val scheduler = RefreshScheduler(
            FeedRefresher(feeds, RefreshFakeLibrary(listOf(podcast("a"))), clock = { start + currentTime }),
            backgroundScope,
            onResult = { results += it },
            period = 1.hours,
            look = {
                looks++
                found
            },
        )

        scheduler.start()
        runCurrent()
        scheduler.refreshNow()
        runCurrent()
        assertEquals(2, looks)
        assertEquals(listOf(found, found), results)
        assertEquals(0, feeds.fetches)
        scheduler.stop()
    }

    @Test
    fun staysQuietWhileDisabled() = runTest {
        val feeds = FakeFeeds().apply { feeds["a"] = emptyList() }
        val enabled = MutableStateFlow(false)
        val scheduler = RefreshScheduler(
            FeedRefresher(feeds, RefreshFakeLibrary(listOf(podcast("a"))), clock = { start + currentTime }),
            backgroundScope,
            period = 1.hours,
            enabled = enabled,
            initiallyEnabled = false,
        )
        scheduler.start()
        runCurrent()
        scheduler.refreshNow()
        runCurrent()
        assertEquals(0, feeds.fetches)

        enabled.value = true
        runCurrent()
        assertEquals(1, feeds.fetches)

        enabled.value = false
        advanceTimeBy(5.hours)
        runCurrent()
        assertEquals(1, feeds.fetches)
    }
}
