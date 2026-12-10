package com.rysal.happytv.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

/**
 * #263: the screen stays on only while the player wants to play and is not
 * idle or ended: `playWhenReady` with BUFFERING or READY. Paused, ended, idle
 * (stopped or failed: ExoPlayer enters IDLE on error), no player, or a hidden
 * surface hold nothing.
 */
internal fun shouldKeepScreenOn(
    hasPlayer: Boolean,
    visible: Boolean,
    playWhenReady: Boolean,
    playbackState: Int,
): Boolean = hasPlayer && visible && playWhenReady &&
    (playbackState == Player.STATE_BUFFERING || playbackState == Player.STATE_READY)

/**
 * Drives `View.keepScreenOn` from player state (a listener, not the 1 s tick, so the
 * surface host is not recomposed, #249). No wake lock, no permission.
 */
internal class KeepScreenOnBinder(private val view: PlayerView) : Player.Listener {
    private var player: Player? = null
    private var visible = true

    fun bind(newPlayer: Player?, newVisible: Boolean) {
        if (player !== newPlayer) {
            player?.removeListener(this)
            player = newPlayer
            newPlayer?.addListener(this)
        }
        visible = newVisible
        apply()
    }

    fun release() {
        player?.removeListener(this)
        player = null
        view.keepScreenOn = false
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = apply()
    override fun onPlaybackStateChanged(playbackState: Int) = apply()
    override fun onPlayerError(error: PlaybackException) = apply()

    private fun apply() {
        val p = player
        view.keepScreenOn = shouldKeepScreenOn(
            hasPlayer = p != null,
            visible = visible,
            playWhenReady = p?.playWhenReady ?: false,
            playbackState = p?.playbackState ?: Player.STATE_IDLE,
        )
    }
}

/** #278: how much black covers the picture while buffering in full screen (the old 35% picture is 65% black). */
internal const val BUFFERING_SCRIM_ALPHA = 0.65f

/** What the surface host draws for one state (#278). Pure so every mode and state is testable. */
internal data class SurfaceLook(val viewAlpha: Float, val groundBlack: Boolean, val scrimAlpha: Float)

/**
 * Full screen sits over the Live TV guide, so its view alpha is only 1 or 0 and buffering dims with
 * a scrim over an opaque black ground (view alpha made the SurfaceView and the black behind it
 * translucent, so the guide showed through a stalled stream). The preview is exactly as before:
 * no extra ground, buffering is the 35% view alpha, and a modal overlay hides the view.
 */
internal fun surfaceLook(fullScreen: Boolean, visible: Boolean, dimmed: Boolean, overlayHidden: Boolean): SurfaceLook =
    if (fullScreen) {
        SurfaceLook(
            viewAlpha = if (overlayHidden) 0f else 1f,
            groundBlack = visible && !overlayHidden,
            scrimAlpha = if (dimmed && visible && !overlayHidden) BUFFERING_SCRIM_ALPHA else 0f,
        )
    } else {
        SurfaceLook(
            viewAlpha = when {
                overlayHidden -> 0f
                dimmed -> 0.35f
                else -> 1f
            },
            groundBlack = false,
            scrimAlpha = 0f,
        )
    }

/**
 * The one Media3 surface: a single `AndroidView`/[PlayerView], created once and
 * never re-parented (re-parenting cycles the SurfaceView and risks the F-48
 * dead-surface state). Letterboxed (RESIZE_MODE_FIT, never crop). The caller
 * sizes it through [modifier]; drawing order is its caller's job — nothing
 * opaque may paint across it while video plays (F-48).
 */
@OptIn(UnstableApi::class)
@Composable
internal fun PlayerSurface(
    player: ExoPlayer?,
    dimmed: Boolean,
    modifier: Modifier = Modifier,
    /** False hides the view (Live TV host while Idle) without removing it. */
    visible: Boolean = true,
    /**
     * A modal overlay is open over the preview: draw no video so the overlay is not
     * clipped by the SurfaceView hole. The view stays, attached, with its surface;
     * playback and audio continue.
     */
    overlayHidden: Boolean = false,
    /** #278: true when the surface fills the screen over the guide (Live TV Full, the player activity). */
    fullScreen: Boolean = true,
) {
    val look = surfaceLook(fullScreen, visible, dimmed, overlayHidden)
    Box(modifier = if (look.groundBlack) modifier.background(PlayerColors.VideoBlack) else modifier) {
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        onRelease = { view -> (view.tag as? KeepScreenOnBinder)?.release() },
        factory = { context ->
            PlayerView(context).apply {
                useController = false
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                setBackgroundColor(android.graphics.Color.BLACK)
            }
        },
        update = { view ->
            view.player = player
            val binder = (view.tag as? KeepScreenOnBinder)
                ?: KeepScreenOnBinder(view).also { view.tag = it }
            binder.bind(player, visible)
            view.visibility = if (visible) android.view.View.VISIBLE else android.view.View.INVISIBLE
            view.alpha = look.viewAlpha
        },
    )
    // Buffering dims the video to 35% (design spec other states) over an opaque black ground.
    if (look.scrimAlpha > 0f) {
        Box(Modifier.fillMaxSize().background(PlayerColors.VideoBlack.copy(alpha = look.scrimAlpha)))
    }
    }
}
