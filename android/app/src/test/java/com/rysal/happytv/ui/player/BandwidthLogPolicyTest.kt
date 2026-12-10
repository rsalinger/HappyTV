package com.rysal.happytv.ui.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #280: when a bandwidth estimate earns a line in the event log. */
class BandwidthLogPolicyTest {

    private fun should(lastKbps: Long?, lastAt: Long?, kbps: Long, now: Long) =
        BandwidthLogPolicy.shouldLog(lastKbps, lastAt, kbps, now)

    @Test
    fun `the first estimate is logged`() = assertTrue(should(null, null, 4000, 0))

    @Test
    fun `a small change is not logged`() {
        assertFalse(should(4000, 0, 5000, 60_000))
        assertFalse(should(4000, 0, 2100, 60_000))
    }

    @Test
    fun `a change of 2x or more either way is logged`() {
        assertTrue(should(4000, 0, 8000, 60_000))
        assertTrue(should(4000, 0, 2000, 60_000))
        assertTrue(should(4000, 0, 0, 60_000))
    }

    @Test
    fun `a big change is held back inside the minimum gap`() = assertFalse(should(4000, 0, 20_000, 5_000))

    @Test
    fun `a steady estimate is logged after five minutes`() {
        assertFalse(should(4000, 0, 4000, 299_999))
        assertTrue(should(4000, 0, 4000, 300_000))
    }
}
