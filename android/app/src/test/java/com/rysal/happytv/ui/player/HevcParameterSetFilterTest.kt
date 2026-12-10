package com.rysal.happytv.ui.player

import androidx.media3.common.C
import androidx.media3.decoder.DecoderInputBuffer
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** Synthetic Annex B samples for [HevcParameterSetFilter] (#285). */
@androidx.media3.common.util.UnstableApi
class HevcParameterSetFilterTest {
    private val filter = HevcParameterSetFilter()

    // ---- builders -------------------------------------------------------------------------------

    private class Bits {
        val out = ByteArrayOutputStream()
        private var cur = 0
        private var n = 0
        fun bit(v: Int) {
            cur = (cur shl 1) or (v and 1)
            if (++n == 8) { out.write(cur); cur = 0; n = 0 }
        }
        fun u(width: Int, v: Int) { for (k in width - 1 downTo 0) bit(v shr k) }
        fun ue(v: Int) {
            val x = v + 1
            val len = 32 - Integer.numberOfLeadingZeros(x)
            u(len - 1, 0)
            u(len, x)
        }
        fun finish(): ByteArray { bit(1); while (n != 0) bit(0); return out.toByteArray() }
    }

    private fun escape(payload: ByteArray): ByteArray {
        val o = ByteArrayOutputStream()
        var zeros = 0
        for (x in payload) {
            if (zeros >= 2 && (x.toInt() and 0xff) <= 3) { o.write(3); zeros = 0 }
            o.write(x.toInt())
            zeros = if (x.toInt() == 0) zeros + 1 else 0
        }
        return o.toByteArray()
    }

    private fun header(type: Int) = byteArrayOf(((type shl 1) and 0x7e).toByte(), 1)

    private fun nal(type: Int, payload: ByteArray, fourByte: Boolean = false): ByteArray {
        val o = ByteArrayOutputStream()
        if (fourByte) o.write(0)
        o.write(byteArrayOf(0, 0, 1))
        o.write(header(type))
        o.write(payload)
        return o.toByteArray()
    }

    private fun vps(id: Int, fourByte: Boolean = false, filler: Int = 0x11) =
        nal(32, byteArrayOf(((id shl 4) or 0x0f).toByte(), filler.toByte(), 0x22), fourByte)

    private fun pps(id: Int, fourByte: Boolean = false, filler: Int = 0x33): ByteArray {
        val b = Bits()
        b.ue(id); b.ue(0); b.u(8, filler)
        return nal(34, b.finish(), fourByte)
    }

    /** A parseable SPS; [coloured] flips one late bit so two SPS with one id differ in content. */
    private fun sps(id: Int, fourByte: Boolean = false, coloured: Boolean = true): ByteArray {
        val b = Bits()
        b.u(4, 0); b.u(3, 0); b.u(1, 1)
        // profile_tier_level: Main 10, level 5.1, with zero runs that need emulation prevention.
        b.u(2, 0); b.u(1, 0); b.u(5, 2)
        b.u(32, 0x20000000)
        b.u(4, 0x9)
        b.u(32, 0); b.u(11, 0); b.u(1, 0)
        b.u(8, 153)
        b.ue(id)
        b.ue(1); b.ue(3840); b.ue(2160); b.bit(0)
        b.ue(2); b.ue(2); b.ue(4); b.bit(1); b.ue(1); b.ue(0); b.ue(0)
        b.ue(0); b.ue(3); b.ue(0); b.ue(3); b.ue(1); b.ue(1)
        b.bit(0); b.bit(1); b.bit(1); b.bit(0)
        b.ue(0); b.bit(0); b.bit(1)
        b.bit(if (coloured) 1 else 0) // strong_intra_smoothing: differs between the two sets
        b.bit(0) // no VUI
        val payload = escape(b.finish())
        return nal(33, payload, fourByte)
    }

    private fun idr(size: Int = 200, fourByte: Boolean = false) =
        nal(19, ByteArray(size) { (it % 200 + 4).toByte() }, fourByte)

    private fun trail() = nal(1, ByteArray(80) { 0x55 })

    private fun join(vararg parts: ByteArray): ByteArray {
        val o = ByteArrayOutputStream()
        parts.forEach { o.write(it) }
        return o.toByteArray()
    }

    private fun run(sample: ByteArray, pad: Int = 0): Pair<Int, ByteArray> {
        val buf = ByteBuffer.allocateDirect(sample.size + pad)
        buf.put(sample).flip()
        val n = filter.dropRepeatedParameterSets(buf)
        val got = ByteArray(buf.remaining())
        buf.duplicate().get(got)
        return n to got
    }

    // ---- tests ----------------------------------------------------------------------------------

    @Test fun `repeated vps sps pps are dropped and the first group is kept`() {
        val first = join(vps(0), sps(0, coloured = true), pps(0))
        val second = join(vps(0), sps(0, coloured = false), pps(0, filler = 0x44))
        val (n, got) = run(join(first, second, idr()))
        assertEquals(3, n)
        assertArrayEquals(join(first, idr()), got)
    }

    @Test fun `four byte start codes are handled`() {
        val first = join(vps(0, true), sps(0, true), pps(0, true))
        val second = join(vps(0, true), sps(0, true, coloured = false), pps(0, true))
        val (n, got) = run(join(first, second, idr(fourByte = true)))
        assertEquals(3, n)
        assertArrayEquals(join(first, idr(fourByte = true)), got)
    }

    @Test fun `mixed three and four byte start codes`() {
        val first = join(vps(0), sps(0, true), pps(0))
        val second = join(vps(0, true), sps(0, coloured = false), pps(0, true))
        val (n, got) = run(join(first, second, idr()))
        assertEquals(3, n)
        assertArrayEquals(join(first, idr()), got)
    }

    @Test fun `a sample without repeats is untouched and not rewritten`() {
        val sample = join(vps(0), sps(0), pps(0), idr())
        val buf = ByteBuffer.allocateDirect(sample.size)
        buf.put(sample).flip()
        assertEquals(0, filter.dropRepeatedParameterSets(buf))
        assertEquals(0, buf.position())
        assertEquals(sample.size, buf.limit())
        val got = ByteArray(sample.size)
        buf.get(got)
        assertArrayEquals(sample, got)
    }

    @Test fun `parameter sets with different ids are all kept`() {
        val sample = join(vps(0), vps(1), sps(0), sps(1), sps(2), pps(0), pps(1), pps(5), pps(40), idr())
        val (n, got) = run(sample)
        assertEquals(0, n)
        assertArrayEquals(sample, got)
    }

    @Test fun `only the repeat is dropped when ids are mixed`() {
        val sample = join(vps(0), sps(0), sps(1), pps(0), pps(1), sps(1, coloured = false), pps(0), idr())
        val expected = join(vps(0), sps(0), sps(1), pps(0), pps(1), idr())
        val (n, got) = run(sample)
        assertEquals(2, n)
        assertArrayEquals(expected, got)
    }

    @Test fun `a parameter set after a slice starts a new access unit and is kept`() {
        val sample = join(vps(0), sps(0), pps(0), idr(), vps(0), sps(0), pps(0), trail())
        val (n, got) = run(sample)
        assertEquals(0, n)
        assertArrayEquals(sample, got)
    }

    @Test fun `an unreadable sps is kept`() {
        val broken = nal(33, byteArrayOf(1, 2, 3))
        val sample = join(vps(0), sps(0), broken, broken, pps(0), idr())
        val (n, got) = run(sample)
        assertEquals(0, n)
        assertArrayEquals(sample, got)
    }

    @Test fun `position and limit are right after a rewrite with a non zero start`() {
        val first = join(vps(0), sps(0), pps(0))
        val second = join(vps(0), sps(0, coloured = false), pps(0))
        val sample = join(first, second, idr())
        val buf = ByteBuffer.allocateDirect(sample.size + 16)
        buf.put(ByteArray(5) { 9 })
        buf.put(sample).flip()
        buf.position(5)
        assertEquals(3, filter.dropRepeatedParameterSets(buf))
        assertEquals(5, buf.position())
        assertEquals(5 + first.size + idr().size, buf.limit())
        val got = ByteArray(buf.remaining())
        buf.get(got)
        assertArrayEquals(join(first, idr()), got)
    }

    @Test fun `works on a heap buffer and keeps the bytes in front of the first start code`() {
        val first = join(vps(0), sps(0), pps(0))
        val second = join(vps(0), sps(0), pps(0))
        val sample = join(byteArrayOf(7, 7), first, second, idr())
        val buf = ByteBuffer.wrap(sample.copyOf())
        assertEquals(3, filter.dropRepeatedParameterSets(buf))
        val got = ByteArray(buf.remaining())
        buf.get(got)
        assertArrayEquals(join(byteArrayOf(7, 7), first, idr()), got)
    }

    @Test fun `tiny or startcode free samples pass through`() {
        assertEquals(0, run(byteArrayOf(1, 2, 3)).first)
        val junk = ByteArray(300) { 0x42 }
        assertEquals(0, run(junk).first)
    }

    @Test fun `filter can be reused for several samples of different sizes`() {
        val a = join(vps(0), sps(0), pps(0), vps(0), sps(0), pps(0), idr(5000))
        val b = join(vps(0), sps(0), pps(0), idr(100))
        assertEquals(3, run(a).first)
        assertEquals(0, run(b).first)
        assertEquals(3, run(a).first)
    }

    // ---- the gate -------------------------------------------------------------------------------

    private fun inputBuffer(sample: ByteArray, flags: Int): DecoderInputBuffer {
        val b = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)
        b.ensureSpaceForWrite(sample.size)
        b.data!!.put(sample)
        b.flip()
        b.setFlags(flags)
        return b
    }

    private val repeated: ByteArray
        get() = join(vps(0), sps(0), pps(0), vps(0), sps(0, coloured = false), pps(0), idr())

    @Test fun `hevc keyframe is repaired through the gate`() {
        val b = inputBuffer(repeated, C.BUFFER_FLAG_KEY_FRAME)
        assertEquals(3, filter.repair(b, hevc = true))
        assertEquals(join(vps(0), sps(0), pps(0), idr()).size, b.data!!.limit())
    }

    @Test fun `non keyframe is untouched`() {
        val b = inputBuffer(repeated, 0)
        assertEquals(0, filter.repair(b, hevc = true))
        assertEquals(repeated.size, b.data!!.limit())
    }

    @Test fun `non hevc sample is untouched`() {
        val b = inputBuffer(repeated, C.BUFFER_FLAG_KEY_FRAME)
        assertEquals(0, filter.repair(b, hevc = false))
        assertEquals(repeated.size, b.data!!.limit())
    }

    @Test fun `encrypted keyframe is untouched`() {
        val b = inputBuffer(repeated, C.BUFFER_FLAG_KEY_FRAME or C.BUFFER_FLAG_ENCRYPTED)
        assertEquals(0, filter.repair(b, hevc = true))
        assertEquals(repeated.size, b.data!!.limit())
    }
}
