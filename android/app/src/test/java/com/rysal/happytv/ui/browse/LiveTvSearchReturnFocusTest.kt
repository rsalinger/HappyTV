package com.rysal.happytv.ui.browse

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * #292: Back from a channel that Search opened (full screen from the start) lands real focus on a
 * visible row: the playing channel's row when it is listed, the first row otherwise.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class LiveTvSearchReturnFocusTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val mainDispatcher = UnconfinedTestDispatcher()
    private lateinit var db: HappyTvDatabase
    private var viewModel: BrowseViewModel? = null
    private var guideViewModel: GuideViewModel? = null
    private lateinit var playback: LivePlayback
    private var playingId: String? = null
    private var full by mutableStateOf(false)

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
                Category(id = "cat1", type = StreamType.LIVE, name = "Other"),
            ),
        )
        val small = (0 until 5).map { LiveStream(id = "s$it", categoryId = "cat0", num = 10 + it, name = "Small %03d".format(it)) }
        val other = (0 until 5).map { LiveStream(id = "o$it", categoryId = "cat1", num = 1000 + it, name = "Other %03d".format(it)) }
        db.liveStreamDao().replaceAll(small + other)
        db.favoriteDao().toggle("s0", StreamType.LIVE)
        db.favoriteDao().toggle("s1", StreamType.LIVE)
    }

    /** Live TV opens already in full screen, as a Search pick launches it; the list shows the favorites. */
    private fun startInFull(playing: String) {
        seed()
        playingId = playing
        full = true
        val vm = BrowseViewModel(
            categoryDao = db.categoryDao(),
            liveStreamDao = db.liveStreamDao(),
            favoriteDao = db.favoriteDao(),
            recentChannelDao = db.recentChannelDao(),
            hiddenChannelDao = db.hiddenChannelDao(),
            epgProgramDao = db.epgProgramDao(),
            xmltvMode = flowOf(false),
            clock = { 0L },
            liveTvPrefs = flowOf(LiveTvPrefs(openOn = LiveTvOpenOn.FAVORITES, keepCategoriesOpen = false, view = LiveTvView.LIST)),
        )
        viewModel = vm
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = vm as T
        }
        val gvm = testGuideViewModel(ApplicationProvider.getApplicationContext<Application>(), db)
        guideViewModel = gvm
        playback = LivePlayback(
            playingStreamIdProvider = { playingId },
            onPlayChannel = {},
            fullActiveProvider = { full },
            locate = { id ->
                val dao = db.liveStreamDao()
                dao.getById(id)?.let { ChannelLocation(it.categoryId, dao.rowsBefore(it.categoryId, it.num, it.name)) }
            },
        )
        compose.setContent {
            HappyTvTheme {
                HappyTvCanvas {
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
        compose.waitUntil(WAIT_MILLIS) { !vm.ui.value.isLoading }
        compose.waitForIdle()
    }

    private fun row(label: String): SemanticsMatcher = hasText(label, substring = true) and hasClickAction()

    private fun exists(m: SemanticsMatcher): Boolean = try {
        compose.onNode(m).assertExists(); true
    } catch (_: AssertionError) {
        false
    }

    private fun backOut() {
        compose.runOnIdle {
            full = false
            playback.requestRestore(playingId)
        }
        compose.waitForIdle()
    }

    private fun assertFocused(label: String) {
        val m = row(label).and(isFocused())
        compose.waitUntil(WAIT_MILLIS) { exists(m) }
        assertTrue("$label should hold focus", exists(m))
    }

    @Test
    fun `entry focus waits while the player is full screen`() {
        startInFull("o2")
        assertFalse("nothing took focus behind the player", exists(isFocused()))
        assertFalse("the rail was not fanned out", exists(row("Other")))
    }

    @Test
    fun `back to a search channel that is listed focuses its row`() {
        startInFull("s1")
        backOut()
        assertFocused("Small 001")
        assertFalse("the rail stays folded", exists(row("Other")))
    }

    @Test
    fun `back to a search channel in another category focuses the first row`() {
        startInFull("o2")
        backOut()
        assertFocused("Small 000")
    }

    @Test
    fun `back to a search channel in a hidden category focuses the first row`() {
        startInFull("zz-hidden")
        backOut()
        assertFocused("Small 000")
    }

    @Test
    fun `the target is the playing row when listed, else the first row`() {
        val ids = sequenceOf("a", "b", "c")
        assertEquals(BackFocusTarget.PlayingRow("b"), backFocusTarget("b", ids))
        assertEquals(BackFocusTarget.FirstRow, backFocusTarget("x", ids))
        assertEquals(BackFocusTarget.FirstRow, backFocusTarget(null, ids))
        assertEquals(BackFocusTarget.FirstRow, backFocusTarget("a", emptySequence()))
        assertTrue(entryFocusWaitsForBack(true))
        assertFalse(entryFocusWaitsForBack(false))
    }

    private companion object {
        const val WAIT_MILLIS = 10_000L
    }
}
