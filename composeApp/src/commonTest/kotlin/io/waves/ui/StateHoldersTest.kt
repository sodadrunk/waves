package io.waves.ui

import io.waves.data.UserSettings
import io.waves.download.DownloadStatus
import io.waves.download.DownloadInfo
import io.waves.data.normalizeRegion
import io.waves.feed.Feed
import io.waves.feed.FeedRepository
import io.waves.model.EpisodeId
import io.waves.model.HistoryEntry
import io.waves.model.PlaybackProgress
import io.waves.model.Podcast
import io.waves.sync.AuthState
import io.waves.sync.SyncStatus
import io.waves.ui.fake.FakeGoogleAuth
import io.waves.ui.fake.FakeSyncService
import io.waves.ui.fake.InMemoryLibraryRepository
import io.waves.ui.fake.InMemorySettingsStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Like advanceUntilIdle, but also drives work in backgroundScope (which advanceUntilIdle ignores). */
@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.settle() {
    advanceTimeBy(5_000)
    runCurrent()
}

@OptIn(ExperimentalCoroutinesApi::class)
class DiscoverStateTest {
    @Test
    fun loadsTopCharts() = runTest {
        val s = DiscoverState(RecordingDirectory(listOf(podcastA, podcastB)), backgroundScope)
        settle()
        assertEquals(listOf(podcastA, podcastB), s.state.value.topShows.map { it.podcast })
        assertFalse(s.state.value.topLoading)
    }

    @Test
    fun aTopEpisodeIsLookedUpOnceAndPlaysWithoutLookingAgain() = runTest {
        val found = io.waves.model.Episode(guid = "g", podcastFeedUrl = podcastA.feedUrl, title = "E", audioUrl = "a.mp3", durationSeconds = 600)
        val asked = mutableListOf<Long>()
        val dir = object : io.waves.search.PodcastDirectory by RecordingDirectory(listOf(podcastA)) {
            override suspend fun playable(episode: io.waves.search.ChartEpisode, country: String) =
                (podcastA to found).takeIf { asked.add(episode.appleId); episode.appleId == 1L }
        }
        val s = DiscoverState(dir, backgroundScope)
        val top = io.waves.search.ChartEpisode("E", "A", null, showAppleId = 9, appleId = 1)
        val gone = io.waves.search.ChartEpisode("F", "A", null, showAppleId = 9, appleId = 2)
        s.lookUpTopEpisode(top)
        s.lookUpTopEpisode(top)
        s.lookUpTopEpisode(gone)
        settle()
        assertEquals(found, s.state.value.playableEpisodes[1L]?.second)
        assertEquals(setOf(2L), s.state.value.missingEpisodes)
        var played: io.waves.model.Episode? = null
        s.playTopEpisode(top, { e, _ -> played = e }) {}
        assertEquals(found, played)
        assertEquals(listOf(1L, 2L), asked)
    }

    @Test
    fun aTopEpisodeAppleDoesntListYetIsFoundInItsShowsFeed() = runTest {
        val fresh = io.waves.model.Episode(guid = "new", podcastFeedUrl = podcastA.feedUrl, title = "#2574 – Guests", audioUrl = "n.mp3", durationSeconds = 9854)
        val dir = object : io.waves.search.PodcastDirectory by RecordingDirectory(listOf(podcastA.copy(appleId = 9))) {
            override suspend fun playable(episode: io.waves.search.ChartEpisode, country: String) = null
        }
        val fetched = mutableListOf<String>()
        val s = DiscoverState(dir, backgroundScope, fetchFeed = { url ->
            fetched += url
            io.waves.feed.Feed(podcastA, listOf(fresh))
        })
        s.lookUpTopEpisode(io.waves.search.ChartEpisode("#2574  – guests", "A", null, showAppleId = 9, appleId = 1))
        settle()
        assertEquals(fresh, s.state.value.playableEpisodes[1L]?.second)
        assertEquals(listOf(podcastA.feedUrl), fetched)
    }

    @Test
    fun aTopEpisodeStoredAlreadyNeedsNoLookup() = runTest {
        val stored = io.waves.model.Episode(guid = "s", podcastFeedUrl = podcastA.feedUrl, title = "E", audioUrl = "s.mp3", durationSeconds = 60)
        var asked = false
        val dir = object : io.waves.search.PodcastDirectory by RecordingDirectory(listOf(podcastA.copy(appleId = 9))) {
            override suspend fun playable(episode: io.waves.search.ChartEpisode, country: String): Pair<io.waves.model.Podcast, io.waves.model.Episode>? {
                asked = true
                return null
            }
        }
        val s = DiscoverState(dir, backgroundScope, storedEpisodes = { if (it == podcastA.feedUrl) listOf(stored) else emptyList() })
        // The chart's show lookup gives the show (and its feed) the stored episodes are found under.
        val top = io.waves.search.ChartEpisode("E", "A", null, showAppleId = 9, appleId = 1)
        s.seedEpisodeShows(mapOf(9L to podcastA))
        s.lookUpTopEpisode(top)
        settle()
        assertEquals(stored, s.state.value.playableEpisodes[1L]?.second)
        assertFalse(asked)
    }

