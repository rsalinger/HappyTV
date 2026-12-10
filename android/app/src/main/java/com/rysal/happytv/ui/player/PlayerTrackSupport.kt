package com.rysal.happytv.ui.player

/**
 * #272: what this device can do with a stream's video, read from the track support flags Media3
 * reports in `onTracksChanged`. The decision lives here as plain data so it is unit tested without
 * a player; `toTrackSupport` in `PlaybackHost.kt` does the Media3 mapping.
 *
 * Why it exists: Media3 leaves a video track it cannot decode unselected and plays the rest, so a
 * movie with HEVC video and AAC audio shows a blank picture over working sound. A track flagged
 * exceeds-capabilities is selected anyway (it can play on some devices) and only fails when it
 * runs, with a decoding error. Both end on the unsupported-format card (F-68).
 */
internal enum class TrackFit {
    /** `C.FORMAT_HANDLED`. */
    Supported,

    /** `C.FORMAT_EXCEEDS_CAPABILITIES`: a decoder exists, the stream may be past its limits. */
    ExceedsCapabilities,

    /** No decoder, container or DRM support: Media3 will not select it. */
    Unsupported,
}

internal data class VideoTrackFit(val fit: TrackFit, val selected: Boolean)

/** The video tracks of the current stream. Audio and text are deliberately not part of the decision. */
internal data class TrackSupport(val video: List<VideoTrackFit>) {

    /**
     * The stream has video, and none of it can be played here. False for an empty track list (not
     * known yet), for audio-only streams (radio), and when any variant is playable (adaptive HLS
     * where only some variants are supported keeps playing). A track that exceeds capabilities
     * counts as playable here: it is not blocked up front.
     */
    val noPlayableVideo: Boolean
        get() = video.isNotEmpty() && video.all { it.fit == TrackFit.Unsupported }

    /** The video being played is flagged as past this device's limits, so a decoding failure is the device. */
    val selectedVideoExceedsCapabilities: Boolean
        get() {
            val selected = video.filter { it.selected }
            return selected.any { it.fit == TrackFit.ExceedsCapabilities } &&
                selected.none { it.fit == TrackFit.Supported }
        }

    companion object {
        val Unknown = TrackSupport(emptyList())
    }
}
