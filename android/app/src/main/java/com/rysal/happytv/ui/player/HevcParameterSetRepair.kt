@file:OptIn(androidx.media3.common.util.UnstableApi::class)
@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package com.rysal.happytv.ui.player

import android.content.Context
import android.os.Handler
import android.util.Log
import androidx.media3.container.NalUnitUtil
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import java.nio.ByteBuffer

/**
 * Repair for HEVC keyframes that repeat VPS/SPS/PPS units with the same ids (#285, found in #284).
 *
 * One 4K live stream sends two parameter-set groups in every keyframe: the first SPS signals
 * BT.2020 / HLG, the second has no colour description. Hardware decoders act on the second one and
 * the picture comes out with the wrong colour. Dropping the later unit of each (type, id) before
 * the sample reaches the decoder fixes it.
 *
 * Rule: inside one access unit (the parameter sets before the first slice of a picture), a VPS, SPS
 * or PPS whose type and id were already seen is dropped and the first is kept. Units with a
 * different id are kept. A byte-identical repeat is dropped too (same id, so the decoder gains
 * nothing from it). A unit whose id cannot be read is kept. After a slice NAL unit the bookkeeping
 * starts over, so a parameter set that opens a later access unit in the same sample is never
 * taken for a repeat.
 */
internal class HevcParameterSetFilter {
    private var scratch = ByteArray(INITIAL_SCRATCH)
    private val dropFrom = IntArray(MAX_DROPS)
    private val dropTo = IntArray(MAX_DROPS)

    /**
     * The gate the renderer uses: only unencrypted HEVC keyframes are rewritten; anything else
     * (H.264, other codecs, delta frames, encrypted samples) is returned untouched with 0.
     */
    fun repair(buffer: DecoderInputBuffer, hevc: Boolean): Int {
        if (!hevc || !buffer.isKeyFrame || buffer.isEncrypted) return 0
        val data = buffer.data ?: return 0
        return dropRepeatedParameterSets(data)
    }

    /**
     * Rewrites the HEVC Annex B sample in [data] (from its position to its limit) in place, without
     * the repeated parameter sets. Returns how many NAL units were dropped. When nothing is dropped
     * the buffer is not written to and its position and limit are unchanged. After a rewrite the
     * position is where it was and the limit is the new, shorter end.
     */
    fun dropRepeatedParameterSets(data: ByteBuffer): Int {
        val base = data.position()
        val size = data.limit() - base
        if (size < MIN_SAMPLE) return 0
        if (scratch.size < size) scratch = ByteArray(maxOf(size, scratch.size * 2))
        val b = scratch
        data.get(b, 0, size)
        data.position(base)

        var vpsSeen = 0
        var spsSeen = 0
        var ppsSeen = 0L
        var spsCount = 0
        var firstSpsHeader = -1
        var firstSpsEnd = -1
        var drops = 0

        // `unitStart` is the first byte of the current unit's start code, `unitHeader` its NAL header.
        var unitStart = -1
        var unitHeader = -1
        var i = 0
        while (true) {
            // Find the next 00 00 01, or give up at the end of the sample.
            var next = -1
            while (i + 2 < size) {
                if ((b[i + 2].toInt() and 0xff) > 1) {
                    i += 3
                } else if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) {
                    next = i
                    break
                } else {
                    i++
                }
            }
            // A four-byte start code has one more zero in front.
            val nextStart = when {
                next < 0 -> size
                next > 0 && b[next - 1].toInt() == 0 && next - 1 > unitHeader -> next - 1
                else -> next
            }
            if (unitStart >= 0) {
                val type = (b[unitHeader].toInt() shr 1) and 0x3f
                if (type < 32) {
                    vpsSeen = 0
                    spsSeen = 0
                    ppsSeen = 0L
                    spsCount = 0
                    firstSpsHeader = -1
                } else if (type == VPS || type == SPS || type == PPS) {
                    var repeat = false
                    when (type) {
                        VPS -> {
                            val id = if (unitHeader + 2 < nextStart) (b[unitHeader + 2].toInt() and 0xff) shr 4 else -1
                            if (id >= 0) {
                                repeat = (vpsSeen shr id) and 1 == 1
                                vpsSeen = vpsSeen or (1 shl id)
                            }
                        }
                        PPS -> {
                            val id = readPpsId(b, unitHeader + 2, nextStart)
                            if (id >= 0) {
                                repeat = (ppsSeen shr id) and 1L == 1L
                                ppsSeen = ppsSeen or (1L shl id)
                            }
                        }
                        else -> {
                            // SPS ids need real parsing, so only start once a second SPS shows up.
                            spsCount++
                            if (spsCount == 1) {
                                firstSpsHeader = unitHeader
                                firstSpsEnd = nextStart
                            } else {
                                if (spsCount == 2) {
                                    val first = spsId(b, firstSpsHeader, firstSpsEnd)
                                    if (first >= 0) spsSeen = spsSeen or (1 shl first)
                                }
                                val id = spsId(b, unitHeader, nextStart)
                                if (id >= 0) {
                                    repeat = (spsSeen shr id) and 1 == 1
                                    spsSeen = spsSeen or (1 shl id)
                                }
                            }
                        }
                    }
                    if (repeat && drops < MAX_DROPS) {
                        dropFrom[drops] = unitStart
                        dropTo[drops] = nextStart
                        drops++
                    }
                }
            }
            if (next < 0) break
            unitStart = nextStart
            unitHeader = next + 3
            if (unitHeader >= size) break
            i = unitHeader + 1
        }
        if (drops == 0) return 0

