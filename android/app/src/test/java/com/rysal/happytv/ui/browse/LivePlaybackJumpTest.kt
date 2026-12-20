package com.rysal.happytv.ui.browse

import org.junit.Assert.assertEquals
import org.junit.Test

/** #138: only the Back out that follows a hold-return jumps the list to the playing channel. */
class LivePlaybackJumpTest {

    private fun playback() = LivePlayback(playingStreamIdProvider = { "7" }, onPlayChannel = {})

    @Test
    fun `a plain back out does not jump`() {
        val p = playback()
        p.requestRestore("7")
        assertEquals(false, p.restoreJump)
    }

    @Test
    fun `back out after a hold return jumps once`() {
        val p = playback()
        p.jumpToPlayingOnBack = true
        p.requestRestore("7")
        assertEquals(true, p.restoreJump)
        assertEquals("7", p.restoreStreamId)
        p.requestRestore("7")
        assertEquals(false, p.restoreJump)
    }

    @Test
    fun `a search or hold restore settles only when its own screen is done`() {
        var pick: String? = "7"
        val p = LivePlayback(playingStreamIdProvider = { "7" }, onPlayChannel = {}, searchPickProvider = { pick }, clearSearchPick = { pick = null })
        p.requestRestore("7")
        assertEquals(true, p.restoreFromSearch)
        assertEquals(true, p.restoreSettling)
        val first = p.restoreTick
        p.requestRestore("7") // a newer, plain restore: the pick was consumed
        assertEquals(false, p.restoreSettling)
        p.jumpToPlayingOnBack = true
        p.requestRestore("7")
        assertEquals(true, p.restoreSettling)
        p.restoreSettled(first) // the older restore finishing must not release the newer one
        assertEquals(true, p.restoreSettling)
        p.restoreSettled(p.restoreTick)
        assertEquals(false, p.restoreSettling)
    }
}
