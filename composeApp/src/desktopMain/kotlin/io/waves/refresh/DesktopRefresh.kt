package io.waves.refresh

import io.waves.data.defaultDatabaseFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import java.awt.EventQueue
import java.awt.TrayIcon
import java.io.File
import java.util.Properties
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Desktop wiring. From `main()`, with the app graph's [FeedRefresher]:
 * ```
 * val refresh = DesktopRefresh.start(graph.refresher, look = { ... })   // looks now, then every quarter of an hour
 * refresh.refreshNow()                                                   // looks again at once
 * ```
 */
object DesktopRefresh {
    /** Next to the database: `~/Library/Application Support/Waves` on macOS, `~/.waves` elsewhere (`Waves Dev`, `~/.waves-dev`, for a development build). */
    fun defaultDir(): File = defaultDatabaseFile().parentFile

    /** Where [PropertiesRefreshStateStore] keeps when each feed was last refreshed. */
    fun stateFile(): File = File(defaultDir(), "refresh-state.properties")

    /**
     * Creates and starts the scheduler: every [period] it has [refresher] fetch the feeds that are due
     * ([FeedRefresher.refreshDue], or as [look] does it) and hands the result to [onResult].
     */
    fun start(
        refresher: FeedRefresher,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        onResult: suspend (RefreshResult) -> Unit = {},
        period: Duration = 15.minutes,
        enabled: Flow<Boolean> = flowOf(true),
        initiallyEnabled: Boolean = true,
        look: suspend () -> RefreshResult = { refresher.refreshDue() },
    ): RefreshScheduler = RefreshScheduler(
        refresher, scope, onResult, period,
        enabled = enabled, initiallyEnabled = initiallyEnabled, look = look,
    ).also { it.start() }
}

/** [RefreshStateStore] persisted in a small properties file (feedUrl -> epoch ms). */
class PropertiesRefreshStateStore(private val file: File) : RefreshStateStore {
    private val lock = Any()
    private var cache: Properties? = null

    private fun props(): Properties = cache ?: Properties().also { p ->
        if (file.isFile) runCatching { file.inputStream().use { p.load(it) } }
        cache = p
    }

    override suspend fun lastRefreshedAt(feedUrl: String): Long? = withContext(Dispatchers.IO) {
        synchronized(lock) { props().getProperty(feedUrl)?.toLongOrNull() }
    }

    override suspend fun setLastRefreshedAt(feedUrl: String, epochMs: Long) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val p = props()
            p.setProperty(feedUrl, epochMs.toString())
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.outputStream().use { p.store(it, "Waves feed refresh state") }
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
            Unit
        }
    }
}

/**
 * Desktop notification through the AWT system tray (macOS shows these as Notification Center banners), posted from
 * the menu bar item [icon] hands over (the cover pill), so Waves keeps a single item in the menu bar. With no item to
 * post from (null), there is no banner. A banner can't be shown quietly, so quiet episodes get none.
 */
class TrayRefreshNotifier(private val icon: () -> TrayIcon?) : RefreshNotifier {
    override fun notifyNewEpisodes(updates: List<PodcastUpdate>, quiet: Boolean) {
        if (updates.isEmpty() || quiet) return
        if (updates.size > MAX_INDIVIDUAL) return notifySummary(updates)
        banners(updates.map { RefreshText.title(it) to RefreshText.body(it) })
    }

    override fun notifySummary(updates: List<PodcastUpdate>) {
        if (updates.isEmpty()) return
        banners(listOf(RefreshText.summary(updates).replaceFirstChar { it.uppercase() } to RefreshText.podcasts(updates)))
    }

    private fun banners(messages: List<Pair<String, String>>) {
        EventQueue.invokeLater {
            runCatching {
                val tray = icon() ?: return@runCatching
                messages.forEach { (title, text) -> tray.displayMessage(title, text, TrayIcon.MessageType.INFO) }
            }
        }
    }

    private companion object {
        const val MAX_INDIVIDUAL = 3
    }
}
