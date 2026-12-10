package com.rysal.happytv.ui.feedback

import android.app.Application
import android.view.KeyEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rysal.happytv.crash.CrashReportStore
import com.rysal.happytv.crash.LogSource
import com.rysal.happytv.crash.PlaybackDiagnostics
import com.rysal.happytv.crash.PlaybackEventLog
import com.rysal.happytv.crash.PlaybackReporter
import com.rysal.happytv.crash.ReportEnvironment
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * #267 end to end, without a device: the window callback the installer puts on an activity, the real
 * main-looper timer, the report file and the "Report saved" line.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class BackHoldInstallerTest {

    private lateinit var dir: File
    private lateinit var store: CrashReportStore

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("htv-backhold").toFile()
        store = CrashReportStore(File(dir, "playback-reports"))
        val log = PlaybackEventLog(null, redact = { it }, writer = Executor { it.run() })
        val reporter = PlaybackReporter(
            store = store,
            events = log,
            environment = { ReportEnvironment("1.1.0", 5, "debug", "abc", "Test TV", "14", 34, 42) },
            logSource = LogSource { null },
            executor = Executor { it.run() },
        )
        PlaybackDiagnostics.install(log, reporter)
    }

    @After
    fun tearDown() {
        PlaybackDiagnostics.install(null, null)
        dir.deleteRecursively()
    }

    private fun activity(): ComponentActivity {
        val a = Robolectric.buildActivity(ComponentActivity::class.java).create().start().resume().visible().get()
        a.setContentView(FrameLayout(a))
        BackHoldInstaller.onActivityCreated(a, null)
        return a
    }

    /** The key events that got past the installer to the activity's own callback. */
    private val reachedActivity = mutableListOf<Int>()

    /**
     * Key events go through the wrapper the installer puts on the window, wrapped around a recording
     * stand-in for the activity so a test can see what was swallowed.
     */
    private val wrappers = HashMap<ComponentActivity, android.view.Window.Callback>()

    private fun key(a: ComponentActivity, action: Int, repeat: Int, down: Long, at: Long): Boolean {
        val wrapper = wrappers.getOrPut(a) {
            val recording = java.lang.reflect.Proxy.newProxyInstance(
                javaClass.classLoader,
                arrayOf(android.view.Window.Callback::class.java),
            ) { _, method, args ->
                if (method.name == "dispatchKeyEvent") reachedActivity += (args[0] as KeyEvent).action
                if (method.returnType == java.lang.Boolean.TYPE) false else null
            } as android.view.Window.Callback
            BackHoldWindowCallback(recording, BackHoldInstaller.controllerFor(a))
        }
        return wrapper.dispatchKeyEvent(KeyEvent(down, at, action, KeyEvent.KEYCODE_BACK, repeat))
    }

    private fun line(a: ComponentActivity): String? {
        val content = a.findViewById<ViewGroup>(android.R.id.content)
        return (0 until content.childCount).map { content.getChildAt(it) }
            .filterIsInstance<TextView>().firstOrNull { it.tag == "htv-transient-line" }?.text?.toString()
    }

    @Test
    fun `holding Back for 3 seconds writes a report, shows the line and swallows the release`() {
        val a = activity()
        assertTrue("held back from the screen", key(a, KeyEvent.ACTION_DOWN, 0, 1_000, 1_000))
        shadowOf(android.os.Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)

        assertEquals(1, store.count())
        assertEquals("Report saved", line(a))
        assertTrue("the release is not a Back", key(a, KeyEvent.ACTION_UP, 0, 1_000, 4_100))
        assertEquals("nothing of the hold reached the screen", emptyList<Int>(), reachedActivity)

        // The line goes away by itself.
        shadowOf(android.os.Looper.getMainLooper()).idleFor(4, TimeUnit.SECONDS)
        assertEquals(null, line(a))
    }

    @Test
    fun `losing window focus mid-hold neither replays nor reports and swallows the release`() {
        val a = activity()
        key(a, KeyEvent.ACTION_DOWN, 0, 1_000, 1_000)
        key(a, KeyEvent.ACTION_DOWN, 1, 1_000, 1_600)
        wrappers.getValue(a).onWindowFocusChanged(false)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS)
        assertEquals(0, store.count())
        assertEquals(null, line(a))
        assertTrue(key(a, KeyEvent.ACTION_UP, 0, 1_000, 6_000))
        assertEquals("nothing replayed", emptyList<Int>(), reachedActivity)
    }

    @Test
    fun `pausing the activity mid-hold neither replays nor reports`() {
        val a = activity()
        key(a, KeyEvent.ACTION_DOWN, 0, 1_000, 1_000)
        BackHoldInstaller.onActivityPaused(a)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS)
        assertEquals(0, store.count())
        assertTrue(key(a, KeyEvent.ACTION_UP, 0, 1_000, 6_000))
        assertEquals(emptyList<Int>(), reachedActivity)
    }

    @Test
    fun `the replayed short Back is not intercepted again`() {
        val a = activity()
        key(a, KeyEvent.ACTION_DOWN, 0, 1_000, 1_000)
        key(a, KeyEvent.ACTION_UP, 0, 1_000, 1_100)
        // Delivered once, straight to the activity: if the replay came back through the controller it
        // would start a 3 second timer and report.
        assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), reachedActivity)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS)
        assertEquals(0, store.count())
    }

    @Test
    fun `the pill says saving report at 3 seconds and the result replaces it`() {
        val queued = mutableListOf<Runnable>()
        val log = PlaybackEventLog(null, redact = { it }, writer = Executor { it.run() })
        PlaybackDiagnostics.install(
            log,
            PlaybackReporter(
                store, log, { ReportEnvironment("1.1.0", 5, "debug", "abc", "Test TV", "14", 34, 42) },
                LogSource { null }, executor = Executor { queued += it },
            ),
        )
        val a = activity()
        key(a, KeyEvent.ACTION_DOWN, 0, 1_000, 1_000)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
        assertEquals("Saving report…", line(a))

        queued.forEach { it.run() }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("Report saved", line(a))
    }

    @Test
    fun `a short press is replayed on release`() {
        val a = activity()
        assertTrue("held back until the release", key(a, KeyEvent.ACTION_DOWN, 0, 1_000, 1_000))
        shadowOf(android.os.Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        assertTrue(key(a, KeyEvent.ACTION_UP, 0, 1_000, 1_100))
        assertEquals("the short Back is replayed on release", listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), reachedActivity)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS)
        assertEquals(0, store.count())
        assertEquals(null, line(a))
    }

    @Test
    fun `when the report cannot be saved the line says so`() {
        // A store whose folder cannot be made.
        val blocker = File(dir, "blocked").also { it.writeText("a file") }
        val log = PlaybackEventLog(null, redact = { it }, writer = Executor { it.run() })
        PlaybackDiagnostics.install(
            log,
            PlaybackReporter(
                CrashReportStore(File(blocker, "reports")), log,
                { ReportEnvironment("1.1.0", 5, "debug", "abc", "Test TV", "14", 34, 42) },
                LogSource { null }, executor = Executor { it.run() },
            ),
        )
        val a = activity()
        key(a, KeyEvent.ACTION_DOWN, 0, 1_000, 1_000)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
        assertEquals("Report not saved", line(a))
    }

    @Test
    fun `installing twice does not wrap the callback twice`() {
        val a = activity()
        val first = a.window.callback
        assertTrue("the activity's window callback is the wrapper", first is BackHoldWindowCallback)
        BackHoldInstaller.onActivityCreated(a, null)
        assertTrue(first === a.window.callback)
    }

    @Test
    fun `a second report line replaces the first`() {
        val a = activity()
        TransientLine.show(a, "Report saved")
        TransientLine.show(a, "Report not saved")
        val content = a.findViewById<ViewGroup>(android.R.id.content)
        val lines = (0 until content.childCount).map { content.getChildAt(it) }
            .filterIsInstance<TextView>().filter { it.tag == "htv-transient-line" }
        assertEquals(listOf("Report not saved"), lines.map { it.text.toString() })
    }
}
