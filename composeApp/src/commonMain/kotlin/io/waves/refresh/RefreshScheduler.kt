package io.waves.refresh

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * In-process refresh loop (used on desktop; Android uses WorkManager): on [start] after [initialDelay], then every
 * [period], and on [refreshNow], it refreshes the feeds that are due ([FeedRefresher.refreshDue]), which most times
 * is a few of them or none. Every look's result, new episodes or not, goes to [onResult].
 * While [enabled] is false (offline mode) the loop waits and nothing is fetched.
 *
 * A look under way when the loop is stopped or [enabled] turns false is cut short with it, and the episodes it had
 * stored by then never reach [onResult]. Where that matters, pass a [look] that runs to its end whoever waits for it.
 */
class RefreshScheduler(
    val refresher: FeedRefresher,
    private val scope: CoroutineScope,
    private val onResult: suspend (RefreshResult) -> Unit = {},
    private val period: Duration = 15.minutes,
    private val initialDelay: Duration = Duration.ZERO,
    enabled: Flow<Boolean> = flowOf(true),
    initiallyEnabled: Boolean = true,
    /** One look for due feeds. */
    private val look: suspend () -> RefreshResult = { refresher.refreshDue() },
) {
    val status: StateFlow<RefreshStatus> get() = refresher.status

    private val now = Channel<Unit>(Channel.CONFLATED)
    private val enabledState = MutableStateFlow(initiallyEnabled)
    private var job: Job? = null

    init {
        scope.launch { enabled.collect { enabledState.value = it } }
    }

    /** Starts the loop; idempotent. While [enabled] is false the loop waits and [refreshNow] does nothing. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            var first = true
            enabledState.collectLatest { on ->
                if (!on) return@collectLatest
                if (first && initialDelay > Duration.ZERO) delay(initialDelay)
                first = false
                now.tryReceive() // drop requests made before this run
                while (true) {
                    runOnce()
                    // Wait for the period to elapse or an explicit refreshNow(), whichever comes first.
                    select {
                        now.onReceive {}
                        onTimeout(period) {}
                    }
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /** Looks for due feeds as soon as possible (restarts the period when the loop is running). No-op while disabled. */
    fun refreshNow() {
        if (!enabledState.value) return
        if (job?.isActive == true) now.trySend(Unit) else scope.launch { runOnce() }
    }

    private suspend fun runOnce() {
        try {
            val result = look()
            // Handed on even if the loop is stopped just now: what was stored is no longer new for the next look.
            withContext(NonCancellable) { onResult(result) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Per-feed errors are already in the result; anything else (e.g. DB) is retried next period.
        }
    }
}
