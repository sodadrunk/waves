package io.waves.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerSnapDistance
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import io.waves.data.ArtworkColorStore
import io.waves.data.LibraryRepository
import io.waves.model.Episode
import io.waves.model.EpisodeId
import io.waves.model.HistoryEntry
import io.waves.data.ThemeMode
import io.waves.model.Podcast
import io.waves.offline.offlinePlayableIds
import io.waves.refresh.NewEpisodeAnnouncer
import io.waves.sync.ShowSettingsRecord
import io.waves.youtube.YoutubeChannels
import io.waves.youtube.YoutubeUrls
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private val LightColors = lightColorScheme(
    primary = Color(0xFF3D8BD4), onPrimary = Color.White,
    primaryContainer = Color(0xFFD6E8FA), onPrimaryContainer = Color(0xFF0B3A63),
    secondary = Color(0xFF5F7A91), secondaryContainer = Color(0xFFDCE7F2), onSecondaryContainer = Color(0xFF1A3347),
    tertiary = Color(0xFFB0476A),
)
/**
 * Google's dark greys with its light blue accent, as Google Podcasts had them: a neutral #202124 ground, surfaces a
 * step lighter at each level, off-white text with grey for what's secondary, and no blue cast on raised surfaces.
 */
private val DarkColors = darkColorScheme(
    primary = Color(0xFF8AB4F8), onPrimary = Color(0xFF202124),
    // The blue at about a quarter strength over the ground.
    primaryContainer = Color(0xFF394457), onPrimaryContainer = Color(0xFFD2E3FC),
    inversePrimary = Color(0xFF1A73E8),
    secondary = Color(0xFFBDC1C6), onSecondary = Color(0xFF202124),
    secondaryContainer = Color(0xFF3C4043), onSecondaryContainer = Color(0xFFE8EAED),
    tertiary = Color(0xFFF6AEA9), onTertiary = Color(0xFF202124),
    tertiaryContainer = Color(0xFF5C3B39), onTertiaryContainer = Color(0xFFFAD2CF),
    background = Color(0xFF202124), onBackground = Color(0xFFE8EAED),
    surface = Color(0xFF202124), onSurface = Color(0xFFE8EAED),
    surfaceVariant = Color(0xFF3C4043), onSurfaceVariant = Color(0xFF9AA0A6),
    surfaceTint = Color(0xFFE8EAED),
    surfaceDim = Color(0xFF1A1B1E), surfaceBright = Color(0xFF3C4043),
    surfaceContainerLowest = Color(0xFF17181A), surfaceContainerLow = Color(0xFF28292C),
    surfaceContainer = Color(0xFF2D2E31), surfaceContainerHigh = Color(0xFF303134),
    surfaceContainerHighest = Color(0xFF3C4043),
    inverseSurface = Color(0xFFE8EAED), inverseOnSurface = Color(0xFF202124),
    outline = Color(0xFF5F6368), outlineVariant = Color(0xFF3C4043),
    error = Color(0xFFF28B82), onError = Color(0xFF202124),
    errorContainer = Color(0xFF5C2B29), onErrorContainer = Color(0xFFFAD2CF),
)

/**
 * @param artworkColors where colours picked from cover art are kept (see [rememberArtworkSeed]).
 * @param theme light, dark, or as the device is set.
 */
@Composable
fun WavesTheme(
    artworkColors: ArtworkColorStore = LocalArtworkColors.current,
    theme: ThemeMode = ThemeMode.System,
    content: @Composable () -> Unit,
) {
    val dark = when (theme) {
        ThemeMode.System -> isSystemInDarkTheme()
        ThemeMode.Light -> false
        ThemeMode.Dark -> true
    }
    CompositionLocalProvider(LocalArtworkColors provides artworkColors) {
        MaterialTheme(
            colorScheme = if (dark) DarkColors else LightColors,
            typography = AppTypography,
            content = content,
        )
    }
}

private val AppTypography = appTypography()

