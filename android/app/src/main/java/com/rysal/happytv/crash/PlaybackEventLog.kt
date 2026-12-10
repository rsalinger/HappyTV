package com.rysal.happytv.crash

import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** One line of the playback event log. [timeMillis] is wall-clock UTC. */
data class PlaybackEvent(val timeMillis: Long, val text: String)

/**
 * #267: a small rolling log of what the player does, kept in memory and mirrored to a file under
 * `files/` (outside Android backup, like the crash reports) so it survives process death.
 *
 * - Bounded by count ([maxEvents]), age ([maxAgeMillis]) and file size ([maxFileBytes]).
 * - Every event passes through [redact] before it is stored or written, so the file never holds
 *   a provider host, credentials or a stream URL. Callers still must not pass titles or names.
 * - [log] is cheap and safe from any thread: it takes a short lock to update the ring and hands
 *   the file append to [writer] (one background thread in production). It never throws.
 *
 * Nothing here runs per video frame; the player listeners call it on state changes only.
 */
class PlaybackEventLog(
    private val file: File?,
    private val maxEvents: Int = MAX_EVENTS,
    private val maxAgeMillis: Long = MAX_AGE_MILLIS,
    private val maxFileBytes: Long = MAX_FILE_BYTES,
    private val clock: () -> Long = System::currentTimeMillis,
    private val redact: (String) -> String = ReportRedactor::redact,
    private val writer: Executor = defaultWriter(),
) {
    private val lock = Any()
    private val ring = ArrayDeque<PlaybackEvent>()
    private var fileBytes = 0L

    init {
        // Load what an earlier process left, on the writer thread so launch is not slowed. The
        // writer is a single thread, so this runs before any append queued after construction.
        if (file != null) submit { loadFromDisk(file) }
    }

    /** Records [text] now. Line breaks are folded to spaces so one event is one line. */
    fun log(text: String) {
        try {
            val now = clock()
            val clean = redact(text.replace('\r', ' ').replace('\n', ' ')).take(MAX_LINE_CHARS)
            val event = PlaybackEvent(now, clean)
            synchronized(lock) {
                ring.addLast(event)
                prune(now)
            }
            if (file != null) submit { append(file, event) }
        } catch (e: Throwable) {
            // Logging must never break playback.
        }
    }

    /** The kept events, oldest first, with anything older than [maxAgeMillis] dropped. */
    fun recent(): List<PlaybackEvent> = synchronized(lock) {
        prune(clock())
        ring.toList()
    }

    /** Runs [block] on the writer after every append queued so far has been written. */
    fun afterWrites(block: () -> Unit) = submit(block)

    private fun prune(now: Long) {
        while (ring.size > maxEvents) ring.removeFirst()
        while (ring.isNotEmpty() && now - ring.first().timeMillis > maxAgeMillis) ring.removeFirst()
    }

    private fun submit(task: () -> Unit) {
        try {
            writer.execute {
                try {
                    task()
                } catch (e: Throwable) {
                    // best effort
                }
            }
        } catch (e: Throwable) {
            // The executor refused the task; the event is still in memory.
        }
    }

    private fun append(target: File, event: PlaybackEvent) {
        target.parentFile?.mkdirs()
        val line = encode(event)
        target.appendBytes(line.toByteArray(Charsets.UTF_8))
        fileBytes += line.length
        if (fileBytes > maxFileBytes) compact(target)
    }

    /** Rewrites the file from the ring, which holds the newest events within the bounds. */
    private fun compact(target: File) {
        val kept = synchronized(lock) {
            prune(clock())
            ring.toList()
        }
        // Keep the newest events that fit in three quarters of the limit, so the next appends
        // do not rewrite the file again at once.
        val budget = maxFileBytes * 3 / 4
        var size = 0L
        var from = kept.size
        while (from > 0) {
            val next = encode(kept[from - 1]).length
            if (size + next > budget) break
            size += next
            from--
        }
        val text = kept.subList(from, kept.size).joinToString(separator = "") { encode(it) }
        val temp = File(target.parentFile, target.name + ".tmp")
        temp.writeBytes(text.toByteArray(Charsets.UTF_8))
        if (!temp.renameTo(target)) {
            target.writeBytes(text.toByteArray(Charsets.UTF_8))
            temp.delete()
        }
        fileBytes = text.length.toLong()
    }

    private fun loadFromDisk(source: File) {
        if (!source.isFile) return
        val older = ArrayList<PlaybackEvent>()
        source.useLines { lines ->
            for (line in lines) decode(line)?.let { older.add(it) }
        }
        fileBytes = source.length()
        val now = clock()
        synchronized(lock) {
            // Earlier events go in front of anything logged since this object was made.
            for (event in older.asReversed()) ring.addFirst(event)
            prune(now)
        }
    }

    companion object {
        const val DIR_NAME = "playback-log"
        const val FILE_NAME = "events.log"
        const val MAX_EVENTS = 1_000
        const val MAX_AGE_MILLIS = 60L * 60 * 1000
        const val MAX_FILE_BYTES = 192L * 1024
        const val MAX_LINE_CHARS = 400

        fun fileIn(filesDir: File): File = File(File(filesDir, DIR_NAME), FILE_NAME)

        /** `epochMillis<TAB>text` per line. */
        internal fun encode(event: PlaybackEvent): String = "${event.timeMillis}\t${event.text}\n"

        internal fun decode(line: String): PlaybackEvent? {
            val tab = line.indexOf('\t')
            if (tab <= 0) return null
            val time = line.substring(0, tab).toLongOrNull() ?: return null
            return PlaybackEvent(time, line.substring(tab + 1))
        }

        private fun defaultWriter(): Executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "htv-playback-log").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
    }
}
