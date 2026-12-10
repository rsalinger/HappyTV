package com.rysal.happytv.ui.player

import android.app.Application
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rysal.happytv.crash.CrashReportStore
import com.rysal.happytv.crash.LogSource
import com.rysal.happytv.crash.PlaybackDiagnostics
import com.rysal.happytv.crash.PlaybackEventLog
import com.rysal.happytv.crash.PlaybackReporter
import com.rysal.happytv.crash.ReportEnvironment
import com.rysal.happytv.data.BackWhileWatching
import com.rysal.happytv.data.entity.LiveStream
import com.rysal.happytv.data.entity.StreamType
import com.rysal.happytv.data.entity.VodStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * [PlaybackHost] wiring (#28): the ViewModel's Ready state reaches the engine,
 * zapping re-points the same engine, and the F-54/F-56 stop/start rules hold
 * when driven through the host rather than [PlayerLifecycle] directly.
 * A recording engine stands in for Media3; no decoder is involved.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class PlaybackHostTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val built = mutableListOf<HostFakeEngine>()
    private var finishing = false

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private lateinit var hostViewModel: PlayerViewModel

    private fun TestScope.newHost(launch: PlayerLaunch): PlaybackHost {
        val vm = PlayerViewModel(launch, HostFakeRepository(), HostFakeHandle())
        hostViewModel = vm
        val host = PlaybackHost(
            context = ApplicationProvider.getApplicationContext(),
            scope = backgroundScope,
            viewModel = vm,
            handle = PlayerHandleBridge(),
            isFinishing = { finishing },
            engineFactory = { url -> HostFakeEngine(url).also { built += it } },
        )
        host.attach()
        testScheduler.runCurrent()
        return host
    }

    @Test
    fun `a ready live channel builds one engine and prepares it`() = runTest {
        val host = newHost(PlayerLaunch.live("7"))

        val engine = built.single()
        assertEquals(listOf("setUrl", "prepare"), engine.calls)
        assertTrue(engine.url.contains("/live/u/p/7."))
        assertSame(engine, host.engine)
    }

    @Test
    fun `zapping re-points the same engine instead of building another`() = runTest {
        val host = newHost(PlayerLaunch.live("7"))
        val engine = built.single()

        host.play(PlayerLaunch.live("8"))
        testScheduler.runCurrent()

        assertEquals(1, built.size)
        assertEquals(listOf("setUrl", "prepare", "setUrl", "prepare"), engine.calls)
        assertTrue(engine.urls.last().contains("/live/u/p/8."))
        assertEquals(0L, engine.startPositions.last())
    }

    @Test
    fun `home stops a live channel and the return restarts at the live edge`() = runTest {
        val host = newHost(PlayerLaunch.live("7"))
        built[0].currentPosition = 913_000L

        host.onStop()
        assertEquals(listOf("setUrl", "prepare", "clearVideoSurface", "release"), built[0].calls)
        assertNull(host.engine)

        host.onStart()
        testScheduler.runCurrent()
        assertEquals(2, built.size)
        assertEquals(listOf(0L), built[1].startPositions)
    }

    @Test
    fun `a movie resumes where it stopped after the stop start cycle`() = runTest {
        val host = newHost(PlayerLaunch.movie("9"))
        built[0].currentPosition = 913_000L

        host.onStop()
        host.onStart()
        testScheduler.runCurrent()

        assertEquals(listOf(913_000L), built[1].startPositions)
    }

    @Test
    fun `a resume position reaches the engine with the load and nothing later resets it`() = runTest {
        // #106: Resume logged startAt=92742 and still began at 0:00. The handoff is one setUrl with the
        // start position, then nothing: no seek, no second load when buffering ends, the first frame
        // renders or the position tick arrives.
        val vm = PlayerViewModel(
            PlayerLaunch(StreamType.VOD, "9", extension = "mkv", startPositionMillis = 92_742L),
            HostFakeRepository(),
            HostFakeHandle(),
        )
        PlaybackHost(
            context = ApplicationProvider.getApplicationContext(),
            scope = backgroundScope,
            viewModel = vm,
            handle = PlayerHandleBridge(),
            isFinishing = { finishing },
            engineFactory = { url -> HostFakeEngine(url).also { built += it } },
        ).attach()
        testScheduler.runCurrent()

        vm.onBuffering(true)
        vm.onBuffering(false)
        vm.onIsPlayingChanged(true)
        vm.onMediaRendered()
        vm.onPosition(positionMillis = 93_000L, durationMillis = 1_200_000L, bufferedMillis = 100_000L)
        testScheduler.runCurrent()

        val engine = built.single()
        assertEquals(listOf("setUrl", "prepare"), engine.calls)
        assertEquals(listOf(92_742L), engine.startPositions)
        assertTrue("no seek after the load", engine.seekedTo.isEmpty())
    }

    private fun TestScope.idleHost(): PlaybackHost {
        val vm = PlayerViewModel(null, HostFakeRepository(), HostFakeHandle())
        val host = PlaybackHost(
            context = ApplicationProvider.getApplicationContext(),
            scope = backgroundScope,
            viewModel = vm,
            handle = PlayerHandleBridge(),
            isFinishing = { finishing },
            engineFactory = { url -> HostFakeEngine(url).also { built += it } },
            frameGapProbe = false,
        )
        host.attach()
        testScheduler.runCurrent()
        return host
    }

    @Test
    fun `an idle host builds no engine until it is asked to play`() = runTest {
        val host = idleHost()
        assertEquals(HostMode.Idle, host.mode)
        assertTrue(built.isEmpty())

        host.play(PlayerLaunch.live("7"))
        testScheduler.runCurrent()
        assertEquals(HostMode.Full, host.mode)
        assertEquals("7", host.playingStreamId)
        assertEquals(1, built.size)
    }

    @Test
    fun `back with show channels shrinks to the preview and leaves the engine alone`() = runTest {
        val host = idleHost()
        host.backWhileWatching = BackWhileWatching.SHOW_CHANNELS
        host.play(PlayerLaunch.live("7"))
        testScheduler.runCurrent()

        val action = host.onPlayerBack(PlaybackMode.Live, longPress = false)

        assertEquals(BackAction.ToPreview, action)
        assertEquals(HostMode.Preview, host.mode)
        assertEquals("7", host.playingStreamId)
        assertEquals(listOf("setUrl", "prepare"), built.single().calls)
    }

    @Test
    fun `back with stop playback releases the engine and goes idle`() = runTest {
        val host = idleHost()
        host.backWhileWatching = BackWhileWatching.STOP_PLAYBACK
        host.play(PlayerLaunch.live("7"))
        testScheduler.runCurrent()

        host.onPlayerBack(PlaybackMode.Live, longPress = false)

        assertEquals(HostMode.Idle, host.mode)
        assertNull(host.playingStreamId)
        assertNull(host.engine)
        assertEquals(listOf("setUrl", "prepare", "clearVideoSurface", "release"), built.single().calls)
    }

    @Test
    fun `long back stops even with show channels`() = runTest {
        val host = idleHost()
        host.play(PlayerLaunch.live("7"))
        testScheduler.runCurrent()

        host.onPlayerBack(PlaybackMode.Live, longPress = true)

        assertEquals(HostMode.Idle, host.mode)
        assertNull(host.engine)
    }

    @Test
    fun `enter full from the preview reloads nothing`() = runTest {
        val host = idleHost()
        host.play(PlayerLaunch.live("7"))
        testScheduler.runCurrent()
        host.toPreview()

        host.enterFull()
        testScheduler.runCurrent()

        assertEquals(HostMode.Full, host.mode)
        assertEquals(listOf("setUrl", "prepare"), built.single().calls)
    }

    @Test
    fun `zapping from the preview re-points the same engine and goes full`() = runTest {
        val host = idleHost()
        host.play(PlayerLaunch.live("7"))
        testScheduler.runCurrent()
        host.toPreview()

        host.play(PlayerLaunch.live("8"))
        testScheduler.runCurrent()

        assertEquals(HostMode.Full, host.mode)
        assertEquals("8", host.playingStreamId)
        assertEquals(1, built.size)
        assertEquals(4, built.single().calls.size)
    }

    @Test
    fun `home stops a preview and the return does not restart it`() = runTest {
        val host = idleHost()
        host.play(PlayerLaunch.live("7"))
        testScheduler.runCurrent()
        host.toPreview()

        host.onActivityStopped(finishing = false)
        host.onStart()
        testScheduler.runCurrent()

        assertEquals(HostMode.Idle, host.mode)
        assertNull(host.engine)
        assertEquals(1, built.size)
    }

    @Test
    fun `a finishing stop leaves teardown to the destroy path`() = runTest {
        val host = idleHost()
        host.play(PlayerLaunch.live("7"))
        testScheduler.runCurrent()

        host.onActivityStopped(finishing = true)
        assertEquals(HostMode.Full, host.mode)

        host.release()
        assertNull(host.engine)
    }

    @Test
    fun `playing again after a stop builds a fresh engine at the live edge`() = runTest {
        val host = idleHost()
        host.play(PlayerLaunch.live("7"))
        testScheduler.runCurrent()
        built[0].currentPosition = 500_000L
        host.stopPlayback()
        testScheduler.runCurrent() // a stop and the next play are separate main-loop turns

        host.play(PlayerLaunch.live("7"))
        testScheduler.runCurrent()

        assertEquals(2, built.size)
        assertEquals(listOf(0L), built[1].startPositions)
    }

    // ---------------------------------------------------------------- #267 diagnostics

    private class Diagnostics {
        val dir: File = Files.createTempDirectory("htv-diag").toFile()
        var now = 1_700_000_000_000L
        val log = PlaybackEventLog(null, clock = { now }, redact = { it }, writer = Executor { it.run() })
        val store = CrashReportStore(File(dir, "playback-reports"))
        val reporter = PlaybackReporter(
            store = store,
            events = log,
            environment = { ReportEnvironment("1.1.0", 5, "debug", "abc", "Test TV", "14", 34, 42) },
            logSource = LogSource { null },
            clock = { now },
            executor = Executor { it.run() },
        )

        init {
            PlaybackDiagnostics.install(log, reporter)
        }

        fun close() {
            PlaybackDiagnostics.install(null, null)
            dir.deleteRecursively()
        }

        fun events(): List<String> = log.recent().map { it.text }
    }

    private fun withDiagnostics(block: (Diagnostics) -> Unit) {
        val d = Diagnostics()
        try {
            block(d)
        } finally {
            d.close()
        }
    }

    @Test
    fun `leaving full screen by the viewer's Back or a lifecycle stop saves no report`() = runTest {
        withDiagnostics { d ->
            val host = idleHost()
            host.backWhileWatching = BackWhileWatching.SHOW_CHANNELS
            host.play(PlayerLaunch.live("7"))
            testScheduler.runCurrent()

            host.onPlayerBack(PlaybackMode.Live, longPress = false) // Full -> Preview
            host.enterFull()
            host.onActivityStopped(finishing = false) // Full -> Idle, lifecycle

            assertEquals(0, d.store.count())
            assertTrue(d.events().any { it == "host mode Full -> Preview cause=user back" })
            assertTrue(d.events().any { it == "host mode Preview -> Full cause=user select" })
            assertTrue(d.events().any { it == "host mode Full -> Idle cause=lifecycle" })
            assertTrue(d.events().any { it.startsWith("playback start kind=LIVE id=7") })
        }
    }

    @Test
    fun `leaving full screen for any other reason saves a report`() = runTest {
        withDiagnostics { d ->
            val host = idleHost()
            host.play(PlayerLaunch.live("7"))
            testScheduler.runCurrent()

            host.stopPlayback() // no stated cause: not the viewer, not the lifecycle

            assertEquals(1, d.store.count())
            val text = d.store.list().single().file.readText()
            assertTrue(text.contains("Trigger: automatic (left full screen: other)"))
            assertTrue(text.contains("host mode Full -> Idle cause=other"))
        }
    }

    @Test
    fun `the retrying message and the offline card each ask for a report, within the rate limit`() = runTest {
        withDiagnostics { d ->
            val vm = PlayerViewModel(PlayerLaunch.live("7"), HostFakeRepository(), HostFakeHandle())
            val host = PlaybackHost(
                context = ApplicationProvider.getApplicationContext(),
                scope = backgroundScope,
                viewModel = vm,
                handle = PlayerHandleBridge(),
                isFinishing = { finishing },
                engineFactory = { url -> HostFakeEngine(url).also { built += it } },
            )
            host.attach()
            testScheduler.runCurrent()

            vm.onStreamError(null, 2001) // first failure: "Retrying…" and a re-prepare
            testScheduler.runCurrent()
            assertEquals(1, d.store.count())
            assertTrue(d.store.list().single().file.readText().contains("Trigger: automatic (retrying message shown)"))

            d.now += 1_000
            vm.onStreamError(null, 2001)
            vm.onStreamError(null, 2001) // third inside the window: offline
            testScheduler.runCurrent()
            // The second "Retrying…" was held by the rate limit. The offline ending is never limited:
            // it replaced the retry report of the same playback, so one file shows the final state.
            assertEquals(1, d.store.count())
            assertTrue(d.events().any { it == "ui state Offline" })
            assertTrue(d.events().any { it.startsWith("report skipped: rate limit") })
            val text = d.store.list().single().file.readText()
            assertTrue(text, text.contains("Trigger: automatic (playback ended offline)"))
            assertTrue(text.contains("ui state Offline"))
            assertTrue(text.contains("report automatic: retrying message shown"))

            // Past the episode window, a new failure of the same playback is a new file.
            d.now += PlaybackReporter.EPISODE_WINDOW_MILLIS + 1
            vm.retry()
            testScheduler.runCurrent()
            vm.onStreamError(null, 2001)
            testScheduler.runCurrent()
            assertEquals(2, d.store.count())
        }
    }

    @Test
    fun `a live stall retries at the live edge after ten seconds and ends offline at thirty`() = runTest {
        withDiagnostics { d ->
            val host = newHost(PlayerLaunch.live("7"))
            val vm = hostViewModel
            val engine = built.single()
            engine.playbackState = Player.STATE_BUFFERING
            host.refreshStallWatchdog()

            advanceTimeBy(9_999)
            runCurrent()
            assertNull(vm.message.value)
            assertTrue(engine.calls.none { it == "reconnectAtLiveEdge" })

            advanceTimeBy(1)
            runCurrent()
            assertEquals(PlayerViewModel.RETRYING_MESSAGE, vm.message.value)
            assertEquals(1, engine.calls.count { it == "reconnectAtLiveEdge" })
            assertTrue(d.events().any { it.startsWith("stall watchdog fired after ") && it.endsWith("ms") })
            assertTrue(d.store.list().single().file.readText().contains("Trigger: automatic (stalled 10s)"))

            // The retry buffers again: another ten seconds, the second retry.
            host.refreshStallWatchdog()
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(2, engine.calls.count { it == "reconnectAtLiveEdge" })
            assertTrue(vm.state.value is PlayerUiState.Ready)

            // The third timeout is the offline card, and the clock stays quiet after it.
            host.refreshStallWatchdog()
            advanceTimeBy(10_000)
            runCurrent()
            assertTrue(vm.state.value is PlayerUiState.Offline)
            host.refreshStallWatchdog()
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(2, engine.calls.count { it == "reconnectAtLiveEdge" })
        }
    }

    /** Drives a live channel through three watchdog timeouts to the offline card. */
    private fun TestScope.stallToOffline(host: PlaybackHost, engine: HostFakeEngine) {
        engine.playbackState = Player.STATE_BUFFERING
        repeat(3) {
            host.refreshStallWatchdog()
            advanceTimeBy(10_000)
            runCurrent()
        }
        assertTrue(hostViewModel.state.value is PlayerUiState.Offline)
    }

    @Test
    fun `the engine is stopped when the watchdog ends on the offline card`() = runTest {
        val host = newHost(PlayerLaunch.live("7"))
        val engine = built.single()
        assertTrue(engine.calls.none { it == "stop" })

        stallToOffline(host, engine)

        assertEquals(1, engine.calls.count { it == "stop" })
    }

    @Test
    fun `a late player error or a late ready after the offline card changes nothing`() = runTest {
        val host = newHost(PlayerLaunch.live("7"))
        val engine = built.single()
        stallToOffline(host, engine)
        val reconnects = engine.calls.count { it == "reconnectAtLiveEdge" }
        hostViewModel.clearMessage()

        // ExoPlayer's own error 2001 arrives well after the card, past the 30 s budget window.
        advanceTimeBy(60_000)
        hostViewModel.onStreamError(null, 2001)
        engine.playbackState = Player.STATE_READY
        host.refreshStallWatchdog()
        engine.playbackState = Player.STATE_BUFFERING
        host.refreshStallWatchdog()
        advanceTimeBy(60_000)
        runCurrent()

        assertTrue(hostViewModel.state.value is PlayerUiState.Offline)
        assertNull(hostViewModel.message.value)
        assertEquals(reconnects, engine.calls.count { it == "reconnectAtLiveEdge" })
    }

    @Test
    fun `try again after the offline card starts afresh with a fresh budget and a re-armed watchdog`() = runTest {
        val host = newHost(PlayerLaunch.live("7"))
        val engine = built.single()
        stallToOffline(host, engine)
        val reconnects = engine.calls.count { it == "reconnectAtLiveEdge" }

        hostViewModel.retry()
        runCurrent()
        assertTrue(hostViewModel.state.value is PlayerUiState.Ready)
        engine.playbackState = Player.STATE_BUFFERING
        host.refreshStallWatchdog()

        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(PlayerViewModel.RETRYING_MESSAGE, hostViewModel.message.value)
        assertEquals(reconnects + 1, engine.calls.count { it == "reconnectAtLiveEdge" })
        host.refreshStallWatchdog()
        advanceTimeBy(10_000)
        runCurrent()
        assertTrue("a fresh budget: two retries before the card", hostViewModel.state.value is PlayerUiState.Ready)
        host.refreshStallWatchdog()
        advanceTimeBy(10_000)
        runCurrent()
        assertTrue(hostViewModel.state.value is PlayerUiState.Offline)
    }

    @Test
    fun `the engine is stopped under the unsupported-format and redirect cards too`() = runTest {
        newHost(PlayerLaunch.live("7"))
        val engine = built.single()
        hostViewModel.onStreamError(null, androidx.media3.common.PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)
        runCurrent()
        assertTrue(hostViewModel.state.value is PlayerUiState.UnsupportedFormat)
        assertEquals(1, engine.calls.count { it == "stop" })
    }

    @Test
    fun `a stall that recovers inside ten seconds shows nothing`() = runTest {
        val host = newHost(PlayerLaunch.live("7"))
        val engine = built.single()
        engine.playbackState = Player.STATE_BUFFERING
        host.refreshStallWatchdog()
        advanceTimeBy(9_000)
        engine.playbackState = Player.STATE_READY
        host.refreshStallWatchdog()
        advanceTimeBy(60_000)
        runCurrent()

        assertNull(hostViewModel.message.value)
        assertTrue(engine.calls.none { it == "reconnectAtLiveEdge" })
    }

    @Test
    fun `paused playback never triggers the watchdog`() = runTest {
        val host = newHost(PlayerLaunch.live("7"))
        val engine = built.single()
        engine.playbackState = Player.STATE_BUFFERING
        engine.playWhenReady = false
        host.refreshStallWatchdog()
        advanceTimeBy(60_000)
        runCurrent()

        assertNull(hostViewModel.message.value)
        assertTrue(engine.calls.none { it == "reconnectAtLiveEdge" })
    }

    @Test
    fun `stop playback cancels a running watchdog`() = runTest {
        val host = newHost(PlayerLaunch.live("7"))
        val engine = built.single()
        engine.playbackState = Player.STATE_BUFFERING
        host.refreshStallWatchdog()
        advanceTimeBy(5_000)
        host.stopPlayback()
        advanceTimeBy(60_000)
        runCurrent()

        assertNull(hostViewModel.message.value)
        assertTrue(engine.calls.none { it == "reconnectAtLiveEdge" })
    }

    @Test
    fun `a zap while buffering gives the new channel its own full ten seconds`() = runTest {
        val host = newHost(PlayerLaunch.live("7"))
        val engine = built.single()
        engine.playbackState = Player.STATE_BUFFERING
        host.refreshStallWatchdog()
        advanceTimeBy(8_000)
        host.play(PlayerLaunch.live("8"))
        runCurrent()
        host.refreshStallWatchdog()
        advanceTimeBy(8_000)
        runCurrent()
        assertNull("no false retrying inside the new channel's ten seconds", hostViewModel.message.value)

        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(PlayerViewModel.RETRYING_MESSAGE, hostViewModel.message.value)
    }

    @Test
    fun `leaving full screen to the preview keeps watching, the preview is still live playback`() = runTest {
        val host = newHost(PlayerLaunch.live("7"))
        val engine = built.single()
        host.play(PlayerLaunch.live("7"))
        runCurrent()
        engine.playbackState = Player.STATE_BUFFERING
        host.refreshStallWatchdog()
        host.toPreview()
        advanceTimeBy(10_000)
        runCurrent()

        assertEquals(1, engine.calls.count { it == "reconnectAtLiveEdge" })
    }

    @Test
    fun `a live player error reconnects at the live edge and a movie error re-prepares in place`() = runTest {
        newHost(PlayerLaunch.live("7"))
        val liveEngine = built.last()
        hostViewModel.onStreamError(null, 2001)
        runCurrent()
        assertEquals(1, liveEngine.calls.count { it == "reconnectAtLiveEdge" })

        newHost(PlayerLaunch.movie("55"))
        val movieEngine = built.last()
        val before = movieEngine.calls.count { it == "prepare" }
        hostViewModel.onStreamError(null, 2001)
        runCurrent()
        assertTrue(movieEngine.calls.none { it == "reconnectAtLiveEdge" })
        assertEquals("the host asks the player itself to prepare", before, movieEngine.calls.count { it == "prepare" })
    }

    @Test
    fun `a stalled movie is never retried by the watchdog`() = runTest {
        val host = newHost(PlayerLaunch.movie("55"))
        val engine = built.single()
        engine.playbackState = Player.STATE_BUFFERING
        host.refreshStallWatchdog()
        advanceTimeBy(60_000)
        runCurrent()

        assertNull(hostViewModel.message.value)
        assertTrue(engine.calls.none { it == "reconnectAtLiveEdge" })
    }

    @Test
    fun `release on the destroy path clears the surface then releases`() = runTest {
        val host = newHost(PlayerLaunch.live("7"))
        finishing = true

        host.onStop() // finishing: defers to the destroy path
        assertEquals(listOf("setUrl", "prepare"), built[0].calls)

        host.release()
        assertEquals(listOf("setUrl", "prepare", "clearVideoSurface", "release"), built[0].calls)
        assertNull(host.engine)
    }
}