/** App-wide state holders. Create once per process (they launch work in [AppDependencies.appScope]). */
class AppState(deps: AppDependencies, scope: kotlinx.coroutines.CoroutineScope) {
    val navigator = Navigator()
    val artworkColors = deps.artworkColors
    /** Light, dark, or as the device is set (Settings → Theme). */
    val theme: StateFlow<ThemeMode> = deps.settings.settings.map { it.theme }.distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, deps.settings.settings.value.theme)
    /** Whether lists come to rest with a row lined up at the top (Settings → Snap list rows). */
    val snapListRows: StateFlow<Boolean> = deps.settings.settings.map { it.snapListRows }.distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, deps.settings.settings.value.snapListRows)
    val playlistColors = PlaylistColors(deps.artworkColors).also { it.start(scope, deps.library.subscriptions) }
    val playback = PlaybackController(
        deps.player, deps.library, deps.deviceId, scope, deps.onLocalChange, settings = deps.settings.settings,
        restoreLastSession = true, session = deps.playbackSession,
    )
    /** Playback that failed with the connection carries on when it is back. */
    private val reconnect = PlaybackReconnect(deps.player.state, deps.offline, scope, retry = { playback.resume() }).also { it.start() }
    val discover = DiscoverState(
        deps.directory, scope, deps.parseAppleUrl,
        country = deps.settings.settings.map { it.effectiveCountry }
            .stateIn(scope, SharingStarted.Eagerly, deps.settings.settings.value.effectiveCountry),
        resolveYoutube = deps.youtube?.let { channels -> { channels.shows(it) } },
        resolveLive = deps.youtube?.let { channels -> { channels.liveStream(it) } },
        // Only while Discover is what's on screen: found a moment after the user moved on, it stays in the results.
        onLive = { live ->
            if (navigator.content == Screen.Root(Tab.Discover)) {
                navigator.push(Screen.PodcastDetail(live.podcast, autoFetch = true, live = live.episode))
            }
        },
        fetchFeed = { deps.feeds.fetchLatest(it) },
        storedEpisodes = { deps.library.episodes(it).first() },
    )
    val home = HomeState(
        deps.library, deps.feeds, scope,
        onLocalChange = deps.onLocalChange,
        offline = deps.offline,
        downloads = deps.downloads?.downloads ?: flowOf(emptyList()),
        playbackCache = deps.playbackCache?.entries ?: flowOf(emptyList()),
        cachedEpisodeIds = deps.downloads?.cachedEpisodeIds ?: flowOf(emptySet()),
        onEpisodesAbsent = deps.onEpisodesAbsent,
        hiddenFeeds = deps.library.showSettings.map { m -> m.values.filterNot { it.inHome }.mapTo(HashSet()) { it.feedUrl } }
            .distinctUntilChanged(),
        refresher = deps.refresher,
    )
    /** Streams on air from followed YouTube channels; none without [AppDependencies.youtube]. */
    val liveNow = LiveNowState(
        // Not from shows kept out of Home.
        combine(deps.library.subscriptions, deps.library.showSettings) { shows, settings ->
            shows.filter { settings[it.feedUrl]?.inHome != false }
        },
        liveNow = { channelId -> deps.youtube?.liveNow(channelId).orEmpty() },
        scope = scope,
        offline = deps.offline,
        // Once Home has its rows up and a moment more: answers landing while they ease in would make them stutter.
        startAfter = {
            withTimeoutOrNull(STARTUP_WAIT_MS) { home.state.first { it.loaded } }
            delay(STARTUP_SETTLE_MS)
        },
    )
    val history = HistoryState(
        deps.library, scope, downloads = deps.downloads?.downloads ?: flowOf(emptyList()), onLocalChange = deps.onLocalChange,
    )
    init {
        ListeningTracker(deps.player.state, deps.library, deps.deviceId, scope).start()
    }
    val recentFetches = RecentFetches(deps.feedFetches)
    /** Null while online. While offline: the episodes that can play without a connection. */
    val offlinePlayable: StateFlow<Set<EpisodeId>?> = combine(
        deps.offline,
        deps.downloads?.downloads ?: flowOf(emptyList()),
        deps.playbackCache?.entries ?: flowOf(emptyList()),
        deps.downloads?.cachedEpisodeIds ?: flowOf(emptySet()),
    ) { off, items, entries, cached -> if (off) offlinePlayableIds(items, entries, cached) else null }
        .stateIn(scope, SharingStarted.Eagerly, null)
    val settings = SettingsState(deps.auth, deps.sync, scope, deps.settings, offline = deps.offline)
    /** Null when the platform provides no [AppDependencies.downloads]; download UI is hidden then. */
    val downloads = deps.downloads?.let {
        DownloadsState(
            it, deps.library, deps.player.state, scope, deps.settings,
            playbackCache = deps.playbackCache, offline = deps.offline,
            deviceId = deps.deviceId, onLocalChange = deps.onLocalChange,
            onLocalCopyRemoved = playback::reload,
        )
    }
    /** Null without [AppDependencies.releases] and [AppDependencies.updateInstaller]; the Updates section is hidden then. */
    val updates = if (deps.releases != null && deps.updateInstaller != null) {
        UpdateState(deps.releases, deps.updateInstaller, scope)
    } else null
}

