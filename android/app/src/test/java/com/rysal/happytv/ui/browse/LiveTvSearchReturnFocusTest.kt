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
    private var searchPick: String? = null
    private val now = LiveTvSearchReturnGuideRaceTest.FIXED_NOW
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
                Category(id = "cat2", type = StreamType.LIVE, name = "Secret", isHidden = true),
            ),
        )
        val small = (0 until 5).map { LiveStream(id = "s$it", categoryId = "cat0", num = 10 + it, name = "Small %03d".format(it)) }
        val other = (0 until 5).map { LiveStream(id = "o$it", categoryId = "cat1", num = 1000 + it, name = "Other %03d".format(it)) }
        val extra = listOf(
            LiveStream(id = "h0", categoryId = "cat2", num = 2000, name = "Secret 000"),
            LiveStream(id = "n0", categoryId = "gone", num = 3000, name = "Orphan 000"),
        )
        db.liveStreamDao().replaceAll(small + other + extra)
        db.hiddenChannelDao().toggle("o3", StreamType.LIVE)
        db.epgProgramDao().replaceAll(
            (small + other).map {
                EpgProgram(channelId = it.id, title = "Show ${it.id}", startUtcMillis = now - 10 * MINUTE, endUtcMillis = now + 20 * MINUTE)
            },
        )
        db.favoriteDao().toggle("s0", StreamType.LIVE)
        db.favoriteDao().toggle("s1", StreamType.LIVE)
    }

    /** Live TV opens already in full screen, as a Search pick launches it; the list shows the favorites. */
    private fun startInFull(playing: String, fromSearch: Boolean = true, view: LiveTvView = LiveTvView.LIST) {
        seed()
        playingId = playing
        searchPick = if (fromSearch) playing else null
        full = true
        val vm = BrowseViewModel(
            categoryDao = db.categoryDao(),
            liveStreamDao = db.liveStreamDao(),
            favoriteDao = db.favoriteDao(),
            recentChannelDao = db.recentChannelDao(),
            hiddenChannelDao = db.hiddenChannelDao(),
            epgProgramDao = db.epgProgramDao(),
            xmltvMode = flowOf(false),
            clock = { now },
            liveTvPrefs = flowOf(LiveTvPrefs(openOn = LiveTvOpenOn.FAVORITES, keepCategoriesOpen = false, view = view)),
        )
        viewModel = vm
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = vm as T
        }
        val gvm = testGuideViewModel(ApplicationProvider.getApplicationContext<Application>(), db, now = { now })
        guideViewModel = gvm
        playback = LivePlayback(
            playingStreamIdProvider = { playingId },
            onPlayChannel = {},
            fullActiveProvider = { full },
            locate = { id ->
                val dao = db.liveStreamDao()
                dao.getById(id)?.let {
                    ChannelLocation(
                        it.categoryId,
                        dao.rowsBefore(it.categoryId, it.num, it.name),
                        hidden = db.hiddenChannelDao().isHidden(id, StreamType.LIVE),
                    )
                }
            },
            searchPickProvider = { searchPick },
            clearSearchPick = { searchPick = null },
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
    fun `back to a search channel in another category shows that category and focuses its row`() {
        startInFull("o2")
        backOut()
        assertFocused("Other 002")
        assertFalse("the rail stays folded", exists(row("Small")))
        assertTrue("the rail selection follows", compose.runOnIdle { viewModel!!.ui.value.selectedSelection } ==
            LiveCategorySelection.Category("cat1", "Other"))
    }

    @Test
    fun `back to a search channel in another category in the guide view focuses its row`() {
        startInFull("o2", view = LiveTvView.GUIDE)
        backOut()
        compose.waitUntil(WAIT_MILLIS) {
            compose.runOnIdle { viewModel!!.ui.value.selectedSelection } == LiveCategorySelection.Category("cat1", "Other")
        }
        val m = isFocused() and hasText("Other 002", substring = true)
        compose.waitUntil(WAIT_MILLIS) { exists(m) }
        assertTrue("the channel's guide row holds focus", exists(m))
    }

    @Test
    fun `back to a search channel in a hidden category keeps the list and focuses the first row`() {
        startInFull("h0")
        backOut()
        assertFocused("Small 000")
        assertTrue(compose.runOnIdle { viewModel!!.ui.value.selectedSelection } == LiveCategorySelection.Favorites)
    }

    @Test
    fun `back to a hidden search channel keeps the list and focuses the first row`() {
        startInFull("o3")
        backOut()
        assertFocused("Small 000")
        assertTrue(compose.runOnIdle { viewModel!!.ui.value.selectedSelection } == LiveCategorySelection.Favorites)
    }

    @Test
    fun `back to a search channel with no listed category keeps the list and focuses the first row`() {
        startInFull("n0")
        backOut()
        assertFocused("Small 000")
        assertTrue(compose.runOnIdle { viewModel!!.ui.value.selectedSelection } == LiveCategorySelection.Favorites)
    }

    @Test
    fun `back from a channel not opened by search keeps the list and focuses the first row`() {
        startInFull("o2", fromSearch = false)
        backOut()
        assertFocused("Small 000")
        assertTrue(compose.runOnIdle { viewModel!!.ui.value.selectedSelection } == LiveCategorySelection.Favorites)
    }

    @Test
    fun `the search return category is the channel's own visible category`() {
        val other = LiveCategorySelection.Category("cat1", "Other")
        val rail = listOf<LiveCategoryItem>(
            LiveCategoryItem.Pinned("fav", "Favorites", 2, PinnedIconKind.STAR, true, LiveCategorySelection.Favorites),
            LiveCategoryItem.ProviderCategory("cat1", "Other", 5, false, other),
        )
        assertEquals(other, searchReturnCategory(false, ChannelLocation("cat1", 2), rail))
        assertEquals(null, searchReturnCategory(true, ChannelLocation("cat1", 2), rail))
        assertEquals(null, searchReturnCategory(false, ChannelLocation("cat1", 2, hidden = true), rail))
        assertEquals(null, searchReturnCategory(false, ChannelLocation("cat2", 0), rail))
        assertEquals(null, searchReturnCategory(false, null, rail))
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
        const val MINUTE = 60_000L
    }
}
