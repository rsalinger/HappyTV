@file:OptIn(androidx.media3.common.util.UnstableApi::class)
@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package com.rysal.happytv.ui.player

import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import java.io.IOException

/**
 * #267: turns what Media3 reports into lines for the playback event log. State changes, errors,
 * load errors and stalls are logged as they happen; bandwidth is thinned by [BandwidthLogPolicy] and dropped frames are rate limited
 * ([DROPPED_WINDOW_MILLIS]) so nothing here costs anything per frame.
 *
 * No line carries a stream address, a title or a channel name: only codes, class names, HTTP
 * statuses and durations. [emit] is the event log (which also redacts); [liveOffsetMillis] reads
 * the player's offset from the live edge, null when it has none.
 */
internal class PlayerEventLogger(
    private val emit: (String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val liveOffsetMillis: () -> Long? = { null },
) : AnalyticsListener {

    private var wasReady = false
    private var stallStartedAt: Long? = null
    private var seeking = false
    private var retryPending = false
    private var lastBandwidthAt = Long.MIN_VALUE
    private var lastBandwidthKbps: Long? = null
    private var lastDroppedAt = clock()
    private var droppedPending = 0

    // #271: what the stream holds and what plays. Plain flags, set from callbacks that fire a few
    // times per playback (never per frame).
    private var startedAt = clock()
    private var state = Player.STATE_IDLE
    private var hasVideo = false
    private var videoSelected = false
    private var hasAudio = false
    private var audioSelected = false
    private var lastVideoSize: String? = null
    private var firstFrameLogged = false

    // ---- Media3 callbacks: thin wrappers over the plain methods below.

    override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) = playbackState(state)

    override fun onPlayWhenReadyChanged(eventTime: AnalyticsListener.EventTime, playWhenReady: Boolean, reason: Int) =
        playWhenReady(playWhenReady, reason)

    override fun onIsPlayingChanged(eventTime: AnalyticsListener.EventTime, isPlaying: Boolean) {
        emit("isPlaying=$isPlaying")
    }

    override fun onPositionDiscontinuity(
        eventTime: AnalyticsListener.EventTime,
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK) seeking = true
    }

    override fun onPlayerError(eventTime: AnalyticsListener.EventTime, error: PlaybackException) = playerError(error)

    override fun onLoadError(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData,
        error: IOException,
        wasCanceled: Boolean,
    ) = loadError(mediaLoadData.dataType, error, wasCanceled)

    override fun onBandwidthEstimate(
        eventTime: AnalyticsListener.EventTime,
        totalLoadTimeMs: Int,
        totalBytesLoaded: Long,
        bitrateEstimate: Long,
    ) = bandwidth(bitrateEstimate)

    override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) =
        droppedFrames(droppedFrames)

    override fun onTracksChanged(eventTime: AnalyticsListener.EventTime, tracks: Tracks) = tracksChanged(tracks)

    override fun onVideoSizeChanged(eventTime: AnalyticsListener.EventTime, videoSize: VideoSize) =
        videoSizeChanged(videoSize.width, videoSize.height, videoSize.pixelWidthHeightRatio)

    override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) =
        renderedFirstFrame()

    override fun onVideoDecoderInitialized(
        eventTime: AnalyticsListener.EventTime,
        decoderName: String,
        initializedTimestampMs: Long,
        initializationDurationMs: Long,
    ) = decoderInitialized("video", decoderName, initializationDurationMs)

    override fun onAudioDecoderInitialized(
        eventTime: AnalyticsListener.EventTime,
        decoderName: String,
        initializedTimestampMs: Long,
        initializationDurationMs: Long,
    ) = decoderInitialized("audio", decoderName, initializationDurationMs)

    // ---- The logic.

    /** A new playback began (a start, a zap): the clock for "first frame after" restarts. */
    fun playbackStarted() {
        startedAt = clock()
        firstFrameLogged = false
        lastVideoSize = null
        hasVideo = false
        videoSelected = false
        hasAudio = false
        audioSelected = false
    }

    /**
     * One line per track in the stream (at most [MAX_TRACK_LINES] per change; an HLS master can
     * list dozens of variants): type, MIME, codecs, size and frame rate or channels, whether this
     * device can play it and whether it is selected. Never a title, label or address.
     */
    fun tracksChanged(tracks: Tracks) {
        val groups = tracks.groups
        hasVideo = groups.any { it.type == C.TRACK_TYPE_VIDEO && it.length > 0 }
        videoSelected = groups.any { it.type == C.TRACK_TYPE_VIDEO && it.isSelected }
        hasAudio = groups.any { it.type == C.TRACK_TYPE_AUDIO && it.length > 0 }
        audioSelected = groups.any { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
        var written = 0
        var total = 0
        groups.forEachIndexed { groupIndex, group ->
            for (trackIndex in 0 until group.length) {
                total++
                if (written >= MAX_TRACK_LINES) continue
                written++
                emit(
                    trackLine(
                        groupIndex = groupIndex,
                        trackIndex = trackIndex,
                        type = group.type,
                        format = group.getTrackFormat(trackIndex),
                        support = group.getTrackSupport(trackIndex),
                        selected = group.isTrackSelected(trackIndex),
                    ),
                )
            }
        }
        if (total == 0) emit("tracks none")
        if (total > written) emit("tracks ${total - written} more not listed")
        if (state == Player.STATE_READY) checkSelection()
    }

    fun videoSizeChanged(width: Int, height: Int, pixelRatio: Float) {
        if (width <= 0 || height <= 0) return
        val text = "video size ${width}x$height par=${formatDecimal(pixelRatio)}"
        if (text == lastVideoSize) return
        lastVideoSize = text
        emit(text)
    }

    fun renderedFirstFrame() {
        if (firstFrameLogged) return
        firstFrameLogged = true
        emit("first frame after ${clock() - startedAt}ms")
    }

    fun decoderInitialized(kind: String, decoderName: String, initializationMillis: Long) {
        emit("decoder $kind initialized name=${decoderName.take(MESSAGE_CHARS)} initMs=$initializationMillis")
    }

    /** READY with a video (or audio) track in the stream and none selected: nothing of that kind can play. */
    private fun checkSelection() {
        if (hasVideo && !videoSelected) emit("READY with a video track in the stream but none selected")
        if (hasAudio && !audioSelected) emit("READY with an audio track in the stream but none selected")
    }

    fun playbackState(state: Int) {
        this.state = state
        emit("state ${playbackStateName(state)}")
        when (state) {
            Player.STATE_BUFFERING -> if (wasReady && stallStartedAt == null) {
                if (seeking) {
                    emit("seek buffering started")
                } else {
                    stallStartedAt = clock()
                    emit("stall start${liveOffsetText()}")
                }
            }
            Player.STATE_READY -> {
                val started = stallStartedAt
                if (started != null) {
                    emit("stall end after ${clock() - started}ms${liveOffsetText()}")
                    stallStartedAt = null
                }
                seeking = false
                wasReady = true
                checkSelection()
                if (retryPending) {
                    retryPending = false
                    emit("retry outcome=recovered")
                }
            }
            Player.STATE_IDLE, Player.STATE_ENDED -> {
                closeStall("state ${playbackStateName(state)}")
                wasReady = false
                seeking = false
            }
        }
    }

    fun playWhenReady(playWhenReady: Boolean, reason: Int) {
        emit("playWhenReady=$playWhenReady reason=${playWhenReadyReasonName(reason)}")
    }

    fun playerError(error: PlaybackException) {
        closeStall("error")
        val http = httpStatus(error)
        emit(
            "player error code=${error.errorCode} ${error.errorCodeName} cause=${causeChain(error)} " +
                "http=${http ?: "none"} msg=${error.message.orEmpty().take(MESSAGE_CHARS)}",
        )
        if (retryPending) {
            retryPending = false
            emit("retry outcome=failed")
        }
        wasReady = false
    }

    fun loadError(dataType: Int, error: IOException, wasCanceled: Boolean) {
        emit(
            "load error ${loadKind(dataType)} http=${httpStatus(error) ?: "none"} " +
                "ex=${stableExceptionName(error)} canceled=$wasCanceled",
        )
    }

    /** The app re-prepared the player after an error (the "Retrying..." message). Its outcome is the next READY or error. */
    fun retryAttempt(attempt: Int) {
        retryPending = true
        emit("retry attempt n=$attempt")
    }

    fun bandwidth(bitrateEstimate: Long) {
        val now = clock()
        val kbps = bitrateEstimate / 1000
        val lastAt = lastBandwidthAt.takeIf { it != Long.MIN_VALUE }
        if (!BandwidthLogPolicy.shouldLog(lastBandwidthKbps, lastAt, kbps, now)) return
        lastBandwidthAt = now
        lastBandwidthKbps = kbps
        emit("bandwidth estimate kbps=$kbps")
    }

    fun droppedFrames(count: Int) {
        if (count <= 0) return
        droppedPending += count
        val now = clock()
        if (now - lastDroppedAt < DROPPED_WINDOW_MILLIS) return
        emit("dropped frames n=$droppedPending in ${now - lastDroppedAt}ms")
        droppedPending = 0
        lastDroppedAt = now
    }

    private fun closeStall(why: String) {
        val started = stallStartedAt ?: return
        emit("stall end after ${clock() - started}ms ($why)")
        stallStartedAt = null
    }

    private fun liveOffsetText(): String = liveOffsetMillis()?.let { " liveOffset=${it}ms" }.orEmpty()

    companion object {
        const val DROPPED_WINDOW_MILLIS = 5_000L
        private const val MESSAGE_CHARS = 160
        const val MAX_TRACK_LINES = 12

        private fun typeName(type: Int): String = when (type) {
            C.TRACK_TYPE_VIDEO -> "video"
            C.TRACK_TYPE_AUDIO -> "audio"
            C.TRACK_TYPE_TEXT -> "text"
            C.TRACK_TYPE_METADATA -> "metadata"
            C.TRACK_TYPE_IMAGE -> "image"
            else -> "other($type)"
        }

        private fun supportName(support: Int): String = when (support) {
            C.FORMAT_HANDLED -> "yes"
            C.FORMAT_EXCEEDS_CAPABILITIES -> "exceeds_capabilities"
            C.FORMAT_UNSUPPORTED_DRM -> "no_drm"
            C.FORMAT_UNSUPPORTED_SUBTYPE -> "no_subtype"
            C.FORMAT_UNSUPPORTED_TYPE -> "no"
            else -> "unknown($support)"
        }

        private fun formatDecimal(value: Float): String = String.format(java.util.Locale.US, "%.2f", value)

        /** `track video g=0 t=1 mime=video/avc codecs=avc1.64001f size=1280x720 fps=25 supported=yes selected=true`. */
        fun trackLine(groupIndex: Int, trackIndex: Int, type: Int, format: Format, support: Int, selected: Boolean): String {
            val shape = when (type) {
                C.TRACK_TYPE_VIDEO -> buildString {
                    if (format.width > 0 && format.height > 0) append(" size=${format.width}x${format.height}")
                    if (format.frameRate > 0f) append(" fps=${formatDecimal(format.frameRate).removeSuffix(".00")}")
                }
                C.TRACK_TYPE_AUDIO -> buildString {
                    if (format.channelCount > 0) append(" channels=${format.channelCount}")
                    if (format.sampleRate > 0) append(" rate=${format.sampleRate}")
                }
                else -> ""
            }
            val language = format.language
                ?.takeIf { it.isNotEmpty() && type != C.TRACK_TYPE_VIDEO }
                ?.let { " lang=${it.take(12)}" }
                .orEmpty()
            return "track ${typeName(type)} g=$groupIndex t=$trackIndex " +
                "mime=${format.sampleMimeType ?: "unknown"} codecs=${format.codecs ?: "unknown"}" +
                "$shape$language supported=${supportName(support)} selected=$selected"
        }

        fun playbackStateName(state: Int): String = when (state) {
            Player.STATE_IDLE -> "IDLE"
            Player.STATE_BUFFERING -> "BUFFERING"
            Player.STATE_READY -> "READY"
            Player.STATE_ENDED -> "ENDED"
            else -> "UNKNOWN($state)"
        }

        fun playWhenReadyReasonName(reason: Int): String = when (reason) {
            Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> "user"
            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "audio_focus_loss"
            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "audio_becoming_noisy"
            Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "remote"
            Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "end_of_item"
            Player.PLAY_WHEN_READY_CHANGE_REASON_SUPPRESSED_TOO_LONG -> "suppressed_too_long"
            else -> "other($reason)"
        }

        fun loadKind(dataType: Int): String = when (dataType) {
            C.DATA_TYPE_MANIFEST -> "manifest"
            C.DATA_TYPE_MEDIA -> "segment"
            C.DATA_TYPE_MEDIA_INITIALIZATION -> "init-segment"
            else -> "other($dataType)"
        }

        /** The HTTP status of the first response-code failure in the chain, or null. */
        fun httpStatus(error: Throwable): Int? {
            var current: Throwable? = error
            var depth = 0
            while (current != null && depth < 8) {
                if (current is HttpDataSource.InvalidResponseCodeException) return current.responseCode
                current = current.cause
                depth++
            }
            return null
        }

        /** Class names of the error and its causes, `A>B>C`. Never messages. */
        fun causeChain(error: Throwable): String {
            val names = ArrayList<String>()
            var current: Throwable? = error.cause
            while (current != null && names.size < 4) {
                names.add(stableExceptionName(current))
                current = current.cause
            }
            return names.joinToString(">").ifEmpty { "none" }
        }
    }
}