/**
 * @param app app-wide state holders. Pass one created once per process (see [AppState]) so navigation and
 *   playback bookkeeping survive re-composition (e.g. Activity recreation) and the platform can reach the
 *   [Navigator] (hardware back) and [PlaybackController] (save on background / exit).
 */
@Composable
fun WavesApp(deps: AppDependencies, app: AppState = remember(deps) { AppState(deps, deps.appScope) }) {
    val scope = rememberCoroutineScope()
    val nav = app.navigator

    val openPodcast: (Podcast, Boolean) -> Unit = { podcast, autoFetch ->
        nav.push(Screen.PodcastDetail(podcast, autoFetch))
    }
    val playFromHistory: (HistoryEntry) -> Unit = { entry ->
        val id = entry.episodeId
        scope.launch {
            val episode = deps.library.episode(id) ?: youtubeEpisodeOf(entry) ?: return@launch
            val podcast = deps.library.podcast(id.feedUrl) ?: Podcast(feedUrl = id.feedUrl, title = entry.podcastTitle)
            app.playback.play(episode, podcast)
        }
    }

    val theme by app.theme.collectAsState()
    val snapListRows by app.snapListRows.collectAsState()
    WavesTheme(app.artworkColors, theme) { CompositionLocalProvider(
        LocalPlaylistColors provides app.playlistColors,
        LocalSnapListRows provides snapListRows,
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val isLandscape = maxWidth > maxHeight
            val inset = contentInset(maxWidth, isLandscape)
            val expanded = nav.current == Screen.NowPlaying
            // Without its position, which moves twice a second: nothing here shows it, and all of this would be
            // recomposed with it.
            val playback by app.playback.steadyState()
            val playingPodcast by app.playback.podcast.collectAsState()
            val playerColors = rememberPlayerColors(rememberArtworkSeed(playingPodcast?.artworkUrl))
            val barScroll = rememberBottomBarScrollConnection()
            LaunchedEffect(nav.content) { barScroll.reset() }
            LaunchedEffect(playback.episode?.id, playback.isPlaying, playback.isEnded) { barScroll.reset() }
            val systemBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            val clearance = if (playback.episode != null) bottomBarClearance(systemBottom, isLandscape) else systemBottom + 16.dp

            // Tab roots live in a pager: swiping pages switches tabs, and the navigator stays the source of truth.
            val pager = rememberPagerState(initialPage = nav.currentTab.ordinal) { Tab.entries.size }
            val stripSlot = remember { TabStripSlot() }
            val coverOrigins = remember { CoverOrigins() }
            val atRoot = nav.content is Screen.Root
            val homeShown = atRoot && nav.currentTab == Tab.Home
            // The full player covers Home without taking its place under it.
            HomeInViewEffect(homeShown && !expanded, deps.newEpisodes)
            // Re-sort Home once it is off screen (after the transition away), never while it is visible.
            LaunchedEffect(homeShown) {
                if (!homeShown) {
                    delay(600)
                    app.home.releaseOrder()
                } else {
                    app.liveNow.refresh()
                }
            }
            // The tab the navigator took from the pages coming to rest: no call to move them, which may be on the
            // move again already, under the next swipe.
            val restedTab = remember { mutableStateOf<Tab?>(null) }
            LaunchedEffect(pager) {
                // Once the pages come to rest: a scroll that starts part way through a turn (a trackpad swipe's
                // settling) marks the page it starts on as settled, and that's not where it's going.
                snapshotFlow { pager.settledPage.takeIf { !pager.isScrollInProgress } }.filterNotNull().collect { page ->
                    val tab = Tab.entries[page]
                    if (nav.content is Screen.Root && nav.currentTab != tab) {
                        restedTab.value = tab
                        nav.select(tab)
                    }
                }
            }
            // History's downloaded-only toggle is for a look, not a setting: it's off again once the tab is left.
            LaunchedEffect(nav.currentTab) { if (nav.currentTab != Tab.History) app.history.showAll() }
            LaunchedEffect(nav.currentTab) {
                val page = nav.currentTab.ordinal
                if (restedTab.value == nav.currentTab) return@LaunchedEffect
                restedTab.value = null
                if (pager.currentPage == page && pager.currentPageOffsetFraction == 0f) return@LaunchedEffect
                if (nav.content is Screen.Root) pager.animateScrollToPage(page) else pager.scrollToPage(page)
            }

            val wheelCapture = remember { WheelCapture() }
            Box(Modifier.fillMaxSize().wheelCaptureRoot(wheelCapture)) {
                CompositionLocalProvider(
                    LocalWheelCapture provides wheelCapture,
                    LocalBottomClearance provides clearance,
                    LocalPlayerColors provides playerColors,
                    LocalIsLandscapeLayout provides isLandscape,
                    LocalContentInset provides inset,
                    LocalCoverOrigins provides coverOrigins,
                ) {
                    val hiddenByPlayer = if (expanded) Modifier.clearAndSetSemantics {} else Modifier
                    CurrentScreen(
                        app, deps, pager, stripSlot,
                        Modifier.fillMaxSize().nestedScroll(barScroll).then(hiddenByPlayer),
                        openPodcast, playFromHistory,
                    )
                    PlayerSheet(
                        controller = app.playback,
                        expanded = expanded,
                        onExpand = { nav.push(Screen.NowPlaying) },
                        onCollapse = { if (nav.current == Screen.NowPlaying) nav.pop() },
                        hiddenByScroll = barScroll.hidden,
                        bottomInset = systemBottom,
                        downloads = app.downloads,
                        onOpenPodcast = { podcast ->
                            if (nav.current == Screen.NowPlaying) nav.pop()
                            val showing = (nav.content as? Screen.PodcastDetail)?.podcast?.feedUrl == podcast.feedUrl
                            if (!showing) openPodcast(podcast, false)
                        },
                        playerColors = playerColors,
                    )
                }
            }
        }
    } }
}

