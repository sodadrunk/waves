package io.waves

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Modifier
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.Box
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.getValue
import androidx.lifecycle.lifecycleScope
import io.waves.model.Podcast
import io.waves.refresh.AndroidRefresh
import io.waves.ui.Screen
import io.waves.ui.Tab
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val requestNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* playback works either way */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val graph = (application as WavesApplication).graph
        setContent {
            val session by graph.session.collectAsState()
            // Eases in over the window's background, the app's own colour, once the session is ready.
            val shown = remember { Animatable(if (graph.session.value != null) 1f else 0f) }
            session?.let { s ->
                LaunchedEffect(Unit) { shown.animateTo(1f, tween(AppFadeInMillis)) }
                val navigator = s.state.navigator
                // Hardware / gesture back pops the in-app stack; at a tab root the system handles it (exit).
                BackHandler(enabled = navigator.canGoBack) { navigator.pop() }
                Box(Modifier.graphicsLayer { alpha = shown.value }) { App(s.deps, s.state) }
            }
        }
        if (savedInstanceState == null) {
            askForNotificationsOnce()
            openPodcastFrom(intent)
        }
    }

    // uiMode is handled here, not by recreating: the system bars' icons are picked afresh for a changed light or dark.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        enableEdgeToEdge()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openPodcastFrom(intent)
    }

    /** "New episodes" notification tap: open that podcast's page, or Home for a notification of several. */
    private fun openPodcastFrom(intent: Intent?) {
        if (intent?.getBooleanExtra(AndroidRefresh.EXTRA_SHOW_HOME, false) == true) {
            intent.removeExtra(AndroidRefresh.EXTRA_SHOW_HOME) // not again on recreation
            val graph = (application as WavesApplication).graph
            lifecycleScope.launch { graph.session.filterNotNull().first().state.navigator.select(Tab.Home) }
            return
        }
        val feedUrl = intent?.getStringExtra(AndroidRefresh.EXTRA_FEED_URL) ?: return
        intent.removeExtra(AndroidRefresh.EXTRA_FEED_URL) // don't reopen on recreation
        val graph = (application as WavesApplication).graph
        lifecycleScope.launch {
            val session = graph.session.filterNotNull().first()
            val known = graph.library.subscriptions.first().firstOrNull { it.feedUrl == feedUrl }
            val podcast = known ?: Podcast(feedUrl = feedUrl, title = "")
            session.state.navigator.push(Screen.PodcastDetail(podcast, autoFetch = known == null))
        }
    }

    /** Android 13+: the media playback notification needs POST_NOTIFICATIONS. Asked on first launch only. */
    private fun askForNotificationsOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        val prefs = getSharedPreferences("waves_app", Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_ASKED_NOTIFICATIONS, false)) return
        prefs.edit().putBoolean(KEY_ASKED_NOTIFICATIONS, true).apply()
        requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private companion object {
        const val KEY_ASKED_NOTIFICATIONS = "asked_post_notifications"
        const val AppFadeInMillis = 220
    }
}
