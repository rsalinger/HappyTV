package com.rysal.happytv.ui.player

import android.app.Application
import android.view.KeyEvent
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rysal.happytv.data.entity.LiveStream
import com.rysal.happytv.data.entity.StreamType
import com.rysal.happytv.data.entity.VodStream
import com.rysal.happytv.data.entity.WatchProgress
import com.rysal.happytv.data.network.InsecureRedirectException
import com.rysal.happytv.ui.theme.HappyTvTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * #291: Back on the unsupported-format card of a movie or episode leaves at once, with no
 * "Stop watching?" and nothing saved. The offline and insecure-redirect cards are pinned too,
 * so a later change to either shows up as a test diff (no decision on them yet).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class PlayerUnsupportedBackTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val dispatcher = UnconfinedTestDispatcher()
    private val now = 1_713_542_400_000L
    private var backs = 0
    private val saved = mutableListOf<WatchProgress>()

    private val unsupportedVideo = TrackSupport(listOf(VideoTrackFit(TrackFit.Unsupported, selected = false)))

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        backs = 0
        saved.clear()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun backOnTheUnsupportedCardOfAMovieLeavesWithoutConfirmation() {
        val vm = movieVm()
        showCard(vm) { it.onTracks(null, unsupportedVideo) }
        assertTrue(vm.state.value is PlayerUiState.UnsupportedFormat)

        press(KeyEvent.KEYCODE_BACK)

        assertEquals(1, backs)
        compose.onNode(hasText("Stop watching?")).assertDoesNotExist()
    }

    @Test
    fun backOnTheUnsupportedCardOfAnEpisodeLeavesWithoutConfirmation() {
        val vm = episodeVm()
        showCard(vm) { it.onTracks(null, unsupportedVideo) }
        assertTrue(vm.state.value is PlayerUiState.UnsupportedFormat)

        press(KeyEvent.KEYCODE_BACK)

        assertEquals(1, backs)
        compose.onNode(hasText("Stop watching?")).assertDoesNotExist()
    }

    @Test
    fun nothingIsSavedForAnUnsupportedMovieEvenAfterPlaybackHadStarted() {
        val vm = movieVm()
        vm.onBuffering(false)
        vm.onIsPlayingChanged(true)
        vm.onPosition(10 * 60_000L, 54 * 60_000L, 12 * 60_000L)
        vm.onTracks(null, unsupportedVideo)
        assertTrue(vm.state.value is PlayerUiState.UnsupportedFormat)

        // What the host's saveProgress() hands over on Back, release and onStop.
        vm.persistProgress(10 * 60_000L, 54 * 60_000L)
        vm.persistProgress(54 * 60_000L, 54 * 60_000L, reachedEnd = true)

        assertEquals(emptyList<WatchProgress>(), saved)
    }

    @Test
    fun backOnAnInsecureRedirectCardOfAMovieStillAsksStopWatching() {
        val vm = movieVm()
        showCard(vm) { it.onStreamError(java.io.IOException("Unable to connect", InsecureRedirectException()), 2001) }
        assertTrue(vm.state.value is PlayerUiState.InsecureRedirect)

        press(KeyEvent.KEYCODE_BACK)

        // Today's behavior, reported on #291 and left alone.
        compose.onNode(hasText("Stop watching?")).assertExists()
        assertEquals(0, backs)
    }

    @Test
    fun backOnTheOfflineCardOfAMovieStillAsksStopWatching() {
        val vm = movieVm()
        showCard(vm) { v -> repeat(12) { v.onStreamError(null, 2001) } }
        assertTrue("was ${vm.state.value::class.simpleName}", vm.state.value is PlayerUiState.Offline)

        press(KeyEvent.KEYCODE_BACK)

        compose.onNode(hasText("Stop watching?")).assertExists()
        assertEquals(0, backs)
    }

    // ------------------------------------------------------------------ setup

    private fun showCard(vm: PlayerViewModel, drive: (PlayerViewModel) -> Unit) {
        vm.onBuffering(false)
        vm.onIsPlayingChanged(true)
        vm.onPosition(10 * 60_000L, 54 * 60_000L, 12 * 60_000L)
        compose.setContent { HappyTvTheme { PlayerScreen(viewModel = vm, onBack = { backs++ }) } }
        compose.waitForIdle()
        enterFocusSystem()
        drive(vm)
        compose.waitForIdle()
    }

    private fun movieVm(): PlayerViewModel {
        val repo = Repo(
            vod = mapOf("9" to VodStream(id = "9", categoryId = "1", name = "M", containerExtension = "mp4")),
            saved = saved,
        )
        return PlayerViewModel(PlayerLaunch.movie("9"), repo, NoopHandle, clock = { now })
    }

    private fun episodeVm(): PlayerViewModel {
        val repo = Repo(episode = PlayerEpisode("e1", "mp4", "Pilot", "Show"), saved = saved)
        return PlayerViewModel(PlayerLaunch.series("5"), repo, NoopHandle, clock = { now })
    }

    private fun press(code: Int) {
        compose.activityRule.scenario.onActivity { a ->
            a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        }
        compose.waitForIdle()
    }

    /** Robolectric never grants window focus; see PlayerErrorCardCopyTest. */
    private fun enterFocusSystem() {
        compose.activityRule.scenario.onActivity { activity ->
            val composeView = findComposeView(activity.window.decorView) ?: error("no compose view")
            composeView.requestFocus()
            activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN))
            activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_DOWN))
        }
        compose.waitForIdle()
    }

    private fun findComposeView(root: android.view.View?): android.view.View? {
        if (root == null) return null
        if (root is ViewRootForTest) return root
        if (root !is ViewGroup) return null
        for (i in 0 until root.childCount) findComposeView(root.getChildAt(i))?.let { return it }
        return null
    }

    private object NoopHandle : PlayerHandle {
        override fun togglePlayPause() = Unit
        override fun seekBy(deltaMillis: Long) = Unit
        override fun prepare() = Unit
    }

    private class Repo(
        private val vod: Map<String, VodStream> = emptyMap(),
        private val episode: PlayerEpisode? = null,
        private val saved: MutableList<WatchProgress>,
    ) : PlayerRepository {
        override suspend fun connection() = PlayerConnection("panel.example", 8080, false, "u", "p")
        override suspend fun liveStream(id: String): LiveStream? = null
        override suspend fun vodStream(id: String): VodStream? = vod[id]
        override suspend fun firstEpisode(seriesId: String): PlayerEpisode? = episode
        override suspend fun allowedOutputFormats(): List<String> = listOf("m3u8", "ts")
        override suspend fun nowNext(epgChannelId: String, nowUtcMillis: Long): PlayerNowNext? = null
        override suspend fun isFavorite(streamId: String, streamType: StreamType) = false
        override suspend fun toggleFavorite(streamId: String, streamType: StreamType) = Unit
        override suspend fun saveProgress(progress: WatchProgress) { saved += progress }
        override suspend fun saveUpNext(progress: WatchProgress) { saved += progress }
    }
}