/**
 * A YouTube video played from somewhere that stores no episode for it (a live stream, which isn't one of its show's
 * episodes): its id is the video's, which is all it takes to play it again, live still or as the recording it became.
 */
private fun youtubeEpisodeOf(entry: HistoryEntry): Episode? {
    val id = entry.episodeId
    if (!YoutubeUrls.isYoutubeShow(id.feedUrl) || !YoutubeUrls.isVideoId(id.guid)) return null
    return Episode(
        guid = id.guid,
        podcastFeedUrl = id.feedUrl,
        title = entry.episodeTitle,
        audioUrl = YoutubeUrls.watchUrl(id.guid),
        artworkUrl = "https://i.ytimg.com/vi/${id.guid}/hqdefault.jpg",
    )
}

@Composable
private fun CurrentScreen(
    app: AppState,
    deps: AppDependencies,
    pager: PagerState,
    stripSlot: TabStripSlot,
    modifier: Modifier,
    openPodcast: (Podcast, Boolean) -> Unit,
    playFromHistory: (HistoryEntry) -> Unit,
) {
    val nav = app.navigator
    // The lists mark the episode in the player and whether it plays, not how far it is: without the position, they
    // aren't recomposed twice a second while one plays.
    val playback by app.playback.steadyState()
    val scope = rememberCoroutineScope()
    val scrollRegions = remember { HorizontalScrollRegions() }
    val origins = LocalCoverOrigins.current
    val shown = Shown(nav.content, nav.backStack.count { it != Screen.NowPlaying } - 1)
    val screens = updateTransition(shown, label = "screen")
    // The tabs stay composed under the screens opened on top of them, so closing one has nothing to rebuild while its
    // cover flies home; they are only left undrawn while fully covered.
    val covered = screens.currentState.screen !is Screen.Root && screens.targetState.screen !is Screen.Root
    val density = LocalDensity.current
    val statusBarTop = WindowInsets.statusBars.getTop(density)
    var width by remember { mutableIntStateOf(0) }
    Box(modifier.onSizeChanged { width = it.width }) {
        Box(
            Modifier.fillMaxSize()
                .graphicsLayer { alpha = if (covered) 0f else 1f }
                .then(if (covered) Modifier.clearAndSetSemantics {} else Modifier),
        ) {
            // Set once Home has its rows up and a moment has passed: offscreen work waits until then.
            var settled by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                withTimeoutOrNull(STARTUP_WAIT_MS) { app.home.state.first { it.loaded } }
                delay(STARTUP_SETTLE_MS)
                settled = true
            }
            HorizontalPager(
                state = pager,
                modifier = Modifier.fillMaxSize()
                    .then(if (wheelPagesTabs) Modifier.wheelPaging(pager, scope, scrollRegions, LocalWheelGesture.current) else Modifier),
                userScrollEnabled = !wheelPagesTabs,
                flingBehavior = PagerDefaults.flingBehavior(
                    state = pager,
                    // settledPage is where the gesture began, so a long drag can't carry past the adjacent tab.
                    pagerSnapDistance = remember(pager) {
                        object : PagerSnapDistance {
                            override fun calculateTargetPage(
                                startPage: Int, suggestedTargetPage: Int, velocity: Float, pageSize: Int, pageSpacing: Int,
                            ) = suggestedTargetPage.coerceIn(pager.settledPage - 1, pager.settledPage + 1)
                        }
                    },
                ),
                // The neighbouring tab composed ahead, to swipe to without a wait, but not during a cold start,
                // which has the visible one to put up first.
                beyondViewportPageCount = if (settled) 1 else 0,
                key = { Tab.entries[it] },
            ) { index ->
                val tab = Tab.entries[index]
                val page = remember(tab) { TabPage(tab, stripSlot) }
                Box(
                    Modifier.fillMaxSize()
                        .onPlaced { page.coordinates = it }
                        // Neighbouring pages stay composed for smooth swipes; only the settled one is accessible.
                        .then(if (pager.settledPage == index) Modifier else Modifier.clearAndSetSemantics {}),
                ) {
                    CompositionLocalProvider(LocalTabPage provides page, LocalHorizontalScrollRegions provides scrollRegions) {
                        when (tab) {
                            Tab.Home -> HomeScreen(
                                state = app.home,
                                liveNow = app.liveNow,
                                playback = playback,
                                onOpenPodcast = { openPodcast(it, false) },
                                onPlay = app.playback::play,
                                onPause = app.playback::pause,
                                onDiscover = { nav.select(Tab.Discover) },
                                downloads = app.downloads,
                                onSetCompleted = app.playback::setCompleted,
                            )
                            Tab.Discover -> DiscoverScreen(
                                app.discover,
                                // A show listed for a pasted link to a stream on air opens with that stream first.
                                onOpenPodcast = { nav.push(Screen.PodcastDetail(it, autoFetch = true, live = app.discover.liveOf(it))) },
                                playback = playback,
                                onPlay = app.playback::play,
                                onPause = app.playback::pause,
                            )
                            Tab.History -> HistoryScreen(
                                app.history, deps.deviceId, playFromHistory, app.downloads, app.settings,
                                // On air: streams of followed channels, and whatever plays live now.
                                live = app.liveNow.items.collectAsState().value.mapTo(HashSet()) { it.episode.id } +
                                    setOfNotNull(playback.episode?.id?.takeIf { playback.isLive }),
                                onSetPlayed = { entry, played ->
                                    scope.launch {
                                        val episode = deps.library.episode(entry.episodeId) ?: youtubeEpisodeOf(entry)
                                        if (episode != null) app.playback.setCompleted(episode, played)
                                    }
                                },
                            )
                            Tab.Settings -> SettingsScreen(app.settings, deps.deviceId, app.downloads, app.updates)
                        }
                    }
                }
            }
            // One strip over the pages, so it stays put as they swipe; beneath any screen opened on top of them.
            RootTabStrip(nav, pager, stripSlot, deps.offline)
        }
        screens.AnimatedContent(
            // A screen on top takes every touch, even where it shows nothing, so none reach the tabs beneath it.
            modifier = Modifier.fillMaxSize().then(if (shown.screen is Screen.Root) Modifier else Modifier.pointerInput(Unit) {}),
            // Tab changes are the pager's to animate.
            contentKey = { if (it.screen is Screen.Root) Screen.Root::class else it },
            // The screen beneath stays as it is: a show page grows out of it and shrinks back into it on top.
            transitionSpec = {
                (EnterTransition.None togetherWith ExitTransition.KeepUntilTransitionsFinished)
                    .apply { targetContentZIndex = targetState.depth.toFloat() }
                    .using(null)
            },
        ) { (screen) -> when (screen) {
            is Screen.Root -> Unit
            is Screen.PodcastDetail -> {
                val origin = remember(screen) { origins.take(screen.podcast.feedUrl) }
                DisposableEffect(origin) { onDispose { origins.landed(origin) } }
                val rest = with(density) { heroCoverRest(width, statusBarTop) }
                // Left by a tab switch (a creator line opens Discover's search), the page goes at once: its cover
                // would fly home to a tile that's gone from the screen, and hang there until it arrived.
                val leftForTab = nav.jumped && screens.targetState.screen is Screen.Root
                // All 0 while the page is shut (not yet open, or closed again) and 1 once open: the background's fade,
                // the same for every show; the cover's flight out of its tile, timed by how far it goes; and the fade
                // of everything else, which follows the background and the cover in and, on the way out, is gone
                // before the background.
                val entry by transition.animateFloat(
                    transitionSpec = {
                        when {
                            targetState == EnterExitState.Visible -> tween(BackdropEnterMillis, easing = ScreenTransitionEasing)
                            leftForTab -> snap()
                            else -> tween(BackdropExitMillis, easing = ScreenTransitionEasing)
                        }
                    },
                    label = "entry",
                ) { if (it == EnterExitState.Visible) 1f else 0f }
                val flight by transition.animateFloat(
                    transitionSpec = {
                        val closing = targetState != EnterExitState.Visible
                        if (closing && leftForTab) {
                            snap()
                        } else {
                            val millis = origin?.let { with(density) { coverFlightMillis(it.bounds, rest, closing) } }
                            tween(millis ?: BackdropEnterMillis, easing = if (closing) CoverReturnEasing else ScreenTransitionEasing)
                        }
                    },
                    label = "flight",
                ) { if (it == EnterExitState.Visible) 1f else 0f }
                val content by transition.animateFloat(
                    transitionSpec = {
                        if (targetState == EnterExitState.Visible) {
                            val flightMillis = origin?.let { with(density) { coverFlightMillis(it.bounds, rest, closing = false) } }
                            tween(ContentEnterMillis, delayMillis = contentEnterDelayMillis(flightMillis), easing = LinearOutSlowInEasing)
                        } else if (leftForTab) {
                            snap()
                        } else {
                            tween(ContentExitMillis, easing = FastOutLinearInEasing)
                        }
                    },
                    label = "content",
                ) { if (it == EnterExitState.Visible) 1f else 0f }
                val detail = rememberHolder(screen) { scope ->
                    PodcastDetailState(
                        initial = screen.podcast,
                        feeds = deps.feeds,
                        library = deps.library,
                        directory = deps.directory,
                        scope = scope,
                        autoFetch = screen.autoFetch,
                        onLocalChange = deps.onLocalChange,
                        onEpisodesAbsent = deps.onEpisodesAbsent,
                        offline = deps.offline,
                        playable = app.offlinePlayable,
                        recentFetches = app.recentFetches,
                        live = screen.live,
                        liveNow = deps.youtube?.let { youtube -> { channel -> youtube.liveNow(channel) } },
                    )
                }
                val pageTitle = detail.state.collectAsState().value.podcast.title
                val showSettings by remember { deps.library.showSettings }.collectAsState(emptyMap())
                // A show already followed when its page opens needs less introduction: one line of description.
                val openedFollowed = remember(screen) {
                    app.home.state.value.subscriptions.any { it.feedUrl == screen.podcast.feedUrl }
                }
                val feedUrl = detail.state.collectAsState().value.podcast.feedUrl
                val choices = showSettings[feedUrl] ?: ShowSettingsRecord(feedUrl, updatedAtEpochMs = 0)
                fun change(transform: (ShowSettingsRecord) -> ShowSettingsRecord) {
                    scope.launch {
                        deps.library.setShowSettings(transform(choices).copy(updatedAtEpochMs = io.waves.currentTimeMillis()))
                        deps.onLocalChange()
                    }
                }
                PodcastScreen(
                    state = detail,
                    playback = playback,
                    onBack = { nav.pop() },
                    onPlay = app.playback::play,
                    onPause = app.playback::pause,
                    downloads = app.downloads,
                    onSetCompleted = app.playback::setCompleted,
                    notifying = choices.notify,
                    onToggleNotifying = { change { it.copy(notify = !it.notify) } },
                    inHome = choices.inHome,
                    onToggleInHome = { change { it.copy(inHome = !it.inHome) } },
                    descriptionLines = if (openedFollowed) 1 else 3,
                    // Discover searches for the creator; for a YouTube show it lists the creator's own shows instead.
                    onAuthorClick = { author ->
                        nav.select(Tab.Discover)
                        val youtube = deps.youtube
                        val show = detail.state.value.podcast
                        if (youtube == null || !YoutubeUrls.isYoutubeShow(show.feedUrl)) {
                            app.discover.onQueryChange(author)
                        } else {
                            app.discover.showCreator(author, null)
                            scope.launch {
                                // Nothing found (or YouTube not answering) falls back to searching for the name.
                                val shows = try {
                                    youtubeCreatorShows(show, youtube, deps.library)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    emptyList()
                                }
                                app.discover.showCreator(author, shows)
                            }
                        }
                    },
                    // A channel's feed names no author: the channel is its own creator.
                    creatorName = pageTitle.takeIf { YoutubeUrls.channelIdOfFeed(screen.podcast.feedUrl) != null },
                    origin = origin,
                    entry = { entry },
                    flight = { flight },
                    content = { content },
                    onCoverShown = { origin?.let(origins::depart) },
                )
            }
            Screen.NowPlaying -> Unit // drawn by PlayerSheet
        } }
    }
}

