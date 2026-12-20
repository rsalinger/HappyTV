package com.rysal.happytv.ui.browse

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rysal.happytv.RoomTestTeardown
import com.rysal.happytv.data.HappyTvDatabase
import com.rysal.happytv.data.LiveTvOpenOn
import com.rysal.happytv.data.LiveTvView
import com.rysal.happytv.data.entity.Category
import com.rysal.happytv.data.entity.EpgProgram
import com.rysal.happytv.data.entity.LiveStream
import com.rysal.happytv.data.entity.StreamType
import com.rysal.happytv.ui.guide.GuideViewModel
import com.rysal.happytv.ui.theme.HappyTvCanvas
import com.rysal.happytv.ui.theme.HappyTvTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.coroutines.delay
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * #301 QA: in the guide, Back from a channel Search opened lands focus on that channel's row even when
 * the viewer had been in the target category before (a remembered row), the rows arrive late, or the
 * channel is deep. Focus anywhere else in the pane does not count as landed, and the guide's own
 * focus healing waits until it has.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class LiveTvSearchReturnGuideRaceTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val mainDispatcher = UnconfinedTestDispatcher()
    private lateinit var db: HappyTvDatabase
    private var viewModel: BrowseViewModel? = null
    private var guideViewModel: GuideViewModel? = null
    private lateinit var playback: LivePlayback
    private var playingId: String? = null
    private var searchPick: String? = null
    private var locateDelayMillis = 0L
    private var full by androidx.compose.runtime.mutableStateOf(false)
    private val now = FIXED_NOW
    private val minute = 60_000L

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Application>(), HappyTvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        RoomTestTeardown.shutDown(
            listOf(viewModel?.viewModelScope?.coroutineContext?.job, guideViewModel?.viewModelScope?.coroutineContext?.job),
            db,
        )
        Dispatchers.resetMain()
    }

    private fun seed() = runBlocking {
        db.categoryDao().replaceAll(
            StreamType.LIVE,
            listOf(
                Category(id = "cat0", type = StreamType.LIVE, name = "Small"),
                Category(id = "cat1", type = StreamType.LIVE, name = "Deep"),
                Category(id = "cat2", type = StreamType.LIVE, name = "Secret", isHidden = true),
            ),
        )
        val small = (0 until 5).map { LiveStream(id = "s$it", categoryId = "cat0", num = 10 + it, name = "Small %03d".format(it)) }
        val deep = (0 until 300).map { LiveStream(id = "d$it", categoryId = "cat1", num = 1000 + it, name = "Deep %03d".format(it)) }
        db.liveStreamDao().replaceAll(small + deep + LiveStream(id = "h0", categoryId = "cat2", num = 2000, name = "Secret 000"))
        db.favoriteDao().toggle("s0", StreamType.LIVE)
        db.epgProgramDao().replaceAll(
            (small + deep).map {
                EpgProgram(channelId = it.id, title = "Show ${it.id}", startUtcMillis = now - 10 * minute, endUtcMillis = now + 50 * minute)
            },
        )
    }

    private fun start() {
        seed()
        val vm = BrowseViewModel(
            categoryDao = db.categoryDao(),
            liveStreamDao = db.liveStreamDao(),
            favoriteDao = db.favoriteDao(),
            recentChannelDao = db.recentChannelDao(),
            hiddenChannelDao = db.hiddenChannelDao(),
            epgProgramDao = db.epgProgramDao(),
            xmltvMode = flowOf(false),
            clock = { now },
            liveTvPrefs = flowOf(LiveTvPrefs(openOn = LiveTvOpenOn.FAVORITES, keepCategoriesOpen = false, view = LiveTvView.GUIDE)),
        )
        viewModel = vm
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = vm as T
        }
        val gvm = testGuideViewModel(ApplicationProvider.getApplicationContext<Application>(), db) { now }
        guideViewModel = gvm
        playback = LivePlayback(
            playingStreamIdProvider = { playingId },
            onPlayChannel = {},
            fullActiveProvider = { full },
            locate = { id ->
                delay(locateDelayMillis)
                val dao = db.liveStreamDao()
                dao.getById(id)?.let { ChannelLocation(it.categoryId, dao.rowsBefore(it.categoryId, it.num, it.name)) }
            },
            searchPickProvider = { searchPick },
            clearSearchPick = { searchPick = null },
        )
        compose.setContent {
            HappyTvTheme {
                HappyTvCanvas {
                    androidx.compose.foundation.layout.Box(
                        modifier = Modifier.focusProperties { canFocus = !full },
                    ) {
                        LiveTvScreen(
                            viewModelFactory = factory,
                            guideViewModelFactory = factoryOf(gvm),
                            onBack = {},
                            onPlayChannel = {},
                            playback = playback,
                        )
                    }
                }
            }
        }
        compose.waitUntil(WAIT_MILLIS) { !vm.ui.value.isLoading }
        compose.waitForIdle()
    }

    private fun cell(label: String): SemanticsMatcher = hasText(label, substring = true) and hasClickAction()

    private fun exists(m: SemanticsMatcher): Boolean = compose.onAllNodes(m).fetchSemanticsNodes().isNotEmpty()

    private fun awaitFocus(m: SemanticsMatcher, what: String) {
        try {
            compose.waitUntil(WAIT_MILLIS) { exists(m.and(isFocused())) }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            val now = compose.onAllNodes(isFocused()).fetchSemanticsNodes().map { it.config.toString() }
            throw AssertionError("$what should hold focus; focused now: $now")
        }
    }

    private fun focus(m: SemanticsMatcher) {
        compose.waitUntil(WAIT_MILLIS) { exists(m) }
        compose.onAllNodes(m)[0].performSemanticsAction(SemanticsActions.RequestFocus) { it?.invoke() }
        awaitFocus(m, "the requested node")
    }

    private fun press(key: Key) {
        compose.onNode(isFocused()).performKeyInput { pressKey(key) }
        compose.waitForIdle()
    }

    /** Visit Deep (the rail's OK), rest the D-pad on one of its rows, then leave it for Small. */
    private fun visitDeepThenLeaveIt() {
        compose.waitUntil(WAIT_MILLIS) { exists(cell("Small 000")) }
        focus(cell("Small 000"))
        press(Key.DirectionLeft)
        compose.waitUntil(WAIT_MILLIS) { exists(cell("Deep")) }
        focus(cell("Deep").and(hasText("300", substring = true)))
        press(Key.DirectionCenter)
        compose.waitUntil(WAIT_MILLIS) { exists(cell("Deep 000")) }
        focus(cell("Deep 003"))
        press(Key.DirectionLeft)
        compose.waitUntil(WAIT_MILLIS) { exists(cell("Small")) }
        focus(cell("Small").and(hasText("5", substring = true)))
        press(Key.DirectionCenter)
        compose.waitUntil(WAIT_MILLIS) { exists(cell("Small 000")) }
        focus(cell("Small 002"))
    }

    private fun searchPickAndBack(id: String) {
        playingId = id
        searchPick = id
        compose.runOnIdle { full = true }
        compose.waitForIdle()
        compose.runOnIdle {
            full = false
            playback.requestRestore(id)
        }
        compose.waitForIdle()
    }

    @Test
    fun `a row remembered in the target category does not win over the picked channel`() {
        start()
        visitDeepThenLeaveIt()
        searchPickAndBack("d262")
        awaitFocus(cell("Deep 262"), "the picked channel's cell")
        // The first D-pad press moves from the picked channel, not from the remembered row.
        press(Key.DirectionDown)
        awaitFocus(cell("Show d263"), "the program on the row below the picked channel")
    }

    @Test
    fun `the picked channel is shallow and the remembered row deep`() {
        start()
        visitDeepThenLeaveIt()
        searchPickAndBack("d1")
        awaitFocus(cell("Deep 001"), "the picked channel's cell")
        press(Key.DirectionDown)
        awaitFocus((hasText("Show d2") and hasClickAction()), "the program on the row below the picked channel")
    }

    @Test
    fun `a slow lookup does not send focus to the first row`() {
        start()
        visitDeepThenLeaveIt()
        locateDelayMillis = 2_500
        searchPickAndBack("d262")
        assertTrue("the restore holds the screen's own focus healing", playback.restoreSettling)
        awaitFocus(cell("Deep 262"), "the picked channel's cell")
        assertFalse("settled once the row has focus", compose.runOnIdle { playback.restoreSettling })
    }

    @Test
    fun `a zap after the pick returns to the playing channel, deep, not the first row`() {
        start()
        visitDeepThenLeaveIt()
        searchPick = "d280"
        playingId = "d280"
        compose.runOnIdle { full = true }
        compose.waitForIdle()
        // Channel up in full screen: any play clears the pick and marks the Back as a jump to the playing channel.
        compose.runOnIdle {
            playingId = "d281"
            searchPick = null
            playback.jumpToPlayingOnBack = true
        }
        compose.runOnIdle {
            full = false
            playback.requestRestore("d281")
        }
        compose.waitForIdle()
        awaitFocus(cell("Deep 281"), "the playing channel's cell")
        press(Key.DirectionDown)
        awaitFocus(cell("Show d282"), "the program below the playing channel")
    }

    @Test
    fun `a hidden category pick returns to the row that had focus before the search`() {
        start()
        runBlocking { db.favoriteDao().toggle("s3", StreamType.LIVE); db.favoriteDao().toggle("s4", StreamType.LIVE) }
        compose.waitUntil(WAIT_MILLIS) { exists(cell("Small 004")) }
        focus(cell("Small 004"))
        searchPickAndBack("h0")
        awaitFocus(cell("Small 004"), "the row that had focus before the search")
        assertTrue(compose.runOnIdle { viewModel!!.ui.value.selectedSelection } == LiveCategorySelection.Favorites)
    }

    @Test
    fun `a hidden category pick with nothing focused before takes the first row`() {
        start()
        searchPickAndBack("h0")
        awaitFocus(cell("Small 000"), "the first row")
    }

    companion object {
        const val WAIT_MILLIS = 20_000L

        /** A fixed local time, so the guide window and the seeded programs never depend on when the test runs. */
        val FIXED_NOW: Long = java.time.LocalDateTime.of(2026, 12, 18, 10, 15)
            .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
    }
}
