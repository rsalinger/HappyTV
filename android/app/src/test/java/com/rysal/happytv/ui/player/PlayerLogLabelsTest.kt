package com.rysal.happytv.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #271: the names in playback reports are fixed strings, not class or enum names. R8 renames app
 * classes in benchmark and release builds (real reports read `ui state C2`), so every expectation
 * below is a literal: a label that came from `simpleName` would still pass in a debug build, which
 * is why the proof that the labels survive R8 is the benchmark build's mapping file (see the PR).
 */
class PlayerLogLabelsTest {

    private val content = PlayerContent(
        url = "u",
        mode = PlaybackMode.Live,
        title = "t",
        topLine = null,
        channelName = null,
        monogram = null,
        monogramPalette = null,
        nowNext = null,
        tvArchive = false,
        tracks = null,
        progress = PlayerProgress(null, null, 0f, 0f, null, ScrubberDot.PulsingRed),
        badge = null,
    )

    private val states: List<Triple<PlayerUiState, String, String?>> = listOf(
        Triple(PlayerUiState.Loading, "Loading", null),
        Triple(PlayerUiState.NeedsAuth, "NeedsAuth", null),
        Triple(PlayerUiState.StreamNotFound, "StreamNotFound", null),
        Triple(PlayerUiState.ReplayUnsupported("m"), "ReplayUnsupported", null),
        Triple(PlayerUiState.Ready(content), "Ready", null),
        Triple(PlayerUiState.Offline(content), "Offline", "playback ended offline"),
        Triple(PlayerUiState.UnsupportedFormat(content), "UnsupportedFormat", "playback ended unsupported format"),
        Triple(PlayerUiState.InsecureRedirect(content), "InsecureRedirect", "playback ended insecure redirect"),
    )

    @Test
    fun `every player state has its fixed label and only the three endings ask for a report`() {
        for ((state, label, reason) in states) {
            assertEquals(label, state.logLabel())
            if (reason == null) assertNull(label, state.endingReason()) else assertEquals(label, reason, state.endingReason())
        }
    }

    @Test
    fun `the report code never names a state by its class`() {
        // R8 renames the classes, so a name taken from the class is fine in debug and wrong on the TV.
        for (file in listOf("ui/player/PlaybackHost.kt", "ui/player/PlayerActivity.kt", "ui/player/PlayerEventLogger.kt")) {
            val text = java.io.File("src/main/java/com/rysal/happytv/$file").readText()
            assertFalse("$file names a class in a log line", Regex("""::class\.(java\.)?simpleName|\.javaClass\.simpleName""").containsMatchIn(text.replace("error.javaClass.simpleName", "").replace("type.simpleName", "")))
        }
    }

    @Test
    fun `host and playback modes have fixed labels`() {
        assertEquals(listOf("Idle", "Full", "Preview"), HostMode.entries.map { it.logLabel() })
        assertEquals(listOf("Live", "Movie", "Replay"), PlaybackMode.entries.map { it.logLabel() })
    }
}