internal class HostFakeEngine(val url: String) : PlaybackEngine {
    val calls = mutableListOf<String>()
    val urls = mutableListOf<String>()
    val startPositions = mutableListOf<Long>()
    val seekedTo = mutableListOf<Long>()

    override var playWhenReady: Boolean = true
    override var currentPosition: Long = 0L
    override var playbackState: Int = Player.STATE_READY

    override fun setUrl(url: String, startPositionMillis: Long) {
        calls += "setUrl"
        urls += url
        startPositions += startPositionMillis
    }

    override fun seekTo(positionMillis: Long) {
        seekedTo += positionMillis
    }

    override fun prepare() {
        calls += "prepare"
    }

    override fun reconnectAtLiveEdge() {
        calls += "reconnectAtLiveEdge"
    }

    override fun stop() {
        calls += "stop"
    }

    override fun clearVideoSurface() {
        calls += "clearVideoSurface"
    }

    override fun release() {
        calls += "release"
    }
}

private class HostFakeRepository : PlayerRepository {
    override suspend fun connection() = PlayerConnection("panel.example", 8080, false, "u", "p")

    override suspend fun liveStream(id: String) = LiveStream(id = id, categoryId = "1", name = "Channel $id")

    override suspend fun vodStream(id: String) =
        VodStream(id = id, categoryId = "1", name = "Movie $id", containerExtension = "mkv")

    override suspend fun firstEpisode(seriesId: String): PlayerEpisode? = null

    override suspend fun allowedOutputFormats(): List<String> = listOf("m3u8", "ts")

    override suspend fun nowNext(epgChannelId: String, nowUtcMillis: Long): PlayerNowNext? = null

    override suspend fun isFavorite(streamId: String, streamType: StreamType) = false

    override suspend fun toggleFavorite(streamId: String, streamType: StreamType) = Unit
}

private class HostFakeHandle : PlayerHandle {
    override fun togglePlayPause() = Unit

    override fun seekBy(deltaMillis: Long) = Unit

    override fun prepare() = Unit
}
