package com.rysal.happytv.ui.player

import androidx.media3.common.Player
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * #279: when live playback counts as stalled, in one place.
 *
 * A live stream that stops delivering data sits in BUFFERING until ExoPlayer's own load retries give
 * up (32 s in the incident). The watchdog treats [STALL_TIMEOUT_MILLIS] of uninterrupted buffering
 * with no player error as one failed attempt; each retry then gets the same time, so a dead stream
 * reaches the offline card after [MAX_ERRORS_IN_WINDOW][PlayerViewModel.MAX_ERRORS_IN_WINDOW]
 * timeouts, about 30 s.
 */
internal object StallPolicy {

    /** How long live playback may sit in BUFFERING (start-up or mid-stream) before it is retried. */
    const val STALL_TIMEOUT_MILLIS = 10_000L

    /**
     * Whether the clock should be running. Only live content that is ready on screen, only while the
     * player is buffering and meant to be playing: paused playback, a loading channel, an error
     * card and movies or episodes never arm it.
     */
    fun shouldWatch(liveReady: Boolean, playbackState: Int, playWhenReady: Boolean): Boolean =
        liveReady && playWhenReady && playbackState == Player.STATE_BUFFERING
}

/**
 * Runs the stall clock. [update] is called whenever any input of [StallPolicy.shouldWatch] may have
 * changed: it starts the clock on the first true (and leaves a running one alone, so repeated
 * BUFFERING callbacks never restart it) and cancels it on false. [cancel] is for stop and channel
 * change. When the clock runs out [onFire] gets the elapsed milliseconds and the clock is idle again;
 * the retry's own BUFFERING starts the next one.
 */
internal class StallWatchdog(
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val timeoutMillis: Long = StallPolicy.STALL_TIMEOUT_MILLIS,
    private val onFire: (elapsedMillis: Long) -> Unit,
) {
    private var job: Job? = null

    val running: Boolean get() = job?.isActive == true

    fun update(watch: Boolean) {
        if (!watch) {
            cancel()
            return
        }
        if (running) return
        val startedAt = now()
        job = scope.launch {
            delay(timeoutMillis)
            job = null
            onFire(now() - startedAt)
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
    }
}
