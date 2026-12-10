package com.rysal.happytv.crash

import com.rysal.happytv.security.ChannelLogoGuard
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** #267: automatic and manual playback reports: content, rate limit, keeping the newest few, redaction. */
class PlaybackReporterTest {

    private lateinit var dir: File
    private lateinit var store: CrashReportStore
    private lateinit var log: PlaybackEventLog
    private var now = 1_700_000_000_000L
    private var logcat: List<String>? = listOf("11-16 19:00:01.000 42 42 I PlayerF48: onPlaybackStateChanged: STATE_READY")

    private val host = "provider.example.test"
    private val user = "alice77"
    private val pass = "hunter2pass"
    private val redact: (String) -> String = { ReportRedactor.redact(it, listOf(user, pass), host) }
    private val direct = Executor { it.run() }

    private val env = ReportEnvironment("1.1.0", 5, "release", "abc1234", "Acme Stick", "14", 34, 4242)

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("htv-reports").toFile()
        store = CrashReportStore(File(dir, "playback-reports"), maxReports = 3, redact = redact)
        log = PlaybackEventLog(null, clock = { now }, redact = redact, writer = direct)
        // What the credential store sets in production, so the report's own redaction pass knows them.
        ChannelLogoGuard.update(user, pass)
        ReportRedactor.knownHost = host
    }

    @After
    fun tearDown() {
        ChannelLogoGuard.update(null, null)
        ReportRedactor.knownHost = null
        dir.deleteRecursively()
    }

    private fun reporter(gap: Long = 180_000L, source: LogSource = LogSource { logcat }) =
        PlaybackReporter(store, log, { env }, source, { now }, gap, direct)

    private fun newest() = store.list().first().file.readText()

    @Test
    fun `a manual report holds the header, the events and the log lines`() {
        log.log("playback start kind=LIVE id=7 mode=Live")
        now += 500
        log.log("state READY")
        var saved: Boolean? = null

        reporter().saveManual { saved = it }

        assertEquals(true, saved)
        val text = newest()
        assertTrue(text.startsWith("HappyTV playback report"))
        assertTrue(text.contains("App version: 1.1.0 (5)"))
        assertTrue(text.contains("Build type: release"))
        assertTrue(text.contains("Device: Acme Stick"))
        assertTrue(text.contains("Trigger: manual (Back held for 3 seconds)"))
        assertTrue(text.contains("playback start kind=LIVE id=7 mode=Live"))
        assertTrue(text.contains("state READY"))
        assertTrue(text.contains("report manual: Back held"))
        assertTrue(text.contains("PlayerF48: onPlaybackStateChanged: STATE_READY"))
        assertEquals(ReportKind.PLAYBACK, store.list().single().kind)
    }

    @Test
    fun `an automatic report says why`() {
        assertTrue(reporter().saveAuto("playback ended offline"))
        assertTrue(newest().contains("Trigger: automatic (playback ended offline)"))
    }

    @Test
    fun `the rate limit applies to the retrying trigger only, and a manual report is never limited`() {
        val r = reporter(gap = 180_000L)
        assertTrue(r.saveAuto("retrying message shown"))
        now += 60_000
        assertFalse("a second retrying inside the gap", r.saveAuto("retrying message shown"))
        assertEquals(1, store.count())
        assertTrue(log.recent().any { it.text.startsWith("report skipped: rate limit") })

        now += 1
        r.saveManual { }
        assertEquals(2, store.count())

        now += 180_000
        assertTrue("after the gap", r.saveAuto("retrying message shown"))
    }

    @Test
    fun `an ending is always written and replaces the retry report of the same playback`() {
        val r = reporter(gap = 180_000L)
        r.startEpisode()
        assertTrue(r.saveAuto("retrying message shown"))
        log.log("retry outcome=failed")
        now += 10_000
        // Inside the rate limit window, but an ending is not limited.
        assertTrue(r.saveAuto("playback ended offline", AutoKind.Ending))

        val reports = store.list()
        assertEquals("replaced, not added", 1, reports.size)
        val text = reports.single().file.readText()
        assertTrue(text.contains("Trigger: automatic (playback ended offline)"))
        assertTrue("it still shows the earlier steps", text.contains("report automatic: retrying message shown"))
        assertTrue(text.contains("retry outcome=failed"))
    }

    @Test
    fun `an ending of a different playback, or long after, is a new file`() {
        val r = reporter(gap = 180_000L)
        r.startEpisode()
        r.saveAuto("retrying message shown")
        now += 1_000
        r.startEpisode() // a zap
        r.saveAuto("playback ended offline", AutoKind.Ending)
        assertEquals(2, store.count())

        now += PlaybackReporter.EPISODE_WINDOW_MILLIS + 1
        r.saveAuto("stalled 20s", AutoKind.Ending)
        assertEquals("past the episode window", 3, store.count())
    }

    @Test
    fun `a stalled report is always written`() {
        val r = reporter(gap = 180_000L)
        r.startEpisode()
        r.saveAuto("retrying message shown")
        now += 1_000
        assertTrue(r.saveAuto("stalled 20s", AutoKind.Ending))
        assertTrue(store.list().single().file.readText().contains("Trigger: automatic (stalled 20s)"))
    }

    @Test
    fun `the last automatic report time survives a restart`() {
        reporter(gap = 180_000L).saveAuto("retrying message shown")
        now += 30_000
        // A new process: a new reporter on the same folder.
        val restarted = reporter(gap = 180_000L)
        assertFalse("the limit was not reset by the restart", restarted.saveAuto("retrying message shown"))
        now += 180_000
        assertTrue(restarted.saveAuto("retrying message shown"))
        assertTrue("the marker is not a report", store.list().all { it.file.name.endsWith(".txt") })
    }

    @Test
    fun `the newest few reports are kept`() {
        val r = reporter(gap = 0L)
        for (i in 1..6) {
            now += 1_000
            r.startEpisode()
            r.saveAuto("reason $i")
        }
        val kept = store.list()
        assertEquals(3, kept.size)
        assertTrue(kept.first().file.readText().contains("reason 6"))
        assertTrue(kept.last().file.readText().contains("reason 4"))
    }

    @Test
    fun `no report holds the host, the credentials or a stream address`() {
        log.log("player error code=2001 msg=Unable to connect to http://$host:8080/live/$user/$pass/1234.m3u8?token=zzz9")
        logcat = listOf(
            "11-16 19:00:02.000 42 42 W PlayerF48: failed http://$host:8080/movie/$user/$pass/55.mkv",
            "11-16 19:00:03.000 42 42 W Net: password=$pass for $user at $host",
        )
        val r = reporter(gap = 0L)
        r.saveAuto("retrying message shown")
        r.saveManual { }

        for (report in store.list()) {
            val text = report.file.readText()
            // True or false only: the text is never printed.
            assertFalse("host in ${report.file.name}", text.contains(host))
            assertFalse("user in ${report.file.name}", text.contains(user))
            assertFalse("password in ${report.file.name}", text.contains(pass))
            assertFalse("token in ${report.file.name}", text.contains("zzz9"))
            assertFalse("port in ${report.file.name}", text.contains(":8080"))
            assertFalse("stream path in ${report.file.name}", Regex("""/(live|movie|series)/[^/\s]+/[^/\s]+/""").containsMatchIn(text.replace("/***/***", "")))
        }
    }

    @Test
    fun `log lines that carry a name or title are left out`() {
        logcat = listOf(
            "11-16 19:00:01.000 42 42 I PlayerF48: loadLive: found stream id=7 num=1 tvArchive=0",
            "11-16 19:00:02.000 42 42 I PlayerF48: loadLive: found stream id=7 name=Northbay News num=1",
            "11-16 19:00:03.000 42 42 E Poster: failed name=Some Movie url=https://x.example/a.jpg",
            "11-16 19:00:04.000 42 42 I PlayerF48: title=Some Show",
            "11-16 19:00:05.000 42 42 I PlayerF48: found stream id=7 tvArchive=0 epgChannelId=northbaynews.us",
            "11-16 19:00:06.000 42 42 I PlayerF48: querying nowNext for epgChannelId=northbaynews.us",
        )
        reporter().saveManual { }
        val text = newest()
        assertTrue(text.contains("loadLive: found stream id=7 num=1"))
        assertFalse(text.contains("Northbay News"))
        assertFalse(text.contains("Some Movie"))
        assertFalse(text.contains("Some Show"))
        assertFalse("an EPG id is name-like", text.contains("northbaynews"))
    }

    @Test
    fun `a report is still saved when the log is unavailable or throws`() {
        reporter(source = LogSource { null }).saveManual { }
        assertTrue(newest().contains("Recent log lines: not available"))

        reporter(source = LogSource { error("logcat failed") }).saveManual { }
        assertEquals(2, store.count())
    }

    @Test
    fun `a failed write is reported to the caller and does not throw`() {
        val blocker = File(dir, "blocked").also { it.writeText("a file, not a folder") }
        val broken = PlaybackReporter(
            CrashReportStore(File(blocker, "reports")), log, { env }, LogSource { logcat }, { now }, 0L, direct,
        )
        var saved: Boolean? = null
        broken.saveManual { saved = it }
        assertEquals(false, saved)
    }

    @Test
    fun `an executor that refuses work reports failure`() {
        val refusing = PlaybackReporter(store, log, { env }, LogSource { logcat }, { now }, 0L, Executor { throw IllegalStateException("shut down") })
        var saved: Boolean? = null
        refusing.saveManual { saved = it }
        assertEquals(false, saved)
    }

    @Test
    fun `the diagnostics object is inert until installed`() {
        PlaybackDiagnostics.install(null, null)
        PlaybackDiagnostics.event("nothing happens")
        PlaybackDiagnostics.autoReport("nothing happens")
        var saved: Boolean? = null
        PlaybackDiagnostics.saveManual { saved = it }
        assertEquals(false, saved)
    }
}