@Composable
private fun RootTabStrip(nav: Navigator, pager: PagerState, stripSlot: TabStripSlot, offline: StateFlow<Boolean>) {
    val stripWidth = stripSlot.widths[nav.currentTab] ?: return
    val isOffline by offline.collectAsState()
    TabStrip(
        position = pager.currentPage + pager.currentPageOffsetFraction,
        onSelect = nav::select,
        offline = isOffline,
        // Centred on the screen, but kept within the slot so it never runs under the bar's actions.
        modifier = Modifier
            .offset { IntOffset(0, stripSlot.offset.y) }
            .layout { measurable, constraints ->
                val placeable = measurable.measure(
                    constraints.copy(minWidth = 0, maxWidth = minOf(stripWidth, constraints.maxWidth)),
                )
                layout(constraints.maxWidth, placeable.height) {
                    val left = stripSlot.offset.x
                    val centred = (constraints.maxWidth - placeable.width) / 2
                    placeable.place(centred.coerceIn(left, maxOf(left, left + stripWidth - placeable.width)), 0)
                }
            },
    )
}

/** The screen beneath the player sheet and how deep in the back stack it sits, which puts newer screens on top. */
private data class Shown(val screen: Screen, val depth: Int)

/**
 * The YouTube channel behind [show], its live archive and its playlists, as Discover lists them under the creator's
 * name: the shows already stored where there are, else as YouTube names them. Empty when YouTube doesn't say whose
 * [show] is.
 */
