package io.waves.refresh

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.waves.AppGraph
import io.waves.R
import io.waves.WavesApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * Android's background feed refresh. From `Application.onCreate`, once the [AppGraph] is built:
 * ```
 * AndroidRefresh.init(this)   // notification channels + the hourly look for due feeds
 * ```
 * The work itself is the graph's ([AppGraph.lookForNewEpisodes]): the feeds that are due are fetched and what they
 * bring is told of as Settings says. POST_NOTIFICATIONS must be granted at runtime by the UI on Android 13+; without
 * it, refresh still runs but posts nothing.
 */
object AndroidRefresh {
    /** New episodes that make a sound. */
    const val CHANNEL_ID = "new_episodes"

    /** New episodes listed without one: from the shows the listener seldom plays, under "Shows you play". */
    const val QUIET_CHANNEL_ID = "new_episodes_quiet"

    /** The show a notification's tap opens. */
    const val EXTRA_FEED_URL = "io.waves.refresh.FEED_URL"

    /** A notification for several shows: its tap opens Home, where they're listed. */
    const val EXTRA_SHOW_HOME = "io.waves.refresh.SHOW_HOME"
    private const val PERIODIC_WORK = "waves-feed-refresh"

    /** Sets up the channels and the look for due feeds every [interval] (min 15 min). */
    fun init(context: Context, interval: Duration = 1.hours) {
        val app = context.applicationContext
        createChannels(app)
        schedule(app, interval)
    }

    /**
     * Every [interval], with a connection and a battery that isn't low. Most looks fetch a few feeds or none
     * ([FeedRefresher.refreshDue]), so they can come often.
     */
    fun schedule(context: Context, interval: Duration = 1.hours) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true)
            .build()
        val request = PeriodicWorkRequestBuilder<FeedRefreshWorker>(interval.toJavaDuration()).setConstraints(constraints).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC_WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(PERIODIC_WORK)
    }

    internal fun createChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "New episodes", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "New episodes from your subscriptions"
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(QUIET_CHANNEL_ID, "New episodes, quietly", NotificationManager.IMPORTANCE_LOW).apply {
                description = "New episodes from the shows you seldom play, without a sound"
            },
        )
    }
}

/** Fetches the feeds that are due and tells of their new episodes, as Settings says. */
class FeedRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        // Started by WorkManager before the application built its graph: wait a bit, then retry later.
        val graph = withTimeoutOrNull(GRAPH_WAIT) { awaitGraph() } ?: return Result.retry()
        if (graph.offline.value) return Result.success()
        val result = try {
            graph.lookForNewEpisodes()
        } catch (e: CancellationException) {
            throw e // WorkManager stopped us and reschedules on its own; the look goes on in the app's scope
        } catch (e: Exception) {
            return Result.retry()
        }
        // Not a feed fetched: the connection, most likely, so soon again. Only so many times, though: it may as
        // well be the one feed due whose server is gone, and the next hour's look comes anyway.
        val nothingFetched = result.total > 0 && result.succeeded == 0
        return if (nothingFetched && runAttemptCount < RETRIES) Result.retry() else Result.success()
    }

    private suspend fun awaitGraph(): AppGraph {
        val app = applicationContext as WavesApplication
        while (true) {
            app.graphOrNull?.let { return it }
            delay(50)
        }
    }

    private companion object {
        val GRAPH_WAIT = 30.seconds

        /** Looks tried again (half a minute on, then a minute) within one hour's turn when none of its feeds came. */
        const val RETRIES = 2
    }
}

/**
 * New episodes as notifications: one per podcast (its tap opens the show), on the channel that makes a sound or the
 * quiet one, or one summary for them all (its tap opens Home). A podcast's notification still showing when more of
 * its episodes come keeps the earlier ones listed.
 */
class AndroidRefreshNotifier(private val context: Context) : RefreshNotifier {
    private val manager get() = NotificationManagerCompat.from(context)

    override fun notifyNewEpisodes(updates: List<PodcastUpdate>, quiet: Boolean) {
        if (updates.isEmpty() || !allowed()) return
        AndroidRefresh.createChannels(context)
        val showing = showing().filter { it.tag == NOTIFICATION_TAG }.associateBy { it.id }
        for (update in updates) {
            val feedUrl = update.podcast.feedUrl
            val id = feedUrl.hashCode()
            // By guid, not by title: two episodes may be called the same.
            val shown = showing[id]?.notification?.extras
            val earlier = shown?.getStringArrayList(EXTRA_GUIDS).orEmpty().zip(shown?.getStringArrayList(EXTRA_TITLES).orEmpty())
            val episodes = (update.newEpisodes.map { it.guid to it.title } + earlier).distinctBy { it.first }.take(MAX_TITLES)
            val titles = episodes.map { it.second }
            val notification = NotificationCompat.Builder(context, if (quiet) AndroidRefresh.QUIET_CHANNEL_ID else AndroidRefresh.CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_waves)
                .setContentTitle(RefreshText.title(update))
                .setContentText(RefreshText.body(titles))
                .setStyle(NotificationCompat.InboxStyle().also { s -> titles.take(MAX_LINES).forEach(s::addLine) })
                .setNumber(titles.size)
                .setAutoCancel(true)
                .setContentIntent(open(id) { putExtra(AndroidRefresh.EXTRA_FEED_URL, feedUrl) })
                .addExtras(
                    android.os.Bundle().apply {
                        putStringArrayList(EXTRA_GUIDS, ArrayList(episodes.map { it.first }))
                        putStringArrayList(EXTRA_TITLES, ArrayList(titles))
                    },
                )
                .build()
            if (!post(NOTIFICATION_TAG, id, notification)) return
        }
    }

