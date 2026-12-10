package com.rysal.happytv.ui.feedback

import android.view.KeyEvent
import com.rysal.happytv.ui.player.HostMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #267: the shared Back handling every screen gets. Key events go in as the window callback would
 * send them; the timer is fired by hand at the 3 second mark. Every Back down and repeat is held
 * back (consumed); a release before 3 s replays one short Back through the `replay` callback.
 */
class BackHoldControllerTest {

    private class FakeTimer : HoldTimer {
        var task: (() -> Unit)? = null
        var delay = 0L
        override fun start(delayMillis: Long, task: () -> Unit) {
            this.task = task
            delay = delayMillis
        }

        override fun cancel() {
            task = null
        }

        fun fire() {
            val t = task ?: return
            task = null
            t()
        }
    }

    private class FakeDelegate(override val mode: HostMode?) : BackHoldDelegate {
        var stops = 0
        var returns = 0
        override fun stop() { stops++ }
        override fun returnToFull() { returns++ }
    }

    private val timer = FakeTimer()
    private var reports = 0
    private var replays = 0
    private val controller = BackHoldController(timer, onReport = { reports++ })

    private val t0 = 10_000L

    private fun down(repeat: Int = 0, at: Long = t0, longPress: Boolean = false, key: Int = KeyEvent.KEYCODE_BACK) =
        controller.dispatch(key, KeyEvent.ACTION_DOWN, repeat, longPress, t0, at, replay = { replays++ })

    private fun up(at: Long, key: Int = KeyEvent.KEYCODE_BACK) =
        controller.dispatch(key, KeyEvent.ACTION_UP, 0, false, t0, at, replay = { replays++ })

    @Test
    fun `a short press is held back and replayed once on release`() {
        assertTrue("the down is held back", down())
        assertEquals("nothing reaches the screen yet", 0, replays)
        assertTrue(up(at = t0 + 90))
        assertEquals(1, replays)
        assertEquals(0, reports)
        assertEquals(null, timer.task)
    }

    @Test
    fun `holding 3 seconds anywhere saves a report once, the screen never sees the press and the release is swallowed`() {
        assertTrue(down())
        assertTrue(down(repeat = 1, at = t0 + 600, longPress = true))
        timer.fire()
        assertEquals(1, reports)
        assertTrue(down(repeat = 30, at = t0 + 3_100, longPress = true))
        assertTrue(up(at = t0 + 3_400))
        assertEquals(1, reports)
        assertEquals("no Back was replayed: nothing navigated", 0, replays)
        // The next press is a normal short Back again.
        assertTrue(down(at = t0 + 5_000))
        assertTrue(up(at = t0 + 5_050))
        assertEquals(1, replays)
    }

    @Test
    fun `a hold released before 3 seconds is one short back and no report`() {
        down()
        down(repeat = 1, at = t0 + 600, longPress = true)
        down(repeat = 2, at = t0 + 650)
        assertTrue(up(at = t0 + 2_500))
        assertEquals(1, replays)
        timer.fire() // cancelled by the release: nothing left to fire
        assertEquals(0, reports)
    }

    @Test
    fun `in full screen a hold released before 3 seconds stops playback and nothing is reported or replayed`() {
        val player = FakeDelegate(HostMode.Full)
        controller.delegate = player
        assertTrue(down())
        assertTrue(down(repeat = 1, at = t0 + 600, longPress = true))
        assertTrue(down(repeat = 2, at = t0 + 650))
        assertEquals("stop waits for the release", 0, player.stops)
        assertTrue(up(at = t0 + 1_000))
        assertEquals(1, player.stops)
        assertEquals(0, reports)
        assertEquals(0, replays)
    }

    @Test
    fun `in full screen a short press is replayed`() {
        val player = FakeDelegate(HostMode.Full)
        controller.delegate = player
        down()
        assertTrue(up(at = t0 + 120))
        assertEquals(1, replays)
        assertEquals(0, player.stops)
    }

    @Test
    fun `in full screen holding to 3 seconds reports and playback keeps going`() {
        val player = FakeDelegate(HostMode.Full)
        controller.delegate = player
        down()
        down(repeat = 1, at = t0 + 600, longPress = true)
        timer.fire()
        assertTrue(up(at = t0 + 3_500))
        assertEquals(1, reports)
        assertEquals(0, player.stops)
        assertEquals(0, replays)
    }