private suspend fun youtubeCreatorShows(show: Podcast, youtube: YoutubeChannels, library: LibraryRepository): List<Podcast> {
    val channelId = YoutubeUrls.channelIdOfFeed(show.feedUrl) ?: YoutubeUrls.channelIdOfLiveArchive(show.feedUrl)
    val channel = if (channelId != null) {
        val url = YoutubeUrls.feedUrl(channelId)
        if (url == show.feedUrl) show
        else library.podcast(url) ?: show.author?.let { Podcast(url, it, artworkUrl = show.artworkUrl) }
    } else {
        // A playlist: its channel, with its avatar.
        youtube.creator(show.feedUrl)?.let { owner ->
            library.podcast(owner.feedUrl) ?: try {
                youtube.resolve(owner.feedUrl)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                owner
            }
        }
    } ?: return emptyList()
    val archiveUrl = YoutubeUrls.liveArchiveFeedUrl(YoutubeUrls.channelIdOfFeed(channel.feedUrl) ?: return listOf(channel))
    val archive = if (show.feedUrl == archiveUrl) show else library.podcast(archiveUrl)
    // Shows already stored (followed, or opened before) as the library has them.
    return youtube.channelShows(channel, archive).map { library.podcast(it.feedUrl) ?: it }
}

/** How long after Home has its rows a cold start holds back work that isn't on screen. */
internal const val STARTUP_SETTLE_MS = 1_500L

/** The longest that work waits for Home to have its rows: it goes ahead even if they never come. */
internal const val STARTUP_WAIT_MS = 10_000L

/**
 * Tells [announcer] while Home is in front of the listener, where it shows what's new itself: no notifications for
 * that meanwhile, and after a moment's look (not a glimpse on the way to another screen) the ones already up are
 * taken down.
 *
 * On its own so that the window's focus, which every menu and dialog takes and gives back, is read here and not by
 * the whole app above.
 */
@Composable
private fun HomeInViewEffect(homeShown: Boolean, announcer: NewEpisodeAnnouncer?) {
    if (announcer == null) return
    val inView = homeShown && LocalWindowInfo.current.isWindowFocused
    DisposableEffect(announcer, inView) {
        announcer.homeInView = inView
        onDispose { announcer.homeInView = false }
    }
    LaunchedEffect(announcer, inView) {
        if (inView) {
            delay(HOME_SEEN_MS)
            try {
                withContext(Dispatchers.Default) { announcer.seen() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Still unseen, as far as the announcer knows: the next time Home comes into view.
            }
        }
    }
}

/** How long Home is in view before what it lists counts as seen: longer than a glimpse on the way to another screen. */
private const val HOME_SEEN_MS = 1_500L
