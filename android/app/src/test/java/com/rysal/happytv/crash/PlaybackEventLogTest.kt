package com.rysal.happytv.crash

import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** #267: the playback event log's bounds, persistence and redaction. */
class PlaybackEventLogTest {

    private lateinit var dir: File
    private lateinit var file: File
    private var now = 1_700_000_000_000L
    private val direct = Executor { it.run() }

    private val host = "provider.example.test"
    private val user = "alice77"
    private val pass = "hunter2pass"
    private val redact: (String) -> String = { ReportRedactor.redact(it, listOf(user, pass), host) }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("htv-events").toFile()
        file = File(File(dir, "playback-log"), "events.log")
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun newLog(
        maxEvents: Int = 1_000,
        maxAge: Long = 3_600_000L,
        maxBytes: Long = 192 * 1024L,
        target: File? = file,
    ) = PlaybackEventLog(target, maxEvents, maxAge, maxBytes, clock = { now }, redact = redact, writer = direct)

    @Test
    fun `events keep their order and time`() {
        val log = newLog()
        log.log("one")
        now += 250
        log.log("two")
        assertEquals(listOf("one", "two"), log.recent().map { it.text })
        assertEquals(250L, log.recent()[1].timeMillis - log.recent()[0].timeMillis)
    }

    @Test
    fun `the count is bounded and the oldest events go first`() {
        val log = newLog(maxEvents = 5)
        for (i in 1..12) {
            log.log("event $i")
            now += 10
        }
        assertEquals((8..12).map { "event $it" }, log.recent().map { it.text })
    }

    @Test
    fun `events older than the age limit are dropped`() {
        val log = newLog(maxAge = 60_000)
        log.log("old")
        now += 30_000
        log.log("middle")
        now += 40_000 // old is 70 s old, middle 40 s
        log.log("new")
        assertEquals(listOf("middle", "new"), log.recent().map { it.text })
    }

    @Test
    fun `the file is bounded and is rewritten from the newest events past the size limit`() {
        val log = newLog(maxEvents = 50, maxBytes = 2_000)
        for (i in 1..400) {
            log.log("event number $i with some padding text")
            now += 5
        }
        assertTrue("file stays near the limit", file.length() < 2_000 + 200)
        val lines = file.readLines()
        assertTrue(lines.isNotEmpty())
        // The newest event is always there, and nothing is out of order.
        assertTrue(lines.last().endsWith("event number 400 with some padding text"))
        val numbers = lines.map { it.substringAfter("event number ").substringBefore(' ').toInt() }
        assertEquals(numbers.sorted(), numbers)
    }

    @Test
    fun `events survive a new process`() {
        val first = newLog()
        first.log("before the process died")
        now += 1_000
        first.log("and this too")

        now += 5_000
        val second = newLog()
        assertEquals(listOf("before the process died", "and this too"), second.recent().map { it.text })
        second.log("after restart")
        assertEquals("after restart", second.recent().last().text)
        assertEquals(3, file.readLines().size)
    }

    @Test
    fun `old events from an earlier process are not kept past the age limit`() {
        val first = newLog(maxAge = 60_000)
        first.log("long ago")
        now += 120_000
        val second = newLog(maxAge = 60_000)
        assertTrue(second.recent().isEmpty())
    }

    @Test
    fun `a stream address with credentials in an error message is redacted before it is stored or written`() {
        val log = newLog()
        log.log("player error code=2001 msg=Unable to connect to http://$host:8080/live/$user/$pass/1234.m3u8?token=zzz9 (x)")
        log.log("load error auth failed user=$user password=$pass")

        val stored = log.recent().joinToString("\n") { it.text }
        val onDisk = file.readText()
        for (text in listOf(stored, onDisk)) {
            assertFalse("host", text.contains(host))
            assertFalse("user", text.contains(user))
            assertFalse("password", text.contains(pass))
            assertFalse("query", text.contains("zzz9"))
        }
        assertTrue(stored.contains("player error code=2001"))
    }

    @Test
    fun `an event is one line and a long one is cut`() {
        val log = newLog()
        log.log("first\nsecond\r\nthird " + "x".repeat(2_000))
        val text = log.recent().single().text
        assertFalse(text.contains('\n'))
        assertTrue(text.startsWith("first second  third"))
        assertEquals(PlaybackEventLog.MAX_LINE_CHARS, text.length)
        assertEquals(1, file.readLines().size)
    }

    @Test
    fun `without a file it still keeps events in memory and a bad path does not throw`() {
        val memory = newLog(target = null)
        memory.log("in memory")
        assertEquals(listOf("in memory"), memory.recent().map { it.text })

        // A file in the place of the folder: every append fails, logging still works.
        val blocker = File(dir, "blocked").also { it.writeText("not a folder") }
        val broken = newLog(target = File(blocker, "events.log"))
        broken.log("still fine")
        assertEquals(listOf("still fine"), broken.recent().map { it.text })
    }

    @Test
    fun `lines in the file that are not events are ignored on load`() {
        file.parentFile.mkdirs()
        file.writeText("garbage\nabc\tnot a time\n${now}\tgood one\n")
        val log = newLog()
        assertEquals(listOf("good one"), log.recent().map { it.text })
    }
}