    @Test
    fun `in the preview a hold returns to full screen at 2 seconds while the key is still down`() {
        val player = FakeDelegate(HostMode.Preview)
        controller.delegate = player
        assertTrue(down())
        assertEquals("the preview hold is 2 s", 2_000L, timer.delay)
        down(repeat = 1, at = t0 + 600, longPress = true)
        assertEquals(0, player.returns)
        timer.fire()
        assertEquals("fired on press, before any release", 1, player.returns)
        assertEquals(null, timer.task)
        // The rest of the press: repeats and the release are swallowed, no short Back, no report.
        assertTrue(down(repeat = 20, at = t0 + 3_100, longPress = true))
        assertTrue(up(at = t0 + 3_500))
        assertEquals(1, player.returns)
        assertEquals(0, reports)
        assertEquals(0, replays)
        assertEquals(0, player.stops)
    }

    @Test
    fun `a hold that starts in the preview and ends in full screen neither reports nor stops nor replays`() {
        val player = FakeDelegate(HostMode.Preview)
        controller.delegate = player
        down()
        timer.fire()
        val full = FakeDelegate(HostMode.Full)
        controller.delegate = full
        assertTrue(down(repeat = 30, at = t0 + 3_200, longPress = true))
        assertTrue(up(at = t0 + 4_000))
        assertEquals(0, reports)
        assertEquals(0, full.stops)
        assertEquals(0, replays)
        // The next press in full screen is a normal short Back.
        down(at = t0 + 6_000)
        assertEquals("full screen keeps the 3 s report hold", 3_000L, timer.delay)
        assertTrue(up(at = t0 + 6_050))
        assertEquals(1, replays)
    }

    @Test
    fun `a repeat past 2 seconds returns to full screen even if the timer is late`() {
        val player = FakeDelegate(HostMode.Preview)
        controller.delegate = player
        down()
        assertTrue(down(repeat = 40, at = t0 + 2_050, longPress = true))
        assertEquals(1, player.returns)
        assertTrue(up(at = t0 + 2_300))
        assertEquals(1, player.returns)
        assertEquals(0, replays)
    }

    @Test
    fun `in the preview a hold cut off by focus loss does not return and its release is swallowed`() {
        val player = FakeDelegate(HostMode.Preview)
        controller.delegate = player
        down()
        controller.cancelSequence()
        timer.fire()
        assertEquals(0, player.returns)
        assertTrue(up(at = t0 + 2_500))
        assertEquals(0, player.returns)
        assertEquals(0, replays)
    }

    @Test
    fun `the preview timer does nothing once the host has left the preview`() {
        val player = FakeDelegate(HostMode.Preview)
        controller.delegate = player
        down()
        controller.delegate = FakeDelegate(HostMode.Full)
        timer.fire()
        assertEquals(0, reports)
        assertEquals(0, player.returns)
    }

    @Test
    fun `in the preview a release before 2 seconds is a replayed short back`() {
        val player = FakeDelegate(HostMode.Preview)
        controller.delegate = player
        down()
        assertTrue(up(at = t0 + 1_500))
        assertEquals(1, replays)
        assertEquals(0, player.returns)
    }

    @Test
    fun `an idle player host behaves like any other screen`() {
        controller.delegate = FakeDelegate(HostMode.Idle)
        down()
        assertTrue(up(at = t0 + 400))
        assertEquals(1, replays)
        assertEquals(0, reports)
        down()
        timer.fire()
        assertTrue(up(at = t0 + 3_200))
        assertEquals(1, reports)
        assertEquals(1, replays)
    }

    @Test
    fun `other keys are ignored and do not disturb a Back hold`() {
        down()
        assertFalse(down(key = KeyEvent.KEYCODE_DPAD_UP))
        assertFalse(up(at = t0 + 50, key = KeyEvent.KEYCODE_DPAD_UP))
        timer.fire()
        assertEquals("the Back timer still fired", 1, reports)
    }

    @Test
    fun `a late timer is covered by the repeat that reaches 3 seconds`() {
        down()
        assertTrue(down(repeat = 40, at = t0 + 3_000, longPress = true))
        assertEquals(1, reports)
        assertTrue(up(at = t0 + 3_100))
        assertEquals(0, replays)
    }

    @Test
    fun `losing focus or pausing mid-hold neither replays nor reports, and the release is swallowed`() {
        down()
        down(repeat = 1, at = t0 + 600, longPress = true)
        controller.cancelSequence()
        timer.fire()
        assertEquals("the timer was cancelled", 0, reports)
        assertTrue("its release is swallowed", up(at = t0 + 5_000))
        assertEquals("nothing replayed", 0, replays)
        assertEquals(0, reports)
        // The next press works as usual.
        down()
        assertTrue(up(at = t0 + 80))
        assertEquals(1, replays)
    }

    @Test
    fun `cancelling the controller drops the pending timer`() {
        down()
        controller.cancel()
        timer.fire()
        assertEquals(0, reports)
    }
}