    override fun notifySummary(updates: List<PodcastUpdate>) {
        if (updates.isEmpty() || !allowed()) return
        AndroidRefresh.createChannels(context)
        val lines = updates.flatMap { update -> update.newEpisodes.map { "${update.podcast.title}: ${it.title}" } }
        val style = NotificationCompat.InboxStyle().also { s ->
            lines.take(MAX_LINES).forEach(s::addLine)
            if (lines.size > MAX_LINES) s.setSummaryText("+${lines.size - MAX_LINES} more")
        }
        val notification = NotificationCompat.Builder(context, AndroidRefresh.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_waves)
            .setContentTitle(RefreshText.summary(updates))
            .setContentText(RefreshText.podcasts(updates))
            .setStyle(style)
            .setNumber(lines.size)
            .setAutoCancel(true)
            .setContentIntent(open(SUMMARY_ID) { putExtra(AndroidRefresh.EXTRA_SHOW_HOME, true) })
            .addExtras(android.os.Bundle().apply { putStringArrayList(EXTRA_FEEDS, ArrayList(updates.map { it.podcast.feedUrl })) })
            .build()
        post(SUMMARY_TAG, SUMMARY_ID, notification)
    }

    override fun clear(keep: Set<String>) {
        val keptIds = keep.mapTo(HashSet()) { it.hashCode() }
        for (shown in showing()) {
            val stays = when (shown.tag) {
                NOTIFICATION_TAG -> shown.id in keptIds
                // A summary stays while it tells of a show that is to be kept.
                SUMMARY_TAG -> shown.notification.extras?.getStringArrayList(EXTRA_FEEDS).orEmpty().any { it in keep }
                else -> true
            }
            if (!stays) manager.cancel(shown.tag, shown.id)
        }
    }

    private fun allowed(): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        return manager.areNotificationsEnabled()
    }

    /** This app's notifications in the shade now. */
    private fun showing() = runCatching {
        context.getSystemService(NotificationManager::class.java).activeNotifications.toList()
    }.getOrDefault(emptyList())

    /** False when the system refuses the notification (the permission went meanwhile). */
    private fun post(tag: String, id: Int, notification: Notification): Boolean = try {
        manager.notify(tag, id, notification)
        true
    } catch (_: SecurityException) {
        false
    }

    /** Opens the app; [extras] say where. [request] keeps one notification's intent apart from another's. */
    private fun open(request: Int, extras: Intent.() -> Unit): PendingIntent? {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            extras()
        } ?: return null
        return PendingIntent.getActivity(context, request, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private companion object {
        const val NOTIFICATION_TAG = "new_episodes"
        const val SUMMARY_TAG = "new_episodes_summary"
        const val SUMMARY_ID = Int.MIN_VALUE

        /** The episodes a podcast's notification tells of (guids, and their titles alongside), for the next one to list them again. */
        const val EXTRA_GUIDS = "io.waves.refresh.GUIDS"
        const val EXTRA_TITLES = "io.waves.refresh.TITLES"

        /** The shows a summary tells of, by feed URL. */
        const val EXTRA_FEEDS = "io.waves.refresh.FEEDS"
        const val MAX_TITLES = 10
        const val MAX_LINES = 6
    }
}

/** [RefreshStateStore] in SharedPreferences (feedUrl -> epoch ms). */
class SharedPrefsRefreshStateStore(context: Context) : RefreshStateStore {
    private val prefs = context.applicationContext.getSharedPreferences("waves_refresh_state", Context.MODE_PRIVATE)

    override suspend fun lastRefreshedAt(feedUrl: String): Long? = withContext(Dispatchers.IO) {
        if (prefs.contains(feedUrl)) prefs.getLong(feedUrl, 0L) else null
    }

    override suspend fun setLastRefreshedAt(feedUrl: String, epochMs: Long) = withContext(Dispatchers.IO) {
        prefs.edit().putLong(feedUrl, epochMs).apply()
    }
}
