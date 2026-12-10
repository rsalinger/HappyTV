package com.rysal.happytv.ui.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #272: video the device cannot decode ends on the unsupported-format card. The decision is the
 * pure [TrackSupport] and the classifier's 4003 rule; the Media3 mapping is checked on real
 * [Tracks] values.
 */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class PlayerTrackSupportTest {

    private fun v(fit: TrackFit, selected: Boolean = false) = VideoTrackFit(fit, selected)

    // ---- No playable video (case 1)

    @Test
    fun `one video track that nothing can decode is no playable video`() {
        assertTrue(TrackSupport(listOf(v(TrackFit.Unsupported))).noPlayableVideo)
    }

    @Test
    fun `no video tracks at all is not an unsupported stream, radio keeps playing`() {
        assertFalse(TrackSupport(emptyList()).noPlayableVideo)
        assertFalse(TrackSupport.Unknown.noPlayableVideo)
    }

    @Test
    fun `a supported video track is playable`() {
        assertFalse(TrackSupport(listOf(v(TrackFit.Supported, selected = true))).noPlayableVideo)
    }

    @Test
    fun `a video track that exceeds capabilities is not blocked up front`() {
        assertFalse(TrackSupport(listOf(v(TrackFit.ExceedsCapabilities, selected = true))).noPlayableVideo)
    }

    @Test
    fun `several video tracks with one supported keep playing`() {
        val support = TrackSupport(
            listOf(v(TrackFit.Unsupported), v(TrackFit.Supported, selected = true), v(TrackFit.Unsupported)),
        )
        assertFalse(support.noPlayableVideo)
    }

    @Test
    fun `several video tracks and none playable are no playable video`() {
        assertTrue(TrackSupport(listOf(v(TrackFit.Unsupported), v(TrackFit.Unsupported))).noPlayableVideo)
    }

    // ---- Exceeds capabilities (case 2)

    @Test
    fun `a selected track that exceeds capabilities is flagged`() {
        assertTrue(TrackSupport(listOf(v(TrackFit.ExceedsCapabilities, selected = true))).selectedVideoExceedsCapabilities)
    }

    @Test
    fun `an unselected exceeding variant does not flag the stream`() {
        val support = TrackSupport(
            listOf(v(TrackFit.Supported, selected = true), v(TrackFit.ExceedsCapabilities, selected = false)),
        )
        assertFalse(support.selectedVideoExceedsCapabilities)
    }

    @Test
    fun `a fully supported track is not flagged`() {
        assertFalse(TrackSupport(listOf(v(TrackFit.Supported, selected = true))).selectedVideoExceedsCapabilities)
    }

    @Test
    fun `decoding failed on a video track that exceeds capabilities is the unsupported format`() {
        assertEquals(
            PlayerErrorClassifier.PlayerFailure.UnsupportedFormat,
            PlayerErrorClassifier.classify(
                PlaybackException.ERROR_CODE_DECODING_FAILED,
                null,
                videoExceedsCapabilities = true,
            ),
        )
    }

    @Test
    fun `decoding failed on a fully supported track keeps the retry path`() {
        assertEquals(
            PlayerErrorClassifier.PlayerFailure.StreamUnavailable,
            PlayerErrorClassifier.classify(PlaybackException.ERROR_CODE_DECODING_FAILED, null, videoExceedsCapabilities = false),
        )
    }

    @Test
    fun `a network error on a track that exceeds capabilities is still a stream failure`() {
        assertEquals(
            PlayerErrorClassifier.PlayerFailure.StreamUnavailable,
            PlayerErrorClassifier.classify(
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                null,
                videoExceedsCapabilities = true,
            ),
        )
    }

    // ---- The type check (case 3)

    @Test
    fun `a decoder initialization exception is found by type deep in the cause chain`() {
        val init = MediaCodecRenderer.DecoderInitializationException(
            Format.Builder().setSampleMimeType("video/hevc").build(),
            IllegalStateException("no decoder"),
            false,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        )
        val wrapped = RuntimeException("outer", IllegalStateException("middle", init))
        assertEquals(
            PlayerErrorClassifier.PlayerFailure.UnsupportedFormat,
            PlayerErrorClassifier.classify(PlaybackException.ERROR_CODE_UNSPECIFIED, wrapped),
        )
    }

    // ---- The Media3 mapping

    private fun group(type: Int, support: Int, selected: Boolean, mime: String): Tracks.Group {
        val format = Format.Builder().setSampleMimeType(mime).build()
        return Tracks.Group(TrackGroup(format), false, intArrayOf(support), booleanArrayOf(selected))
            .also { assertEquals(type, it.type) }
    }

    @Test
    fun `media3 support flags map to fits and selection, audio is left out`() {
        val tracks = Tracks(
            listOf(
                group(C.TRACK_TYPE_VIDEO, C.FORMAT_UNSUPPORTED_SUBTYPE, false, "video/mpeg2"),
                group(C.TRACK_TYPE_VIDEO, C.FORMAT_EXCEEDS_CAPABILITIES, true, "video/hevc"),
                group(C.TRACK_TYPE_VIDEO, C.FORMAT_HANDLED, false, "video/avc"),
                group(C.TRACK_TYPE_AUDIO, C.FORMAT_UNSUPPORTED_SUBTYPE, false, "audio/true-hd"),
            ),
        )
        assertEquals(
            TrackSupport(
                listOf(
                    VideoTrackFit(TrackFit.Unsupported, false),
                    VideoTrackFit(TrackFit.ExceedsCapabilities, true),
                    VideoTrackFit(TrackFit.Supported, false),
                ),
            ),
            tracks.toTrackSupport(),
        )
    }

    @Test
    fun `an mpeg2 video with working audio is no playable video, unsupported audio alone is not`() {
        val skippedVideo = Tracks(
            listOf(
                group(C.TRACK_TYPE_VIDEO, C.FORMAT_UNSUPPORTED_SUBTYPE, false, "video/mpeg2"),
                group(C.TRACK_TYPE_AUDIO, C.FORMAT_HANDLED, true, "audio/mp4a-latm"),
            ),
        )
        assertTrue(skippedVideo.toTrackSupport().noPlayableVideo)

        val skippedAudio = Tracks(
            listOf(
                group(C.TRACK_TYPE_VIDEO, C.FORMAT_HANDLED, true, "video/avc"),
                group(C.TRACK_TYPE_AUDIO, C.FORMAT_UNSUPPORTED_SUBTYPE, false, "audio/true-hd"),
            ),
        )
        assertFalse(skippedAudio.toTrackSupport().noPlayableVideo)

        val radio = Tracks(listOf(group(C.TRACK_TYPE_AUDIO, C.FORMAT_HANDLED, true, "audio/mp4a-latm")))
        assertFalse(radio.toTrackSupport().noPlayableVideo)
        assertFalse(Tracks.EMPTY.toTrackSupport().noPlayableVideo)
    }
}
