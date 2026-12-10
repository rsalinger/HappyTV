package com.rysal.happytv.ui.player

import com.rysal.happytv.data.BackWhileWatching

/**
 * Pure player-lifecycle policy, kept free of Android types so it is unit
 * testable and shared by every host of a [PlaybackHost].
 */
internal object PlayerPolicy {

    /**
     * Whether a player rebuilt after a non-finishing stop (Home, screen off)
     * seeks back to where it was (F-56).
     *
     * Movies and replays are fixed-length streams, so the position means what
     * it says. Live moves at 1.0x: restoring a stale position would leave the
     * viewer permanently behind the live edge, so live starts over at the edge.
     */
    fun resumeOnStart(mode: PlaybackMode): Boolean = when (mode) {
        PlaybackMode.Movie, PlaybackMode.Replay -> true
        PlaybackMode.Live -> false
    }

    /**
     * Back resolution for the player (spec #7 section 5, #16).
     *
     * | playback | short Back | long-press Back |
     * |----------|------------|-----------------|
     * | Live | Show channels: [BackAction.ToPreview]; Stop playback: [BackAction.StopPlayback] | [BackAction.StopPlayback] |
     * | Replay | [BackAction.Leave] (no preview for replay) | [BackAction.Leave] |
     * | Movie | [BackAction.Leave] (the leave confirmation belongs to the screen) | [BackAction.Leave] |
     */
    fun backAction(
        mode: PlaybackMode,
        backWhileWatching: BackWhileWatching,
        longPress: Boolean,
    ): BackAction = when (mode) {
        PlaybackMode.Live -> when {
            longPress -> BackAction.StopPlayback
            backWhileWatching == BackWhileWatching.SHOW_CHANNELS -> BackAction.ToPreview
            else -> BackAction.StopPlayback
        }
        PlaybackMode.Replay, PlaybackMode.Movie -> BackAction.Leave
    }

    /** OK on [tappedStreamId] in the combined screen while the host is in [hostMode]. */
    fun channelOk(
        hostMode: HostMode,
        playingStreamId: String?,
        tappedStreamId: String,
    ): ChannelOkAction =
        if (hostMode == HostMode.Preview && playingStreamId == tappedStreamId) {
            ChannelOkAction.EnterFull
        } else {
            ChannelOkAction.PlayFull
        }

    /**
     * Whether the Live TV host stops its player when the activity stops (Home,
     * screen off, Settings opened over it): always for live, never resumed
     * (design note on #11: no auto-resume, the provider connection is freed).
     * A finishing activity is handled by the destroy path instead.
     */
    fun stopHostOnActivityStop(hostMode: HostMode, finishing: Boolean): Boolean =
        hostMode != HostMode.Idle && !finishing
}

/**
 * What the Live TV host is showing (#16). The one [PlayerSurface] is never
 * re-parented: these are only its bounds and who owns the D-pad.
 *
 * - [Idle]: nothing plays; the surface is hidden and the preview slot shows art.
 * - [Full]: the surface fills the screen with the player chrome on top; the
 *   combined screen underneath is composed but takes no focus.
 * - [Preview]: the surface sits in the 448 x 252 slot; the combined screen has
 *   the D-pad.
 */
internal enum class HostMode { Idle, Full, Preview }

/** What a Back press in the player resolves to. */
internal enum class BackAction {
    /** Shrink full-screen live playback into the preview window; it keeps playing. */
    ToPreview,

    /** Stop playback and show the combined screen without a preview. */
    StopPlayback,

    /** Leave the player screen ([PlayerActivity]: movies and replay). */
    Leave,
}

/** What OK on a channel in the combined screen does. */
internal enum class ChannelOkAction {
    /** Start this channel full screen (nothing playing, or a different channel: a zap). */
    PlayFull,

    /** This channel is the preview: enlarge it, no reload. */
    EnterFull,
}

/**
 * Back key sequencing for #16: the short press acts on key-up (so a hold can be
 * told apart), a hold fires once and swallows the release. The caller consumes
 * the key-down so the system never also sees a Back.
 */
internal class BackKeyGate(
    private val onShortPress: () -> Unit,
    private val onLongPress: () -> Unit,
) {
    private var down = false
    private var longFired = false

    /** Back key-down. A repeat or the long-press flag fires the hold, once. */
    fun onDown(repeatCount: Int, longPressFlag: Boolean = false) {
        if (repeatCount == 0 && !longPressFlag) {
            down = true
            longFired = false
            return
        }
        if (down && !longFired) {
            longFired = true
            onLongPress()
        }
    }

    /** Back key-up: the short press, unless the hold already fired or no down was seen here. */
    fun onUp() {
        val shortPress = down && !longFired
        down = false
        longFired = false
        if (shortPress) onShortPress()
    }

    /** Forget a half-seen press (the mode changed mid-press). */
    fun reset() {
        down = false
        longFired = false
    }
}

/**
 * Why the host's [HostMode] changed (#267), for the playback event log. [expected] causes are the
 * viewer's own doing or a lifecycle stop; leaving full screen for anything else saves a playback report.
 */
