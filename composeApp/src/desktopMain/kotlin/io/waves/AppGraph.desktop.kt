package io.waves

import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.cache.storage.FileStorage
import io.waves.data.SqlLibraryRepository
import io.waves.data.createDesktopDriver
import io.waves.data.defaultDatabaseFile
import io.waves.download.DownloadAwareAudioPlayer
import io.waves.download.createDownloadManager
import io.waves.download.explicitAudioExtension
import io.waves.player.DesktopAudioPlayer
import io.waves.player.LocatedMedia
import io.waves.player.RedirectResolver
import io.waves.player.Mp4Header
import io.waves.player.StreamRelay
import io.waves.refresh.DesktopRefresh
import io.waves.refresh.MacIdle
import io.waves.refresh.PropertiesRefreshStateStore
import io.waves.refresh.TrayRefreshNotifier
import io.waves.data.SqlSettingsStore
import io.waves.net.desktopOnline
import io.waves.youtube.YoutubeMediaLocator
import io.waves.youtube.YtDlpSource
import io.waves.sync.DesktopGoogleAuth
import io.waves.update.DesktopUpdateInstaller
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File
import java.net.URI

/**
 * Builds the desktop graph. Dispatchers.Main is the Swing EDT (kotlinx-coroutines-swing).
 *
 * @param quitApp shuts the app down cleanly; the updater calls it before swapping in a new version.
 */
fun createDesktopAppGraph(quitApp: () -> Unit): AppGraph {
    // The on-disk HTTP cache, next to the database.
    val cacheDir = File(DesktopRefresh.defaultDir(), "http-cache").apply { mkdirs() }
    val http = HttpClient(Java) { wavesDefaults(FileStorage(cacheDir)) }
    val driver = createDesktopDriver(defaultDatabaseFile())
    val library = SqlLibraryRepository(driver)
    val settings = SqlSettingsStore(driver)
    val locator = YoutubeMediaLocator(
        http,
        fallbacks = listOf(YtDlpSource()),
    )
    // Downloads keep their own client (no request timeout for large files, identity encoding, no cache).
    val downloads = createDownloadManager(
        library,
        locate = locator::locate,
        // Caching while listening completes what the relay streams and keeps that file: one download, from where it
        // plays.
        fillPlayerCacheAsFile = { episode, _, dest -> StreamRelay.completeTo(episode.audioUrl, File(dest)) },
    )
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    return AppGraph(
        http = http,
        library = library,
        downloads = downloads,
        player = DownloadAwareAudioPlayer(
            DesktopAudioPlayer(
                // The relay serves an ordinary enclosure only a little past where it plays.
                onProgress = StreamRelay::reportPlayback,
            ) { url ->
                val media = locator.locateMedia(url)
                // A stream on air: an HLS playlist, which JavaFX plays as it is.
                if (media.live) return@DesktopAudioPlayer media
                val located = media.url
                LocatedMedia(
                    when {
                        // Downloads and the playback cache: YouTube's audio needs the same header fix as the relay
                        // applies.
                        url.startsWith("file:") -> url.also { runCatching { Mp4Header.clearFragmentedDurations(File(URI(url))) } }
                        // An ordinary enclosure, past its tracking redirects (fetched in chunks, every one through
                        // podtrac and the like would count as a download): through the relay, fetched in chunks from
                        // where the player reads; straight from the server when it can't be relayed.
                        located == url -> RedirectResolver.resolve(url).let { final ->
                            val extension = explicitAudioExtension(final) ?: explicitAudioExtension(url)
                            extension?.let { StreamRelay.relayOrNull(final, it, episode = url) } ?: final
                        }
                        // A resolved YouTube stream without a file extension: JavaFX needs one to play it.
                        explicitAudioExtension(located) == null -> StreamRelay.url(located, episode = url)
                        else -> located
                    },
                )
            },
            downloads,
        ),
        auth = DesktopGoogleAuth(http),
        appScope = appScope,
        closeResources = { driver.close() },
        updateInstaller = DesktopUpdateInstaller(quitApp),
        settings = settings,
        responseCacheDir = File(DesktopRefresh.defaultDir(), "responses").path,
        online = desktopOnline(appScope),
        refreshState = PropertiesRefreshStateStore(DesktopRefresh.stateFile()),
        // Banners come from the menu bar item, the cover pill.
        notifier = TrayRefreshNotifier(MenuBarTray::forBanners),
        // The window stays focused behind a locked screen: Home is only seen while someone is at the Mac.
        attended = { MacIdle.attended() },
    )
}
