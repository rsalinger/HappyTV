@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.rysal.happytv.ui.player

import android.app.Application
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rysal.happytv.crash.ReportRedactor
import java.io.IOException
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** #267: what the player's Media3 callbacks put in the playback event log. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class PlayerEventLoggerTest {

    private val lines = mutableListOf<String>()
    private var now = 1_000_000L
    private var liveOffset: Long? = null

    private fun logger() = PlayerEventLogger(
        emit = { lines += it },
        clock = { now },
        liveOffsetMillis = { liveOffset },
    )

    @Test
    fun `a stall is logged with its start, end and length, and the live edge offset when known`() {
        val l = logger()
        l.playbackState(Player.STATE_BUFFERING) // the first load: not a stall
        l.playbackState(Player.STATE_READY)
        assertFalse(lines.any { it.startsWith("stall") })

        liveOffset = 8_000L
        now += 60_000
        l.playbackState(Player.STATE_BUFFERING)
        now += 4_200
        liveOffset = 12_000L
        l.playbackState(Player.STATE_READY)

        assertTrue(lines.contains("stall start liveOffset=8000ms"))
        assertTrue(lines.contains("stall end after 4200ms liveOffset=12000ms"))
    }

    @Test
    fun `a stall without a live offset says nothing about the edge`() {
        val l = logger()
        l.playbackState(Player.STATE_READY)
        l.playbackState(Player.STATE_BUFFERING)
        assertTrue(lines.contains("stall start"))
    }

    @Test
    fun `a stall cut short by an error or by idle is closed`() {
        val l = logger()
        l.playbackState(Player.STATE_READY)
        l.playbackState(Player.STATE_BUFFERING)
        now += 1_500
        l.playerError(PlaybackException("boom", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
        assertTrue(lines.any { it == "stall end after 1500ms (error)" })
    }

    @Test
    fun `buffering after a seek is not called a stall`() {
        val l = logger()
        l.playbackState(Player.STATE_READY)
        l.onPositionDiscontinuity(
            eventTime(),
            Player.PositionInfo(null, 0, null, null, 0, 0, 0, C.INDEX_UNSET, C.INDEX_UNSET),
            Player.PositionInfo(null, 0, null, null, 0, 5_000, 5_000, C.INDEX_UNSET, C.INDEX_UNSET),
            Player.DISCONTINUITY_REASON_SEEK,
        )
        l.playbackState(Player.STATE_BUFFERING)
        l.playbackState(Player.STATE_READY)
        assertTrue(lines.contains("seek buffering started"))
        assertFalse(lines.any { it.startsWith("stall") })
    }

    @Test
    fun `state changes and play when ready changes with their reason are logged`() {
        val l = logger()
        l.playbackState(Player.STATE_IDLE)
        l.playbackState(Player.STATE_BUFFERING)
        l.playWhenReady(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
        l.playWhenReady(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        l.playbackState(Player.STATE_ENDED)
        assertEquals(
            listOf(
                "state IDLE",
                "state BUFFERING",
                "playWhenReady=false reason=audio_focus_loss",
                "playWhenReady=true reason=user",
                "state ENDED",
            ),
            lines,
        )
    }

    @Test
    fun `a player error carries its code and name, the cause classes and the http status, not an address`() {
        val http = HttpDataSource.InvalidResponseCodeException(
            503, "Service Unavailable", null, emptyMap(), DataSpec(Uri.parse("http://x.example.test/live/u/p/1.m3u8")), ByteArray(0),
        )
        val error = PlaybackException("Source error", http, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
        logger().playerError(error)

        val line = lines.single()
        assertTrue(line, line.startsWith("player error code=2004 ERROR_CODE_IO_BAD_HTTP_STATUS "))
        assertTrue(line, line.contains("cause=InvalidResponseCodeException "))
        assertTrue(line, line.contains("http=503"))
        assertFalse(line, line.contains("x.example.test"))
    }

    @Test
    fun `an error with a socket timeout cause says so and has no http status`() {
        val error = PlaybackException("Source error", SocketTimeoutException("timed out"), PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
        logger().playerError(error)
        val line = lines.single()
        assertTrue(line, line.contains("cause=SocketTimeoutException"))
        assertTrue(line, line.contains("http=none"))
    }

    @Test
    fun `a url with credentials in an error message is redacted once it goes through the event log`() {
        val error = PlaybackException(
            "Unable to connect to http://prov.example.test:8080/live/alice77/hunter2pass/1234.m3u8?token=zzz9",
            null,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        )
        logger().playerError(error)
        val stored = ReportRedactor.redact(lines.single(), listOf("alice77", "hunter2pass"), "prov.example.test")
        assertFalse(stored.contains("alice77"))
        assertFalse(stored.contains("hunter2pass"))
        assertFalse(stored.contains("prov.example.test"))
        assertFalse(stored.contains("zzz9"))
        assertTrue(stored.contains("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED"))
    }

    @Test
    fun `load errors say manifest or segment, the status and the exception, never the address`() {
        val l = logger()
        l.loadError(C.DATA_TYPE_MANIFEST, IOException("x"), wasCanceled = false)
        l.loadError(
            C.DATA_TYPE_MEDIA,
            HttpDataSource.InvalidResponseCodeException(404, null, null, emptyMap(), DataSpec(Uri.parse("http://x.example.test/a.ts")), ByteArray(0)),
            wasCanceled = true,
        )
        assertEquals(
            listOf(
                "load error manifest http=none ex=IOException canceled=false",
                "load error segment http=404 ex=InvalidResponseCodeException canceled=true",
            ),
            lines,
        )
    }

    @Test
    fun `load errors and the cause chain print stable names for renamed classes`() {
        // Stand-ins for what R8 does to Media3 and app classes: one-letter names.
        class t(message: String) : java.net.SocketTimeoutException(message)
        class v : IOException("x")
        val l = logger()
        l.loadError(C.DATA_TYPE_MANIFEST, t("x"), wasCanceled = false)
        l.loadError(C.DATA_TYPE_MEDIA, v(), wasCanceled = false)
        l.playerError(PlaybackException("e", v(), PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
        assertEquals("load error manifest http=none ex=SocketTimeoutException canceled=false", lines[0])
        assertEquals("load error segment http=none ex=IOException canceled=false", lines[1])
        assertTrue(lines[2], lines[2].contains("cause=IOException "))
        assertFalse(lines.joinToString(), lines.any { it.contains("ex=t ") || it.contains("ex=v ") || it.contains("cause=v ") })
    }

    @Test
    fun `a steady estimate is not logged again until five minutes pass, a 2x change is`() {
        val l = logger()
        l.bandwidth(4_000_000L)
        now += 60_000
        l.bandwidth(5_000_000L) // 1.25x: skipped
        now += 60_000
        l.bandwidth(1_900_000L) // 2.1x lower: logged
        now += 240_000
        l.bandwidth(2_000_000L) // quiet for 4 minutes: skipped
        now += 61_000
        l.bandwidth(2_000_000L) // 5 minutes since the last line: logged
        assertEquals(
            listOf("bandwidth estimate kbps=4000", "bandwidth estimate kbps=1900", "bandwidth estimate kbps=2000"),
            lines,
        )
    }

    @Test
    fun `an app level retry is logged with its outcome`() {
        val l = logger()
        l.playbackState(Player.STATE_READY)
        l.playerError(PlaybackException("x", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
        l.retryAttempt(1)
        l.playbackState(Player.STATE_BUFFERING)
        l.playbackState(Player.STATE_READY)
        assertTrue(lines.contains("retry attempt n=1"))
        assertTrue(lines.contains("retry outcome=recovered"))

        lines.clear()
        l.playerError(PlaybackException("x", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
        l.retryAttempt(2)
        l.playerError(PlaybackException("x", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
        assertTrue(lines.contains("retry attempt n=2"))
        assertTrue(lines.contains("retry outcome=failed"))
        assertFalse(lines.contains("retry outcome=recovered"))
    }

    @Test
    fun `a steady bandwidth estimate is logged once and dropped frames are rate limited`() {
        val l = logger()
        for (i in 1..20) {
            l.bandwidth(4_000_000L + i)
            l.droppedFrames(3)
            now += 1_000
        }
        // 20 seconds: a steady estimate is logged once (#280), dropped frames summed over 5 s windows.
        assertEquals(1, lines.count { it.startsWith("bandwidth estimate") })
        assertEquals(3, lines.count { it.startsWith("dropped frames") })
        assertEquals("dropped frames n=18 in 5000ms", lines.first { it.startsWith("dropped frames") })
        assertTrue(lines.first { it.startsWith("bandwidth") } == "bandwidth estimate kbps=4000")
        assertEquals(0, lines.count { it.startsWith("dropped frames n=0") })
    }

    // ---- #271: what was in the stream.

    private fun group(type: Int, format: androidx.media3.common.Format, support: Int = C.FORMAT_HANDLED, selected: Boolean) =
        androidx.media3.common.Tracks.Group(
            androidx.media3.common.TrackGroup(format),
            false,
            intArrayOf(support),
            booleanArrayOf(selected),
        ).also { assertEquals(type, it.type) }

    private fun video(w: Int, h: Int, mime: String = "video/avc", codecs: String = "avc1.64001f", fps: Float = 25f) =
        androidx.media3.common.Format.Builder().setSampleMimeType(mime).setCodecs(codecs).setWidth(w).setHeight(h).setFrameRate(fps).build()

    private fun audio(channels: Int, mime: String = "audio/mp4a-latm", codecs: String = "mp4a.40.2", lang: String? = "en") =
        androidx.media3.common.Format.Builder().setSampleMimeType(mime).setCodecs(codecs).setChannelCount(channels).setSampleRate(48_000).setLanguage(lang).build()

    @Test
    fun `tracks changed logs each track with type, mime, codecs, shape, support and selection`() {
        val l = logger()
        l.tracksChanged(
            androidx.media3.common.Tracks(
                listOf(
                    group(C.TRACK_TYPE_VIDEO, video(1280, 720), selected = true),
                    group(C.TRACK_TYPE_VIDEO, video(3840, 2160, "video/hevc", "hvc1.2.4.L153.B0", 50f), support = C.FORMAT_EXCEEDS_CAPABILITIES, selected = false),
                    group(C.TRACK_TYPE_AUDIO, audio(6, "audio/ac3", "ac-3"), selected = true),
                ),
            ),
        )
        assertEquals(
            listOf(
                "track video g=0 t=0 mime=video/avc codecs=avc1.64001f size=1280x720 fps=25 supported=yes selected=true",
                "track video g=1 t=0 mime=video/hevc codecs=hvc1.2.4.L153.B0 size=3840x2160 fps=50 supported=exceeds_capabilities selected=false",
                "track audio g=2 t=0 mime=audio/ac3 codecs=ac-3 channels=6 rate=48000 lang=en supported=yes selected=true",
            ),
            lines,
        )
        lines.forEach { assertEquals(it, ReportRedactor.redact(it)) }
    }

    @Test
    fun `a long variant list is capped and says how many were left out`() {
        val l = logger()
        val groups = (1..20).map { group(C.TRACK_TYPE_VIDEO, video(100 + it, 100 + it), selected = it == 1) }
        l.tracksChanged(androidx.media3.common.Tracks(groups))
        assertEquals(PlayerEventLogger.MAX_TRACK_LINES, lines.count { it.startsWith("track ") })
        assertEquals("tracks 8 more not listed", lines.last())
    }

    @Test
    fun `an empty track list is logged as none`() {
        logger().tracksChanged(androidx.media3.common.Tracks.EMPTY)
        assertEquals(listOf("tracks none"), lines)
    }

    @Test
    fun `ready with a video track in the stream and none selected says so, and the same for audio`() {
        val l = logger()
        l.playbackState(Player.STATE_BUFFERING)
        l.tracksChanged(
            androidx.media3.common.Tracks(
                listOf(
                    group(C.TRACK_TYPE_VIDEO, video(3840, 2160, "video/hevc", "hvc1.2.4.L153.B0"), support = C.FORMAT_EXCEEDS_CAPABILITIES, selected = false),
                    group(C.TRACK_TYPE_AUDIO, audio(2), selected = false),
                ),
            ),
        )
        assertFalse(lines.any { it.startsWith("READY with") }) // not READY yet
        l.playbackState(Player.STATE_READY)
        assertTrue(lines.contains("READY with a video track in the stream but none selected"))
        assertTrue(lines.contains("READY with an audio track in the stream but none selected"))
    }

    @Test
    fun `ready with every kind selected, or a kind the stream lacks, adds no warning`() {
        val l = logger()
        l.playbackState(Player.STATE_READY)
        l.tracksChanged(androidx.media3.common.Tracks(listOf(group(C.TRACK_TYPE_AUDIO, audio(2), selected = true))))
        l.playbackState(Player.STATE_BUFFERING)
        l.playbackState(Player.STATE_READY)
        assertFalse(lines.any { it.startsWith("READY with") })
    }

    @Test
    fun `tracks arriving after ready are checked at once`() {
        val l = logger()
        l.playbackState(Player.STATE_READY)
        l.tracksChanged(androidx.media3.common.Tracks(listOf(group(C.TRACK_TYPE_VIDEO, video(1280, 720), selected = false))))
        assertTrue(lines.contains("READY with a video track in the stream but none selected"))
    }

    @Test
    fun `video size, first frame and decoders are logged once each with times since the start`() {
        val l = logger()
        l.playbackStarted()
        now += 1_800
        l.decoderInitialized("video", "c2.android.avc.decoder", 35)
        l.decoderInitialized("audio", "c2.android.aac.decoder", 9)
        l.videoSizeChanged(1280, 720, 1f)
        l.videoSizeChanged(1280, 720, 1f) // repeated: not logged again
        l.videoSizeChanged(0, 0, 1f) // unknown: not logged
        now += 400
        l.renderedFirstFrame()
        l.renderedFirstFrame() // once per playback
        assertEquals(
            listOf(
                "decoder video initialized name=c2.android.avc.decoder initMs=35",
                "decoder audio initialized name=c2.android.aac.decoder initMs=9",
                "video size 1280x720 par=1.00",
                "first frame after 2200ms",
            ),
            lines,
        )
        // A zap starts a new playback: the first frame is logged again, measured from its start.
        now += 10_000
        l.playbackStarted()
        now += 700
        l.renderedFirstFrame()
        assertEquals("first frame after 700ms", lines.last())
    }

    @Test
    fun `the media3 callbacks reach the same lines`() {
        val l = logger()
        val time = eventTime()
        l.onVideoDecoderInitialized(time, "c2.test.avc", 100L, 12L)
        l.onAudioDecoderInitialized(time, "c2.test.aac", 100L, 3L)
        l.onVideoSizeChanged(time, androidx.media3.common.VideoSize(1920, 1080))
        l.onRenderedFirstFrame(time, Any(), 5L)
        l.onTracksChanged(time, androidx.media3.common.Tracks.EMPTY)
        assertEquals(
            listOf(
                "decoder video initialized name=c2.test.avc initMs=12",
                "decoder audio initialized name=c2.test.aac initMs=3",
                "video size 1920x1080 par=1.00",
                "first frame after 0ms",
                "tracks none",
            ),
            lines,
        )
    }

    private fun eventTime() = androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime(
        0L, androidx.media3.common.Timeline.EMPTY, 0, null, 0L, androidx.media3.common.Timeline.EMPTY, 0, null, 0L, 0L,
    )
}
