package com.rysal.happytv.ui.player

import androidx.media3.common.Player
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #279: the stall decision and the clock behind it, on virtual time (no sleeping). */
@OptIn(ExperimentalCoroutinesApi::class)
class StallWatchdogTest {

    @Test
    fun `only buffering live content that should be playing is watched`() {
        val buffering = Player.STATE_BUFFERING
        assertTrue(StallPolicy.shouldWatch(liveReady = true, playbackState = buffering, playWhenReady = true))
        assertFalse("paused playback never stalls", StallPolicy.shouldWatch(true, buffering, playWhenReady = false))
        assertFalse("movies, episodes, loading and error cards", StallPolicy.shouldWatch(liveReady = false, buffering, true))
        assertFalse(StallPolicy.shouldWatch(true, Player.STATE_READY, true))
        assertFalse(StallPolicy.shouldWatch(true, Player.STATE_IDLE, true))
        assertFalse(StallPolicy.shouldWatch(true, Player.STATE_ENDED, true))
    }

    @Test
    fun `the timeout is ten seconds`() {
        assertEquals(10_000L, StallPolicy.STALL_TIMEOUT_MILLIS)
    }

    @Test
    fun `recovery before the timeout does nothing`() = runTest {
        val fired = mutableListOf<Long>()
        val dog = StallWatchdog(backgroundScope, { testScheduler.currentTime }) { fired += it }
        dog.update(true)
        advanceTimeBy(9_999)
        runCurrent()
        dog.update(false) // READY
        advanceTimeBy(60_000)
        runCurrent()
        assertTrue(fired.isEmpty())
        assertFalse(dog.running)
    }

    @Test
    fun `ten seconds of buffering fires once with the elapsed time`() = runTest {
        val fired = mutableListOf<Long>()
        val dog = StallWatchdog(backgroundScope, { testScheduler.currentTime }) { fired += it }
        dog.update(true)
        advanceTimeBy(9_999)
        runCurrent()
        assertTrue(fired.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(10_000L), fired)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals("one fire per stall until the retry buffers again", 1, fired.size)
    }

    @Test
    fun `repeated buffering callbacks do not restart the clock`() = runTest {
        val fired = mutableListOf<Long>()
        val dog = StallWatchdog(backgroundScope, { testScheduler.currentTime }) { fired += it }
        dog.update(true)
        advanceTimeBy(6_000)
        dog.update(true)
        advanceTimeBy(4_000)
        runCurrent()
        assertEquals(listOf(10_000L), fired)
    }

    @Test
    fun `each retry gets the same ten seconds`() = runTest {
        val fired = mutableListOf<Long>()
        val dog = StallWatchdog(backgroundScope, { testScheduler.currentTime }) { fired += it }
        repeat(3) {
            dog.update(true)
            advanceTimeBy(10_000)
            runCurrent()
        }
        assertEquals(listOf(10_000L, 10_000L, 10_000L), fired)
        assertEquals(30_000L, testScheduler.currentTime)
    }

    @Test
    fun `cancel stops a running clock`() = runTest {
        val fired = mutableListOf<Long>()
        val dog = StallWatchdog(backgroundScope, { testScheduler.currentTime }) { fired += it }
        dog.update(true)
        advanceTimeBy(5_000)
        dog.cancel()
        advanceTimeBy(60_000)
        runCurrent()
        assertTrue(fired.isEmpty())
    }
}
