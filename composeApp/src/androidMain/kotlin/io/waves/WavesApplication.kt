package io.waves

import android.app.Activity
import android.app.Application
import android.app.UiModeManager
import android.os.Build
import android.os.Bundle
import io.waves.data.ThemeMode
import io.waves.refresh.AndroidRefresh
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Owns the process-wide [AppGraph] (HTTP client, database, player, sync), so it survives Activity recreation.
 * Holds no Activity references.
 *
 * Foreground/background is derived from started-activity counts (what ProcessLifecycleOwner does, without
 * the extra dependency): background → save playback progress; back to foreground → sync right away.
 */
class WavesApplication : Application() {
    lateinit var graph: AppGraph
        private set

    val graphOrNull: AppGraph? get() = if (::graph.isInitialized) graph else null

    private var startedActivities = 0

    /** An activity has started in this process, which a first start has yet to see. */
    private var wasStarted = false

    /** The app went to the background and hasn't come back since. */
    private var wasBackgrounded = false

    override fun onCreate() {
        super.onCreate()
        graph = createAndroidAppGraph(this)
        graph.start()
        followThemeSetting()
        // Background feed refresh (WorkManager): every hour, with a connection, the feeds that are due.
        AndroidRefresh.init(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                if (startedActivities++ > 0) return
                // In front of its user: sync, and fetch the feeds that are due (a first start only the feeds). An
                // activity made over for a configuration change was in front all along.
                when {
                    wasBackgrounded -> graph.onForeground()
                    !wasStarted -> graph.refreshDueFeeds()
                }
                wasStarted = true
                wasBackgrounded = false
            }

            override fun onActivityStopped(activity: Activity) {
                // A configuration-change recreation is not "going to the background".
                if (--startedActivities == 0 && !activity.isChangingConfigurations) {
                    wasBackgrounded = true
                    graph.onBackground()
                    graph.appScope.launch { graph.saveProgress() }
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    /**
     * Android 12+ keeps the app's own night mode (Settings → Theme), so the starting window, the system bars and the
     * app's resources are in it too, not just what Compose draws. Earlier versions go by the device's.
     */
    private fun followThemeSetting() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val uiModes = getSystemService(UiModeManager::class.java) ?: return
        graph.appScope.launch {
            graph.settings.settings.map { it.theme }.distinctUntilChanged().collect { theme ->
                val mode = when (theme) {
                    ThemeMode.System -> UiModeManager.MODE_NIGHT_AUTO
                    ThemeMode.Light -> UiModeManager.MODE_NIGHT_NO
                    ThemeMode.Dark -> UiModeManager.MODE_NIGHT_YES
                }
                uiModes.setApplicationNightMode(mode)
            }
        }
    }
}
