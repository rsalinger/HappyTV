package com.rysal.happytv.ui.player

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #267: the Back sequence. Every key-down and repeat is held back from the screen. A release before
 * 3 s is a replayed short Back, except a hold in full screen (stop) or a 2 s hold in the
 * preview (#294: returns to full at 2 s while held, release swallowed). At 3 s a report fires, nothing else happens and the release is swallowed.
 */
class LongBackSequenceTest {

    private val seq = LongBackSequence()

    private fun down(mode: HostMode?, repeat: Int = 0, flag: Boolean = false, held: Long = 0L) =
        seq.onDown(mode, repeat, flag, held)

    @Test
    fun `a short press is held back and replayed on release on every screen`() {
        for (mode in listOf(HostMode.Full, HostMode.Preview, HostMode.Idle, null)) {
            assertEquals(LongBackDecision.Consume, down(mode))
            assertEquals(LongBackDecision.Replay, seq.onUp(mode, 120))
        }
    }

    @Test
    fun `a hold in full released before 3 seconds stops on release and swallows the repeats`() {
        assertEquals(LongBackDecision.Consume, down(HostMode.Full))
        assertEquals(LongBackDecision.Consume, down(HostMode.Full, repeat = 1, flag = true, held = 600))
        assertEquals(LongBackDecision.Consume, down(HostMode.Full, repeat = 2, flag = true, held = 700))
        assertEquals(LongBackDecision.FireStop, seq.onUp(HostMode.Full, 1_000))
        // The next press starts clean.
        assertEquals(LongBackDecision.Consume, down(HostMode.Full))
        assertEquals(LongBackDecision.Replay, seq.onUp(HostMode.Full, 100))
    }

    @Test
    fun `the long press flag alone makes a hold in full`() {
        down(HostMode.Full)
        assertEquals(LongBackDecision.Consume, down(HostMode.Full, repeat = 0, flag = true, held = 500))
        assertEquals(LongBackDecision.FireStop, seq.onUp(HostMode.Full, 900))
    }

    @Test
    fun `a hold in full that reaches 3 seconds reports once, does not stop, and swallows the release`() {
        down(HostMode.Full)
        assertEquals(LongBackDecision.Consume, down(HostMode.Full, repeat = 1, flag = true, held = 600))
        assertEquals(LongBackDecision.FireReport, seq.onReportTimeout())
        assertEquals(LongBackDecision.Pass, seq.onReportTimeout())
        assertEquals(LongBackDecision.Consume, down(HostMode.Full, repeat = 40, flag = true, held = 3_100))
        assertEquals(LongBackDecision.Consume, seq.onUp(HostMode.Full, 3_400))
        assertEquals(LongBackDecision.Consume, down(HostMode.Full))
        assertEquals(LongBackDecision.Replay, seq.onUp(HostMode.Full, 80))
    }

    @Test
    fun `a repeat at 3 seconds fires the report even if the timer is late`() {
        down(HostMode.Full)
        assertEquals(LongBackDecision.FireReport, down(HostMode.Full, repeat = 30, flag = true, held = 3_000))
        assertEquals(LongBackDecision.Consume, seq.onUp(HostMode.Full, 3_050))
    }

    @Test
    fun `in preview a release under 2 seconds is a short back`() {
        down(HostMode.Preview)
        assertEquals(LongBackDecision.Consume, down(HostMode.Preview, repeat = 1, flag = true, held = 600))
        assertEquals(LongBackDecision.Replay, seq.onUp(HostMode.Preview, 1_500))
    }

    @Test
    fun `in preview the hold returns to full at 2 seconds while held and the release is swallowed`() {
        down(HostMode.Preview)
        assertEquals(LongBackDecision.Consume, down(HostMode.Preview, repeat = 1, flag = true, held = 600))
        assertEquals(LongBackDecision.FireReturn, seq.onPreviewTimeout(HostMode.Preview))
        assertEquals(LongBackDecision.Pass, seq.onPreviewTimeout(HostMode.Preview))
        assertEquals("no report after the return", LongBackDecision.Pass, seq.onReportTimeout())
        assertEquals(LongBackDecision.Consume, down(HostMode.Full, repeat = 30, flag = true, held = 3_100))
        assertEquals(LongBackDecision.Consume, seq.onUp(HostMode.Full, 3_300))
        assertEquals(LongBackDecision.Consume, down(HostMode.Full))
        assertEquals(LongBackDecision.Replay, seq.onUp(HostMode.Full, 80))
    }

    @Test
    fun `in preview a repeat past 2 seconds returns to full once`() {
        down(HostMode.Preview)
        assertEquals(LongBackDecision.FireReturn, down(HostMode.Preview, repeat = 5, flag = true, held = 2_000))
        assertEquals(LongBackDecision.Consume, down(HostMode.Preview, repeat = 6, flag = true, held = 2_100))
        assertEquals(LongBackDecision.Consume, seq.onUp(HostMode.Preview, 2_200))
    }

    @Test
    fun `the preview timeout is ignored outside the preview or after a release`() {
        down(HostMode.Full)
        assertEquals(LongBackDecision.Pass, seq.onPreviewTimeout(HostMode.Full))
        seq.onUp(HostMode.Full, 200)
        down(HostMode.Preview)
        seq.onUp(HostMode.Preview, 300)
        assertEquals(LongBackDecision.Pass, seq.onPreviewTimeout(HostMode.Preview))
    }

    @Test
    fun `holding to 3 seconds reports on screens without a player and the screen never sees the press`() {
        for (mode in listOf(HostMode.Idle, null)) {
            assertEquals(LongBackDecision.Consume, down(mode))
            assertEquals(LongBackDecision.Consume, down(mode, repeat = 1, flag = true, held = 600))
            assertEquals(LongBackDecision.FireReport, seq.onReportTimeout())
            assertEquals(LongBackDecision.Consume, down(mode, repeat = 20, flag = true, held = 3_200))
            assertEquals(LongBackDecision.Consume, seq.onUp(mode, 3_500))
        }
    }

    @Test
    fun `a hold released before 3 seconds on a screen without a player is one short back`() {
        down(null)
        assertEquals(LongBackDecision.Consume, down(null, repeat = 1, flag = true, held = 800))
        assertEquals(LongBackDecision.Replay, seq.onUp(null, 2_900))
    }

    @Test
    fun `a stale timer after the release does nothing`() {
        down(HostMode.Full)
        seq.onUp(HostMode.Full, 200)
        assertEquals(LongBackDecision.Pass, seq.onReportTimeout())
    }

    @Test
    fun `a cancelled press neither replays nor reports and its release is swallowed`() {
        down(null)
        seq.cancel()
        assertEquals("no report after a cancel", LongBackDecision.Pass, seq.onReportTimeout())
        assertEquals("repeats of it stay held back", LongBackDecision.Consume, down(null, repeat = 3, flag = true, held = 3_500))
        assertEquals(LongBackDecision.Consume, seq.onUp(null, 3_600))
        // The next press is normal.
        down(null)
        assertEquals(LongBackDecision.Replay, seq.onUp(null, 100))
    }

    @Test
    fun `a release with no press of ours passes`() {
        assertEquals(LongBackDecision.Pass, seq.onUp(null, 50))
    }

    @Test
    fun `replay and live both reveal the controls on play pause`() {
        assertEquals(PlayerControl.PlayPause, defaultControlFor(PlaybackMode.Replay))
        assertEquals(PlayerControl.PlayPause, defaultControlFor(PlaybackMode.Live))
        assertEquals(PlayerControl.PlayPause, defaultControlFor(PlaybackMode.Movie))
    }
}