    @Test
    fun refreshWithoutAQueryReloadsTopCharts() = runTest {
        val dir = RecordingDirectory(listOf(podcastA), failTop = true)
        val s = DiscoverState(dir, backgroundScope)
        settle()
        dir.failTop = false
        s.refresh()
        settle()
        assertEquals(2, dir.topCountries.size)
        assertEquals(listOf(podcastA), s.state.value.topShows.map { it.podcast })
        assertNull(s.state.value.topError)
        assertTrue(dir.searches.isEmpty())
    }

    @Test
    fun refreshRerunsTheCurrentSearch() = runTest {
        val dir = RecordingDirectory(listOf(podcastA, podcastB))
        val s = DiscoverState(dir, backgroundScope)
        s.onQueryChange(" alpha ")
        settle()
        s.refresh()
        settle()
        assertEquals(listOf("alpha", "alpha"), dir.searches)
        assertEquals(1, dir.topCountries.size)
        assertEquals(listOf(podcastA), s.state.value.results)
        assertFalse(s.state.value.searching)
    }

    @Test
    fun topChartsErrorIsReported() = runTest {
        val s = DiscoverState(RecordingDirectory(emptyList(), failTop = true), backgroundScope)
        settle()
        assertEquals("offline", s.state.value.topError)
    }

    @Test
    fun searchIsDebounced() = runTest {
        val dir = RecordingDirectory(listOf(podcastA, podcastB))
        val s = DiscoverState(dir, backgroundScope, debounceMs = 300)
        runCurrent()
        s.onQueryChange("a")
        advanceTimeBy(100)
        s.onQueryChange("al")
        advanceTimeBy(100)
        s.onQueryChange("alpha")
        advanceTimeBy(100)
        assertTrue(dir.searches.isEmpty())
        settle()
        assertEquals(listOf("alpha"), dir.searches)
        assertEquals(listOf(podcastA), s.state.value.results)
        assertTrue(s.state.value.isSearching)

        s.clearQuery()
        settle()
        assertTrue(s.state.value.results.isEmpty())
        assertFalse(s.state.value.isSearching)
    }

    @Test
    fun applePodcastsUrlResolvesViaLookup() = runTest {
        val dir = RecordingDirectory(listOf(podcastA, podcastB))
        val s = DiscoverState(dir, backgroundScope)
        s.onQueryChange("https://podcasts.apple.com/us/podcast/beta-cast/id222?i=1000")
        settle()
        assertEquals(listOf(222L), dir.lookups)
        assertTrue(dir.searches.isEmpty())
        assertEquals(listOf(podcastB), s.state.value.results)
        assertTrue(s.state.value.resolvedFromUrl)
    }

    @Test
    fun youtubeLinkResolvesAsAShowAndSkipsAppleSearch() = runTest {
        val dir = RecordingDirectory(listOf(podcastA))
        val channel = Podcast(
            feedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=UCexampleChannel00000000",
            title = "Example Channel",
            artworkUrl = "https://yt3.example/a.jpg",
        )
        val seen = mutableListOf<String>()
        val s = DiscoverState(dir, backgroundScope, resolveYoutube = { seen += it; listOf(channel) })
        s.onQueryChange("https://www.youtube.com/@examplechannel/videos")
        settle()
        assertEquals(listOf("https://www.youtube.com/@examplechannel/videos"), seen)
        assertTrue(dir.searches.isEmpty())
        assertTrue(dir.lookups.isEmpty())
        assertEquals(listOf(channel), s.state.value.results)
        assertTrue(s.state.value.resolvedFromUrl)
    }

