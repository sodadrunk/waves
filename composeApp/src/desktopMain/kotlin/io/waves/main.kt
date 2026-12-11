package io.waves

import androidx.compose.runtime.CompositionLocalProvider
import io.waves.ui.DevRibbon
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.application
import io.waves.data.ThemeMode
import io.waves.player.JavaFxRuntime
import io.waves.player.MacNowPlaying
import io.waves.player.currentCoverArt
import io.waves.refresh.DesktopRefresh
import io.waves.refresh.TrayRefreshNotifier
import io.waves.refresh.except
import io.waves.ui.LocalWheelGesture
import io.waves.ui.MacWheelGesture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.awt.Desktop
import java.awt.Frame
import java.awt.KeyboardFocusManager
import java.awt.desktop.AppReopenedListener
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

private const val SHUTDOWN_TIMEOUT_MS = 5_000L

/** How long the window's size has to hold still before it's kept: a resize drag would otherwise write all along. */
private const val KEEP_SIZE_AFTER_MS = 500L

fun main() {
    var quit: () -> Unit = {}
    val graph = createDesktopAppGraph(quitApp = { SwingUtilities.invokeLater { quit() } })
    graph.start()
    // Background feed refresh (on start, then hourly) sharing the app's database and cached HTTP client.
    // Pauses while offline; episodes a feed no longer lists are reported so their local audio can be cleaned up.
    val refresher = DesktopRefresh.createRefresher(graph.library, graph.feeds)
    // Per-show notification choices (synced), kept current for the tray notifier to read.
    val silencedShows = graph.library.showSettings.stateIn(CoroutineScope(Dispatchers.Default), SharingStarted.Eagerly, emptyMap())
    refresher.onEpisodesAbsent = graph::noteEpisodesAbsent
    val refresh = DesktopRefresh.start(
        graph.library,
        refresher = refresher,
        // Banners come from the menu bar item, the cover pill.
        notifier = TrayRefreshNotifier(MenuBarTray::forBanners).except {
            silencedShows.value.values.filterNot { it.notify }.mapTo(HashSet()) { it.feedUrl }
        },
        enabled = graph.offline.map { !it },
        initiallyEnabled = !graph.offline.value,
    )
    // The main window opens at the size it had when last used.
    val windowSizes = WindowSizeStore()
    val windowState = WindowState(size = windowSizes.load())
    var keptSize = windowState.size
    // A maximized or full-screen window's size isn't the one to come back to.
    fun floatingSize(): DpSize? = windowState.size.takeIf { windowState.placement == WindowPlacement.Floating }

    var shutDown = false
    // Runs on the EDT; nothing in shutdown needs the EDT (DB writes run on Dispatchers.IO), so blocking is safe.
    fun shutdown() {
        if (shutDown) return
        shutDown = true
        floatingSize()?.takeIf { it != keptSize }?.let(windowSizes::save)
        refresh.stop()
        runBlocking { withTimeoutOrNull(SHUTDOWN_TIMEOUT_MS) { graph.shutdown() } }
        if (JavaFxRuntime.isStarted) javafx.application.Platform.exit()
    }

    quit = {
        shutdown()
        exitProcess(0)
    }

    // Cmd+Q / Dock "Quit" bypass the window close request; route them through the same shutdown.
    if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.APP_QUIT_HANDLER)) {
        Desktop.getDesktop().setQuitHandler { _, response ->
            shutdown()
            response.performQuit()
        }
    }

    // On macOS closing the window only hides it: playback, the menu bar item and Now Playing carry on, and the
    // Dock icon, the menu bar popover or Cmd+Q bring it back or quit. Elsewhere closing the window quits.
    val keepRunningWhenClosed = System.getProperty("os.name").orEmpty().startsWith("Mac")
    var mainVisible by mutableStateOf(true)
    var mainWindow: ComposeWindow? = null
    fun showMain() {
        mainVisible = true
        // Asked for from the menu bar popover, Waves isn't the active app (the popover doesn't make it one): a
        // window brought forward then stays behind the active app's, and isn't given the keyboard.
        runCatching {
            val desktop = Desktop.getDesktop()
            if (desktop.isSupported(Desktop.Action.APP_REQUEST_FOREGROUND)) desktop.requestForeground(true)
        }
        fun front() {
            mainWindow?.apply {
                if (extendedState and Frame.ICONIFIED != 0) extendedState = extendedState and Frame.ICONIFIED.inv()
                isVisible = true
                toFront()
                requestFocus()
            }
        }
        front()
        // Again once Waves is the active app: focus asked for before that isn't given.
        SwingUtilities.invokeLater(::front)
    }
    // Cmd+W closes the main window whichever part of it has the keyboard; the window's own key handler only hears
    // of keys while its content has it, which it may not after the window was hidden and shown again.
    var closeMain: () -> Unit = {}
    KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher { event ->
        val window = mainWindow
        val closes = event.id == java.awt.event.KeyEvent.KEY_PRESSED && event.isMetaDown &&
            event.keyCode == java.awt.event.KeyEvent.VK_W && window != null && window.isActive
        if (closes) closeMain()
        closes
    }
    if (keepRunningWhenClosed && Desktop.isDesktopSupported()) {
        Desktop.getDesktop().addAppEventListener(AppReopenedListener { showMain() })
    }

    val wheelGesture = MacWheelGesture.start()
    application {
        val session by graph.session.collectAsState()
        val close = {
            if (keepRunningWhenClosed) {
                mainVisible = false
            } else {
                shutdown()
                exitApplication()
            }
        }
        closeMain = close
        Window(
            onCloseRequest = close,
            visible = mainVisible,
            title = "Waves",
            icon = appIcon,
            state = windowState,
        ) {
            LaunchedEffect(window) { mainWindow = window }
            // The title bar in the app's light or dark, which may not be the system's.
            session?.let { s ->
                val theme by s.state.theme.collectAsState()
                LaunchedEffect(window, theme) { window.setAppearance(theme) }
            }
            LaunchedEffect(windowState) {
                snapshotFlow { floatingSize() }
                    .filterNotNull()
                    .distinctUntilChanged()
                    .drop(1)
                    .collectLatest { size ->
                        delay(KEEP_SIZE_AFTER_MS)
                        keptSize = size
                        withContext(Dispatchers.IO) { windowSizes.save(size) }
                    }
            }
            Box(Modifier.fillMaxSize()) {
                session?.let { s ->
                    if (wheelGesture == null) App(s.deps, s.state)
                    else CompositionLocalProvider(LocalWheelGesture provides wheelGesture) { App(s.deps, s.state) }
                }
                // A development build says so, over every screen.
                if (!BuildInfo.IS_RELEASE) DevRibbon()
            }
        }
        session?.let { s ->
            val episodeCover = remember(s) { currentCoverArt(s.state.playback, graph.http, graph.appScope) }
            DisposableEffect(s) {
                val nowPlaying = MacNowPlaying.start(s.state.playback, episodeCover, graph.appScope)
                onDispose { nowPlaying?.stop() }
            }
            // The show's own cover, as the show page's collapsed chip has; episode artwork is often a wide still.
            val showCover = remember(s) { currentCoverArt(s.state.playback, graph.http, graph.appScope, preferShow = true) }
            MenuBar(s.state, showCover, onOpenApp = ::showMain, onQuit = { quit() }, wheelGesture = wheelGesture)
        }
    }
    shutdown()
    exitProcess(0)
}

/**
 * macOS draws the window's title bar light or dark as [theme] says. An appearance name it doesn't know (the empty
 * one) clears the window's own, so it follows the system again.
 */
private fun ComposeWindow.setAppearance(theme: ThemeMode) {
    val name = when (theme) {
        ThemeMode.System -> ""
        ThemeMode.Light -> "NSAppearanceNameAqua"
        ThemeMode.Dark -> "NSAppearanceNameDarkAqua"
    }
    rootPane.putClientProperty("apple.awt.windowAppearance", name)
}
