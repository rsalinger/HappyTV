package com.rysal.happytv.ui.player

import org.junit.Assert.assertEquals
import org.junit.Test

/** #278: full screen dims with a scrim over an opaque ground; the preview is unchanged from before. */
class BufferingScrimTest {
    private fun look(full: Boolean, visible: Boolean = true, dimmed: Boolean = false, overlay: Boolean = false) =
        surfaceLook(full, visible, dimmed, overlay)

    @Test fun fullPlaying() = assertEquals(SurfaceLook(1f, true, 0f), look(full = true))

    @Test fun fullBuffering() =
        assertEquals(SurfaceLook(1f, true, BUFFERING_SCRIM_ALPHA), look(full = true, dimmed = true))

    @Test fun fullOverlayHiddenDropsGroundAndScrim() =
        assertEquals(SurfaceLook(0f, false, 0f), look(full = true, dimmed = true, overlay = true))

    @Test fun fullHiddenDrawsNoGround() =
        assertEquals(SurfaceLook(1f, false, 0f), look(full = true, visible = false, dimmed = true))

    @Test fun previewIdleDrawsNoGround() =
        assertEquals(SurfaceLook(1f, false, 0f), look(full = false, visible = false))

    @Test fun previewPlayingIsPlain() = assertEquals(SurfaceLook(1f, false, 0f), look(full = false))

    @Test fun previewBufferingKeepsThe35PercentAlpha() =
        assertEquals(SurfaceLook(0.35f, false, 0f), look(full = false, dimmed = true))

    @Test fun previewOverlayHiddenIsInvisibleInEveryState() {
        assertEquals(SurfaceLook(0f, false, 0f), look(full = false, overlay = true))
        assertEquals(SurfaceLook(0f, false, 0f), look(full = false, dimmed = true, overlay = true))
    }
}