internal enum class ModeCause(val label: String, val expected: Boolean) {
    Play("play", true),
    UserSelect("user select", true),
    UserBack("user back", true),
    Lifecycle("lifecycle", true),
    Other("other", false),
}

/** What the activity does with one Back key event ([LongBackSequence]). */
internal enum class LongBackDecision {
    /** Not ours: let Compose and the system handle it (a key-up with no key-down of ours before it). */
    Pass,

    /**
     * A short press: the key-down and repeats were held back, so on the release the activity is
     * given a synthesized down and up (a short Back acts on release, everywhere). Consume the real one.
     */
    Replay,

    /** A hold in full screen released before [REPORT_HOLD_MILLIS]: stop playback. Consume the event. */
    FireStop,

    /** Back held [PREVIEW_HOLD_MILLIS] in the Live TV preview (#138, #294): back to full screen at once, key still down. */
    FireReturn,

    /** Back held for [REPORT_HOLD_MILLIS] (#267): save a playback report, keep playing. Consume the event. */
    FireReport,

    /** The rest of a hold that already fired (repeats, key-up): swallow. */
    Consume,
}

/** How long Back is held in the Live TV preview before it returns to full screen, while still held (#138, #294). */
internal const val PREVIEW_HOLD_MILLIS = 2_000L

/** How long Back is held, on any screen, to save a playback report (#267). */
internal const val REPORT_HOLD_MILLIS = 3_000L

/**
 * Back key sequencing (#16 re-QA, #66, #138, #267), applied ahead of Compose by the shared
 * [com.rysal.happytv.ui.feedback.BackHoldController]. Every Back key-down and repeat is held back
 * from the screen, so nothing can act on it mid-hold; what happens depends on when the key is released.
 * [mode] is the player host's mode, or null on a screen with no player.
 *
 * - Released early: [LongBackDecision.Replay], a short Back, delivered on release exactly as the screen
 *   would have seen it.
 * - Full: a hold (a repeat or FLAG_LONG_PRESS arrived) released before [REPORT_HOLD_MILLIS] stops playback.
 * - Preview (#294): a hold reaching [PREVIEW_HOLD_MILLIS] returns to full screen at once, while the key is
 *   still down ([onPreviewTimeout], or a repeat past the mark). The rest of that press, repeats and key-up,
 *   is swallowed, so it neither saves a report nor acts as a short Back in full screen.
 * - Held for [REPORT_HOLD_MILLIS], anywhere: [LongBackDecision.FireReport] once, nothing else happens,
 *   and the key-up is swallowed.
 * - [cancel] (the window lost focus, the activity paused): forget the press; its key-up neither
 *   replays nor reports.
 */
internal class LongBackSequence {
    private var fired = false
    private var pressed = false
    private var held = false
    private var orphan = false

    /** [heldMillis]: how long the key has been down (event time minus down time). */
    fun onDown(mode: HostMode?, repeatCount: Int, longPressFlag: Boolean, heldMillis: Long = 0L): LongBackDecision {
        if (repeatCount == 0 && !longPressFlag) {
            fired = false
            pressed = true
            held = false
            orphan = false
            return LongBackDecision.Consume
        }
        if (fired) return LongBackDecision.Consume
        if (pressed && mode == HostMode.Preview && heldMillis >= PREVIEW_HOLD_MILLIS) {
            fired = true
            return LongBackDecision.FireReturn
        }
        if (pressed && heldMillis >= REPORT_HOLD_MILLIS) {
            fired = true
            return LongBackDecision.FireReport
        }
        if (pressed && mode == HostMode.Full) held = true
        return LongBackDecision.Consume
    }

    /** The [PREVIEW_HOLD_MILLIS] timer started on a key-down in the preview ran out with the key still down. */
    fun onPreviewTimeout(mode: HostMode?): LongBackDecision {
        if (!pressed || fired || mode != HostMode.Preview) return LongBackDecision.Pass
        fired = true
        return LongBackDecision.FireReturn
    }

    /** The [REPORT_HOLD_MILLIS] timer started on the key-down ran out with the key still down. */
    fun onReportTimeout(): LongBackDecision {
        if (!pressed || fired) return LongBackDecision.Pass
        fired = true
        return LongBackDecision.FireReport
    }

    fun onUp(mode: HostMode?, heldMillis: Long = 0L): LongBackDecision {
        val wasFired = fired
        val wasHeld = held
        val wasPressed = pressed
        val wasOrphan = orphan
        reset()
        orphan = false
        // The release of a press that was cancelled (its key-down was already held back): swallow it.
        if (wasOrphan) return LongBackDecision.Consume
        if (wasFired) return LongBackDecision.Consume
        if (!wasPressed) return LongBackDecision.Pass
        return when {
            mode == HostMode.Full && wasHeld -> LongBackDecision.FireStop
            mode == HostMode.Preview && heldMillis >= PREVIEW_HOLD_MILLIS -> LongBackDecision.FireReturn
            else -> LongBackDecision.Replay
        }
    }

    /** Drop a half-seen press; its release is swallowed and does nothing. */
    fun cancel() {
        if (pressed) orphan = true
        reset()
    }

    private fun reset() {
        fired = false
        pressed = false
        held = false
    }
}