    @Test
    fun aLinkToAStreamOnAirAlsoOpensIt() = runTest {
        val channel = Podcast(feedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=UCexampleChannel00000000", title = "Example Channel")
        val archive = Podcast(feedUrl = "https://www.youtube.com/feeds/videos.xml?playlist_id=UULVexampleChannel00000000", title = "Example Channel · Lived")
        val stream = io.waves.youtube.LiveStream(archive, episode(archive, 1).copy(guid = "liveNow0001"))
        val opened = mutableListOf<io.waves.youtube.LiveStream>()
        val s = DiscoverState(
            RecordingDirectory(emptyList()), backgroundScope,
            resolveYoutube = { listOf(channel, archive) },
            resolveLive = { link -> stream.takeIf { "liveNow0001" in link } },
            onLive = { opened += it },
        )
        s.onQueryChange("https://www.youtube.com/watch?v=abcdefghijk")
        settle()
        assertTrue(opened.isEmpty(), "a recording's link only lists its channel")
        s.onQueryChange("https://www.youtube.com/watch?v=liveNow0001")
        settle()
        assertEquals(listOf(stream), opened)
        assertEquals(listOf(channel, archive), s.state.value.results)
        // The same link searched again (a refresh) opens nothing more.
        s.refresh()
        settle()
        assertEquals(1, opened.size)
        // Opened again from the results, its live archive still lists the stream first; the channel never does.
        assertEquals(stream.episode, s.liveOf(archive))
        assertEquals(null, s.liveOf(channel))
        s.onQueryChange("news")
        settle()
        assertEquals(null, s.liveOf(archive))
    }

    @Test
    fun creatorSearchListsOnlyTheCreatorsOwnShows() = runTest {
        val apple = Podcast(feedUrl = "https://example.com/nbc.xml", title = "NBC News Daily")
        val channel = Podcast(feedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=UCexampleChannel00000000", title = "NBC News")
        val archive = Podcast(feedUrl = "https://www.youtube.com/feeds/videos.xml?playlist_id=UULVexampleChannel00000000", title = "NBC News · Lived")
        val dir = RecordingDirectory(listOf(apple, channel))
        val s = DiscoverState(dir, backgroundScope)
        s.showCreator("NBC News", null)
        settle()
        assertEquals("NBC News", s.state.value.query)
        assertTrue(s.state.value.searching)
        assertTrue(s.state.value.results.isEmpty())

        s.showCreator("NBC News", listOf(channel, archive))
        assertEquals(listOf(channel, archive), s.state.value.results)
        assertFalse(s.state.value.searching)
        // A pull keeps them; nothing goes to Apple's search until the query changes.
        s.refresh()
        settle()
        assertEquals(listOf(channel, archive), s.state.value.results)
        assertTrue(dir.searches.isEmpty())

        s.onQueryChange("NBC")
        settle()
        assertEquals(listOf("NBC"), dir.searches)
        assertEquals(listOf(apple, channel), s.state.value.results)
    }

    @Test
    fun creatorWithNoShowsFoundIsSearchedFor() = runTest {
        val apple = Podcast(feedUrl = "https://example.com/nbc.xml", title = "NBC News Daily")
        val dir = RecordingDirectory(listOf(apple))
        val s = DiscoverState(dir, backgroundScope)
        s.showCreator("NBC News", null)
        settle()
        s.showCreator("NBC News", emptyList())
        settle()
        assertEquals(listOf("NBC News"), dir.searches)
        assertEquals(listOf(apple), s.state.value.results)
    }

    @Test
    fun youtubeLinkWithoutAResolverReportsUnavailable() = runTest {
        val dir = RecordingDirectory(listOf(podcastA))
        val s = DiscoverState(dir, backgroundScope)
        s.onQueryChange("https://youtu.be/firstVideo1")
        settle()
        assertTrue(dir.searches.isEmpty())
        assertEquals("YouTube links aren't available", s.state.value.searchError)
        assertTrue(s.state.value.results.isEmpty())
    }

    @Test
    fun injectedUrlParserIsUsed() = runTest {
        val dir = RecordingDirectory(listOf(podcastA))
        val s = DiscoverState(dir, backgroundScope, parseAppleUrl = { 111L })
        s.onQueryChange("https://podcasts.apple.com/whatever")
        settle()
        assertEquals(listOf(111L), dir.lookups)
        assertEquals(listOf(podcastA), s.state.value.results)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class PodcastDetailStateTest {
    private val episodes = listOf(episode(podcastA, 1), episode(podcastA, 2))
    private val feeds = MapFeedRepository(mapOf(podcastA.feedUrl to Feed(podcastA.copy(description = "fresh"), episodes)))
    private val library = InMemoryLibraryRepository()
    private val changes = Counter()

    @Test
    fun autoFetchUpsertsEpisodesNewestFirst() = runTest {
        val s = PodcastDetailState(podcastA, feeds, library, RecordingDirectory(emptyList()), backgroundScope, autoFetch = true, changes::inc)
        settle()
        assertEquals(listOf(podcastA.feedUrl), feeds.fetched)
        assertEquals(2, library.episodes(podcastA.feedUrl).first().size)
        assertEquals(listOf("g2", "g1"), s.state.value.episodes.map { it.episode.guid })
        assertEquals("fresh", s.state.value.podcast.description)
        assertFalse(s.state.value.refreshing)
    }

    @Test
    fun aStreamOnAirIsListedFirstOnItsShowsPage() = runTest {
        val live = episode(podcastA, 9).copy(guid = "liveNow0001", durationSeconds = null, publishedAtEpochMs = null)
        val s = PodcastDetailState(
            podcastA, feeds, library, RecordingDirectory(emptyList()), backgroundScope, autoFetch = true, live = live,
        )
        settle()
        val rows = s.state.value.episodes
        assertEquals(listOf("liveNow0001", "g2", "g1"), rows.map { it.episode.guid })
        assertEquals(listOf(true, false, false), rows.map { it.live })
        // It isn't one of the feed's episodes: nothing of it is stored.
        assertEquals(2, library.episodes(podcastA.feedUrl).first().size)
    }

    @Test
    fun aLiveArchivesPageListsWhatItsChannelHasOnAirFirstHoweverItIsOpened() = runTest {
        val channel = Podcast(feedUrl = "https://www.youtube.com/feeds/videos.xml?playlist_id=UULVexampleChannel00000000", title = "Example Channel · Lived")
        var onAir = listOf(episode(channel, 9).copy(guid = "liveNow0001"))
        val asked = mutableListOf<String>()
        val look: suspend (String) -> List<io.waves.model.Episode> = { id -> asked += id; onAir }
        library.upsertEpisodes(channel.feedUrl, listOf(episode(channel, 1)))
        val s = PodcastDetailState(channel, feeds, library, RecordingDirectory(emptyList()), backgroundScope, autoFetch = false, liveNow = look)
        settle()
        assertEquals(listOf("UCexampleChannel00000000"), asked)
        assertEquals(listOf(true, false), s.state.value.episodes.map { it.live })
        assertEquals("liveNow0001", s.state.value.episodes.first().episode.guid)

        // Looked at again on a refresh: the stream has ended.
        onAir = emptyList()
        s.refresh()
        settle()
        assertEquals(listOf(false), s.state.value.episodes.map { it.live })

        // Any other show is never asked about, the channel's own page included: its streams belong to its archive.
        asked.clear()
        val own = Podcast(feedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=UCexampleChannel00000000", title = "Example Channel")
        for (show in listOf(podcastA, own)) {
            PodcastDetailState(show, feeds, library, RecordingDirectory(emptyList()), backgroundScope, autoFetch = false, liveNow = look)
        }
        settle()
        assertTrue(asked.isEmpty())
    }

    @Test
    fun doesNotFetchWhenEpisodesStoredAndNotAutoFetch() = runTest {
        library.upsertEpisodes(podcastA.feedUrl, episodes)
        PodcastDetailState(podcastA, feeds, library, RecordingDirectory(emptyList()), backgroundScope, autoFetch = false)
        settle()
        assertTrue(feeds.fetched.isEmpty())
    }

    @Test
    fun reopeningARecentlyFetchedShowDoesNotFetchAgain() = runTest {
        var now = 0L
        val recent = RecentFetches(freshFor = 60.minutes, clock = { now })
        val open = { PodcastDetailState(podcastA, feeds, library, RecordingDirectory(emptyList()), backgroundScope, autoFetch = true, recentFetches = recent) }
        open()
        settle()
        now += 59.minutes.inWholeMilliseconds
        val reopened = open()
        settle()
        assertEquals(1, feeds.fetched.size)
        assertFalse(reopened.state.value.refreshing)
        assertEquals(2, reopened.state.value.episodes.size)
        now += 2.minutes.inWholeMilliseconds
        open()
        settle()
        assertEquals(2, feeds.fetched.size)
    }

    @Test
    fun openingWithJustATitleKeepsTheStoredCover() = runTest {
        library.rememberPodcast(podcastA.copy(artworkUrl = "https://a/cover.jpg", description = "stored"))
        library.upsertEpisodes(podcastA.feedUrl, episodes)
        val s = PodcastDetailState(
            Podcast(feedUrl = podcastA.feedUrl, title = podcastA.title), feeds, library,
            RecordingDirectory(emptyList()), backgroundScope, autoFetch = false,
        )
        settle()
        assertEquals("https://a/cover.jpg", s.state.value.podcast.artworkUrl)
        assertEquals("stored", s.state.value.podcast.description)
        assertEquals("https://a/cover.jpg", library.podcast(podcastA.feedUrl)?.artworkUrl)
    }

    @Test
    fun refreshingASubscribedShowStoresItsNewCover() = runTest {
        library.subscribe(podcastA.copy(artworkUrl = "https://a/old.jpg"))
        val fresh = MapFeedRepository(mapOf(podcastA.feedUrl to Feed(podcastA.copy(artworkUrl = "https://a/new.jpg"), episodes)))
        PodcastDetailState(podcastA, fresh, library, RecordingDirectory(emptyList()), backgroundScope, autoFetch = true)
        settle()
        assertEquals("https://a/new.jpg", library.subscriptions.first().single().artworkUrl)
    }

    @Test
    fun offlineListsOnlyPlayableEpisodes() = runTest {
        library.upsertEpisodes(podcastA.feedUrl, episodes)
        val playable = MutableStateFlow<Set<EpisodeId>?>(setOf(episodes[1].id))
        val s = PodcastDetailState(
            podcastA, feeds, library, RecordingDirectory(emptyList()), backgroundScope, autoFetch = false,
            offline = MutableStateFlow(true), playable = playable,
        )
        settle()
        assertEquals(listOf(episodes[1].id), s.state.value.episodes.map { it.episode.id })
        playable.value = null
        settle()
        assertEquals(episodes.size, s.state.value.episodes.size)
    }

    @Test
    fun subscribeToggleNotifiesLocalChange() = runTest {
        val s = PodcastDetailState(podcastA, feeds, library, RecordingDirectory(emptyList()), backgroundScope, autoFetch = true, changes::inc)
        settle()
        assertFalse(s.state.value.subscribed)
        s.toggleSubscribe()
        settle()
        assertTrue(s.state.value.subscribed)
        assertEquals(listOf(podcastA.feedUrl), library.subscriptions.first().map { it.feedUrl })
        s.toggleSubscribe()
        settle()
        assertFalse(s.state.value.subscribed)
        assertEquals(2, changes.count)
    }

    @Test
    fun fetchFailureShowsError() = runTest {
        val s = PodcastDetailState(podcastB, feeds, library, RecordingDirectory(emptyList()), backgroundScope, autoFetch = true)
        settle()
        assertNotNull(s.state.value.error)
        assertFalse(s.state.value.refreshing)
    }

    @Test
    fun blankFeedUrlIsResolvedViaLookup() = runTest {
        val chartEntry = Podcast(feedUrl = "", title = "Alpha Show", appleId = 111)
        val s = PodcastDetailState(chartEntry, feeds, library, RecordingDirectory(listOf(podcastA)), backgroundScope, autoFetch = true)
        settle()
        assertEquals(podcastA.feedUrl, s.state.value.podcast.feedUrl)
        assertEquals(2, s.state.value.episodes.size)
    }

    @Test
    fun progressAndPlayedStateAreExposed() = runTest {
        val s = PodcastDetailState(podcastA, feeds, library, RecordingDirectory(emptyList()), backgroundScope, autoFetch = true, changes::inc)
        settle()
        val row = s.state.value.episodes.first()
        library.saveProgress(PlaybackProgress(row.episode.id, 600_000, 600_000, true, 9))
        settle()
        assertTrue(s.state.value.episodes.first().played)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class HomeStateTest {
    @Test
    fun refreshReadsOnlyRecentEpisodesAndPreservesUnlistedHistory() = runTest {
        val library = InMemoryLibraryRepository()
        library.subscribe(podcastA)
        val older = episode(podcastA, 1)
        val recent = episode(podcastA, 2)
        library.upsertEpisodes(podcastA.feedUrl, listOf(older))
        val requests = mutableListOf<Pair<String, Int>>()
        val feeds = object : FeedRepository {
            override suspend fun fetch(feedUrl: String): Feed = error("Home must not fetch the full feed")
            override suspend fun fetchLatest(feedUrl: String, maxBytes: Int): Feed {
                requests += feedUrl to maxBytes
                return Feed(podcastA, listOf(recent), isComplete = false)
            }
        }
        val absent = mutableListOf<Set<EpisodeId>>()
        val home = HomeState(
            library, feeds, backgroundScope, onEpisodesAbsent = { absent += it }, workContext = EmptyCoroutineContext,
        )
        settle()
        home.refreshAll()
        settle()

        assertEquals(listOf(podcastA.feedUrl to FeedRepository.LATEST_BYTES), requests)
        assertEquals(setOf(older.id, recent.id), library.episodes(podcastA.feedUrl).first().map { it.id }.toSet())
        assertEquals(listOf(emptySet()), absent)
        assertNull(home.state.value.error)
        assertFalse(home.state.value.refreshing)
    }

    @Test
    fun refreshAllFetchesEverySubscriptionAndReportsFailures() = runTest {
        val library = InMemoryLibraryRepository()
        library.subscribe(podcastA)
        library.subscribe(podcastB)
        val feeds = MapFeedRepository(mapOf(podcastA.feedUrl to Feed(podcastA, listOf(episode(podcastA, 1)))))
        val s = HomeState(library, feeds, backgroundScope, workContext = EmptyCoroutineContext)
        settle()
        assertEquals(listOf("Alpha Show", "Beta Cast"), s.state.value.subscriptions.map { it.title })

        s.refreshAll()
        settle()
        assertEquals(setOf(podcastA.feedUrl, podcastB.feedUrl), feeds.fetched.toSet())
        assertEquals(1, library.episodes(podcastA.feedUrl).first().size)
        assertFalse(s.state.value.refreshing)
        assertEquals("Couldn't refresh: Beta Cast", s.state.value.error)
    }

    @Test
    fun aShowHiddenFromHomeKeepsItsShelfPlaceButListsNoEpisodes() = runTest {
        val library = InMemoryLibraryRepository()
        library.subscribe(podcastA)
        library.subscribe(podcastB)
        library.upsertEpisodes(podcastA.feedUrl, listOf(episode(podcastA, 1)))
        library.upsertEpisodes(podcastB.feedUrl, listOf(episode(podcastB, 1)))
        val hidden = MutableStateFlow(emptySet<String>())
        val s = HomeState(library, MapFeedRepository(emptyMap()), backgroundScope, hiddenFeeds = hidden, workContext = EmptyCoroutineContext)
        settle()
        assertEquals(setOf(podcastA.feedUrl, podcastB.feedUrl), s.state.value.upNext.map { it.row.episode.podcastFeedUrl }.toSet())

        hidden.value = setOf(podcastB.feedUrl)
        s.releaseOrder()
        settle()
        assertEquals(listOf(podcastA.feedUrl), s.state.value.upNext.map { it.row.episode.podcastFeedUrl })
        assertEquals(2, s.state.value.shelf.size)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class HistoryStateTest {
    private fun entry(at: Long, device: String = "d") =
        HistoryEntry(EpisodeId("f", "g$at"), "E$at", "P", at, device)

    @Test
    fun aRemovalIsNoEarlierThanTheSessionItRemoves() = runTest {
        val library = io.waves.sync.FakeLibrary()
        // Played on a device whose clock is ahead of this one's (1_000).
        val ahead = entry(5_000)
        library.addHistory(ahead)
        val s = HistoryState(library, backgroundScope, TimeZone.UTC, clock = { 1_000L }, workContext = EmptyCoroutineContext)
        s.remove(ahead)
        runCurrent()
        assertEquals(emptyList(), library.history.first())
        assertEquals(5_000L, library.stateFlow.value.historyRemoved.single().removedAtEpochMs)
    }

    @Test
    fun timeLeftOnlyForAnEpisodeUnderWay() {
        val id = EpisodeId("f", "g")
        assertEquals(348_000L, HistoryState.timeLeftMs(PlaybackProgress(id, 252_000, 600_000, false, 1)))
        assertEquals(null, HistoryState.timeLeftMs(PlaybackProgress(id, 0, 600_000, false, 1)))
        assertEquals(null, HistoryState.timeLeftMs(PlaybackProgress(id, 10_000, 600_000, true, 1)))
        assertEquals(null, HistoryState.timeLeftMs(PlaybackProgress(id, 10_000, 0, false, 1)))
    }

    @Test
    fun percentPlayedIsFullOnlyOnceCompleted() {
        val id = EpisodeId("f", "g")
        assertEquals(42, HistoryState.percentPlayed(PlaybackProgress(id, 252_000, 600_000, false, 1)))
        assertEquals(99, HistoryState.percentPlayed(PlaybackProgress(id, 600_000, 600_000, false, 1)))
        assertEquals(100, HistoryState.percentPlayed(PlaybackProgress(id, 10_000, 600_000, true, 1)))
        assertEquals(null, HistoryState.percentPlayed(PlaybackProgress(id, 10_000, 0, false, 1)))
    }

    @Test
    fun groupsByDayNewestFirst() {
        val day = 24 * 3600 * 1000L
        val days = HistoryState.groupByDay(listOf(entry(1_000), entry(day + 5), entry(day + 10, "other")), TimeZone.UTC)
        assertEquals(listOf(LocalDate(1970, 1, 2), LocalDate(1970, 1, 1)), days.map { it.date })
        assertEquals(listOf(day + 10, day + 5), days[0].entries.map { it.playedAtEpochMs })
    }

    @Test
    fun listsEachEpisodeOnceAtItsLatestSession() {
        val day = 24 * 3600 * 1000L
        val id = EpisodeId("f", "same")
        fun play(at: Long, device: String) = HistoryEntry(id, "E", "P", at, device)
        val days = HistoryState.groupByDay(
            listOf(play(1_000, "a"), play(day + 5, "b"), play(day + 1, "a"), entry(2_000)),
            TimeZone.UTC,
        )
        assertEquals(listOf(play(day + 5, "b")), days[0].entries)
        assertEquals(listOf(entry(2_000)), days[1].entries)
    }

    @Test
    fun exposesLibraryHistory() = runTest {
        val library = InMemoryLibraryRepository()
        library.addHistory(entry(5))
        val s = HistoryState(library, backgroundScope, TimeZone.UTC, workContext = EmptyCoroutineContext)
        settle()
        assertTrue(s.state.value.loaded)
        assertEquals(1, s.state.value.days.single().entries.size)
    }

    @Test
    fun downloadedOnlyKeepsTheEntriesWithADownloadHere() = runTest {
        val library = InMemoryLibraryRepository()
        val kept = HistoryEntry(EpisodeId("f", "dl"), "D", "P", 6, "d")
        library.addHistory(entry(5))
        library.addHistory(kept)
        val downloads = MutableStateFlow(listOf(DownloadInfo(kept.episodeId, DownloadStatus.Done, 1, 1, "/f", null)))
        val s = HistoryState(library, backgroundScope, TimeZone.UTC, downloads = downloads, workContext = EmptyCoroutineContext)
        settle()
        assertEquals(1, s.state.value.downloaded)
        assertEquals(2, s.state.value.days.single().entries.size)
        s.toggleDownloadedOnly()
        settle()
        assertTrue(s.state.value.downloadedOnly)
        assertEquals(listOf(kept), s.state.value.days.single().entries)
        s.toggleDownloadedOnly()
        settle()
        assertEquals(2, s.state.value.days.single().entries.size)
    }

    @Test
    fun sinceReadsShort() {
        val now = 1_761_350_400_000L
        fun ago(ms: Long) = formatSince(now - ms, now, TimeZone.UTC)
        assertEquals("Just now", ago(30_000))
        assertEquals("5 min ago", ago(5 * 60_000))
        assertEquals("2 h ago", ago(2 * 3_600_000))
        assertEquals("Yesterday", ago(30 * 3_600_000))
        assertEquals("3 days ago", ago(3 * 86_400_000L))
        assertEquals(formatShortDate(now - 15 * 86_400_000L, TimeZone.UTC), ago(15 * 86_400_000L))
    }

    @Test
    fun dayLabels() {
        val today = LocalDate(2026, 10, 19)
        assertEquals("Today", dayLabel(today, today))
        assertEquals("Yesterday", dayLabel(LocalDate(2026, 10, 18), today))
        assertEquals("Thursday, October 1", dayLabel(LocalDate(2026, 10, 1), today))
        assertEquals("Wednesday, December 31, 2025", dayLabel(LocalDate(2025, 12, 31), today))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DiscoverCountryTest {
    @Test
    fun chartsAndSearchUseTheCountryAndReloadWhenItChanges() = runTest {
        val dir = RecordingDirectory(listOf(podcastA, podcastB))
        val country = MutableStateFlow("gb")
        val s = DiscoverState(dir, backgroundScope, debounceMs = 100, country = country)
        settle()
        assertEquals(listOf("gb"), dir.topCountries)

        s.onQueryChange("alpha")
        settle()
        assertEquals(listOf("gb"), dir.searchCountries)

        country.value = "jp"
        settle()
        assertEquals(listOf("gb", "jp"), dir.topCountries)
        assertEquals(listOf("gb", "jp"), dir.searchCountries, "the current search reruns in the new store")
        assertEquals(listOf(podcastA), s.state.value.results)

        s.loadTopCharts()
        settle()
        assertEquals("jp", dir.topCountries.last())
    }

    @Test
    fun effectiveCountryFollowsTheDeviceWhenUnset() {
        assertEquals("de", UserSettings(country = "de").effectiveCountry)
        val device = UserSettings().effectiveCountry
        assertEquals(2, device.length)
        assertEquals(device.lowercase(), device)
        assertEquals("us", normalizeRegion("") ?: "us")
        assertEquals("us", normalizeRegion("419") ?: "us")
        assertEquals("nl", normalizeRegion("NL"))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsStateTest {
    @Test
    fun editsAreStoredAndSyncCanBeDisabled() = runTest {
        val auth = FakeGoogleAuth()
        val sync = FakeSyncService(auth, clock = { 42 })
        val store = InMemorySettingsStore()
        val s = SettingsState(auth, sync, backgroundScope, store)
        s.setCountry("GB")
        s.setDefaultSpeed(1.5f)
        s.setSkipBackSeconds(10)
        s.setSkipForwardSeconds(45)
        s.setAutoDeleteDownloads(true)
        s.setSyncEnabled(false)
        settle()
        val expected = UserSettings(
            country = "gb", defaultSpeed = 1.5f, skipBackSeconds = 10, skipForwardSeconds = 45,
            autoDeleteDownloads = true, syncEnabled = false, deleteDownloadsAfterDays = 0,
        )
        assertEquals(expected, store.settings.value)
        assertEquals(expected, s.state.value.settings)

        s.signIn()
        settle()
        assertTrue(s.state.value.auth is AuthState.SignedIn)
        assertEquals(SyncStatus.Idle, s.state.value.sync, "no sync after sign-in while disabled")
        assertFalse(s.state.value.canSyncNow)
        s.syncNow()
        settle()
        assertEquals(SyncStatus.Idle, s.state.value.sync)

        s.setSyncEnabled(true)
        settle()
        assertTrue(s.state.value.canSyncNow)
        s.syncNow()
        settle()
        assertEquals(SyncStatus.Done(42), s.state.value.sync)

        s.setCountry(null)
        settle()
        assertNull(store.settings.value.country)
    }

    @Test
    fun theNewEpisodeNotificationChoiceIsStoredAndStartsAsShowsYouPlay() = runTest {
        val auth = FakeGoogleAuth()
        val store = InMemorySettingsStore()
        val s = SettingsState(auth, FakeSyncService(auth), backgroundScope, store)
        assertEquals(io.waves.data.NewEpisodeNotifications.ShowsYouPlay, store.settings.value.newEpisodes)
        assertEquals(8, store.settings.value.summaryHour)

        s.setNewEpisodeNotifications(io.waves.data.NewEpisodeNotifications.DailySummary)
        s.setSummaryHour(30)
        settle()
        assertEquals(io.waves.data.NewEpisodeNotifications.DailySummary, s.state.value.settings.newEpisodes)
        assertEquals(23, store.settings.value.summaryHour)
    }

    @Test
    fun signInSyncsAndSignOut() = runTest {
        val auth = FakeGoogleAuth()
        val sync = FakeSyncService(auth, clock = { 42 })
        val s = SettingsState(auth, sync, backgroundScope)
        runCurrent()
        assertEquals(AuthState.SignedOut, s.state.value.auth)

        s.signIn()
        settle()
        assertTrue(s.state.value.auth is AuthState.SignedIn)
        assertEquals(SyncStatus.Done(42), s.state.value.sync)
        assertFalse(s.state.value.busy)

        s.signOut()
        settle()
        assertEquals(AuthState.SignedOut, s.state.value.auth)
    }

    @Test
    fun beingOfflineDisablesSyncNow() = runTest {
        val offline = MutableStateFlow(false)
        val auth = FakeGoogleAuth(AuthState.SignedIn("listener@example.com"))
        val sync = FakeSyncService(auth, clock = { 7 })
        val s = SettingsState(auth, sync, backgroundScope, InMemorySettingsStore(), offline)
        runCurrent()
        assertTrue(s.state.value.canSyncNow)
        offline.value = true
        settle()
        assertTrue(s.state.value.offline)
        assertFalse(s.state.value.canSyncNow)
        s.syncNow()
        settle()
        assertEquals(SyncStatus.Idle, s.state.value.sync)
    }

    @Test
    fun errorsAreSurfaced() = runTest {
        val auth = object : io.waves.sync.GoogleAuth by FakeGoogleAuth() {
            override suspend fun signIn() = error("cancelled by user")
        }
        val s = SettingsState(auth, FakeSyncService(auth), backgroundScope)
        s.signIn()
        settle()
        assertEquals("cancelled by user", s.state.value.error)
        assertFalse(s.state.value.busy)
    }
}

class NavigatorTest {
    @Test
    fun pushPopAndTabs() {
        val nav = Navigator()
        assertEquals(Tab.Home, nav.currentTab)
        assertFalse(nav.canGoBack)
        assertFalse(nav.pop())
        nav.push(Screen.PodcastDetail(podcastA, true))
        nav.push(Screen.NowPlaying)
        nav.push(Screen.NowPlaying)
        assertEquals(Screen.PodcastDetail(podcastA, true), nav.content)
        assertEquals(3, nav.backStack.size)
        assertTrue(nav.pop())
        assertTrue(nav.current is Screen.PodcastDetail)
        nav.select(Tab.Discover)
        assertEquals(listOf<Screen>(Screen.Root(Tab.Discover)), nav.backStack)
    }

    @Test
    fun backFromAnotherTabsRootStepsOneTabTowardsHome() {
        val nav = Navigator()
        nav.select(Tab.History)
        nav.push(Screen.NowPlaying)
        assertTrue(nav.pop())
        assertEquals(Screen.Root(Tab.History), nav.current)
        assertTrue(nav.canGoBack)
        assertTrue(nav.pop())
        assertEquals(listOf<Screen>(Screen.Root(Tab.Discover)), nav.backStack)
        assertTrue(nav.pop())
        assertEquals(listOf<Screen>(Screen.Root(Tab.Home)), nav.backStack)
        assertFalse(nav.canGoBack)
        assertFalse(nav.pop())
    }
}

class FormattingTest {
    @Test
    fun durations() {
        assertEquals("1:15", formatDuration(75_000))
        assertEquals("1:02:05", formatDuration(3_725_000))
        assertEquals("0:00", formatDuration(-5))
        assertEquals("45 min", formatMinutes(45 * 60_000L))
        assertEquals("1 h 5 min", formatMinutes(65 * 60_000L))
    }

    @Test
    fun speeds() {
        assertEquals("1x", formatSpeed(1f))
        assertEquals("1.25x", formatSpeed(1.25f))
        assertEquals("0.5x", formatSpeed(0.5f))
        assertEquals(0.5f, SpeedPresets.first())
        assertEquals(3f, SpeedPresets.last())
    }

    @Test
    fun htmlStripping() {
        assertEquals("a & b\nc", plainText("<p>a &amp; b</p><b>c</b>"))
    }
}