        // Compact inside the scratch copy, then write back from the first dropped byte onward.
        var out = dropFrom[0]
        for (d in 0 until drops) {
            val keepFrom = dropTo[d]
            val keepTo = if (d + 1 < drops) dropFrom[d + 1] else size
            if (keepTo > keepFrom) {
                System.arraycopy(b, keepFrom, b, out, keepTo - keepFrom)
                out += keepTo - keepFrom
            }
        }
        data.position(base + dropFrom[0])
        data.put(b, dropFrom[0], out - dropFrom[0])
        data.limit(base + out)
        data.position(base)
        return drops
    }

    /** The SPS id, parsed by Media3 (it skips emulation prevention bytes); -1 when unreadable. */
    private fun spsId(b: ByteArray, header: Int, end: Int): Int = try {
        NalUnitUtil.parseH265SpsNalUnit(b, header, end).seqParameterSetId
    } catch (e: RuntimeException) {
        -1
    }

    /** First ue(v) of the PPS payload (at most 63, so at most 11 bits); -1 when unreadable. */
    private fun readPpsId(b: ByteArray, from: Int, end: Int): Int {
        if (from + 1 >= end) return -1
        val bits = ((b[from].toInt() and 0xff) shl 8) or (b[from + 1].toInt() and 0xff)
        val zeros = Integer.numberOfLeadingZeros(bits) - 16
        if (zeros > 6) return -1
        val value = (bits ushr (16 - (2 * zeros + 1))) - 1
        return if (value in 0..63) value else -1
    }

    private companion object {
        const val VPS = 32
        const val SPS = 33
        const val PPS = 34
        const val MIN_SAMPLE = 8
        const val INITIAL_SCRATCH = 256 * 1024
        const val MAX_DROPS = 32
    }
}

/**
 * Stock [DefaultRenderersFactory] except that the plain MediaCodec video renderer is replaced by
 * [HevcRepairVideoRenderer]. It matches the renderer by class, so R8 renaming does not matter.
 */
internal class HevcRepairRenderersFactory(context: Context) : DefaultRenderersFactory(context) {
    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>,
    ) {
        val built = ArrayList<Renderer>()
        super.buildVideoRenderers(
            context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
            eventHandler, eventListener, allowedVideoJoiningTimeMs, built,
        )
        for (r in built) {
            if (r.javaClass == MediaCodecVideoRenderer::class.java) {
                out.add(
                    HevcRepairVideoRenderer(
                        context, codecAdapterFactory, mediaCodecSelector, allowedVideoJoiningTimeMs,
                        enableDecoderFallback, eventHandler, eventListener,
                    ),
                )
            } else {
                out.add(r)
            }
        }
    }
}

internal class HevcRepairVideoRenderer(
    context: Context,
    codecAdapterFactory: MediaCodecAdapter.Factory,
    mediaCodecSelector: MediaCodecSelector,
    allowedJoiningTimeMs: Long,
    enableDecoderFallback: Boolean,
    eventHandler: Handler,
    eventListener: VideoRendererEventListener,
) : MediaCodecVideoRenderer(
    context, codecAdapterFactory, mediaCodecSelector, allowedJoiningTimeMs,
    enableDecoderFallback, eventHandler, eventListener, MAX_DROPPED_FRAMES_TO_NOTIFY,
) {
    private val filter = HevcParameterSetFilter()
    private var hevc = false
    private var logged = false

    override fun onEnabled(joining: Boolean, mayRenderStartOfStream: Boolean) {
        logged = false
        super.onEnabled(joining, mayRenderStartOfStream)
    }

    override fun onInputFormatChanged(formatHolder: FormatHolder): DecoderReuseEvaluation? {
        hevc = formatHolder.format?.sampleMimeType == "video/hevc"
        return super.onInputFormatChanged(formatHolder)
    }

    override fun onQueueInputBuffer(buffer: DecoderInputBuffer) {
        try {
            val n = filter.repair(buffer, hevc)
            if (n > 0 && !logged) {
                logged = true
                Log.i(TAG, "dropped $n repeated parameter sets in the first affected keyframe")
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "repair skipped: ${e.javaClass.simpleName}")
        }
        super.onQueueInputBuffer(buffer)
    }

    private companion object {
        const val TAG = "HevcRepair"
        const val MAX_DROPPED_FRAMES_TO_NOTIFY = 50
    }
}
