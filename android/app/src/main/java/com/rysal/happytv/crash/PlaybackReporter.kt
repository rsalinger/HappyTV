package com.rysal.happytv.crash

import android.content.Context
import android.os.Process
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** Why an automatic report is asked for (#267). */
enum class AutoKind {
    /** The "Retrying…" message: rate limited. */
    Retrying,

    /** How a playback ended or stalled (offline, unsupported, 20 s of buffering): always written. */
    Ending,
}

/**
 * #267: writes playback reports: the recent [PlaybackEventLog], a device and build header, and
 * the app's recent logcat ([LogSource], the same reader the crash recorder uses).
 *
 * - [saveManual] always writes (the viewer held Back for 3 seconds).
 * - [saveAuto]: the "Retrying…" trigger is rate limited to one per [autoMinGapMillis] (kept across
 *   restarts); how a playback ended is always written and replaces the earlier automatic report of
 *   the same playback, so a flapping stream cannot fill the newest-few folder.
 * - Work (logcat can take a few seconds) runs on [executor], never the caller's thread.
 *
 * No network code: a report is a file in `files/playback-reports/`, outside Android backup.
 */
class PlaybackReporter(
    val store: CrashReportStore,
    private val events: PlaybackEventLog,
    private val environment: () -> ReportEnvironment,
    private val logSource: LogSource = LogcatReader(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val autoMinGapMillis: Long = AUTO_MIN_GAP_MILLIS,
    private val executor: Executor = defaultExecutor(),
) {
    private val lock = Any()
    /** The time of the last automatic report, kept in a file so a restart does not reset the limit. */
    private var lastAutoMillis: Long? = readLastAuto()

    /** One playback (a start or a zap) is one episode; its automatic reports share a file. */
    private var episode = 0
    private var episodeFile: File? = null
    private var episodeFileEpisode = -1
    private var episodeFileMillis = 0L

    /** A new playback began (a start, a zap): what follows is a new failure episode. */
    fun startEpisode() {
        synchronized(lock) { episode++ }
    }

    /**
     * Saves an automatic report for [reason] (a short fixed phrase, no names or addresses).
     *
     * - [AutoKind.Retrying] is rate limited: at most one per [autoMinGapMillis] (kept across restarts).
     * - [AutoKind.Ending] (offline, unsupported, a long stall...) is always written. When an automatic
     *   report of the same episode was saved within [EPISODE_WINDOW_MILLIS], that file is replaced
     *   instead of adding another, so the one kept shows the retries and the final state.
     *
     * Returns whether a save was started.
     */
    fun saveAuto(reason: String, kind: AutoKind = AutoKind.Retrying): Boolean {
        val now = clock()
        val (allowed, forEpisode) = synchronized(lock) {
            val last = lastAutoMillis
            if (kind == AutoKind.Retrying && last != null && now - last in 0L until autoMinGapMillis) {
                false to episode
            } else {
                lastAutoMillis = now
                true to episode
            }
        }
        if (!allowed) {
            events.log("report skipped: rate limit, reason=$reason")
            return false
        }
        events.log("report automatic: $reason")
        run(PlaybackTrigger.Automatic(reason), autoEpisode = forEpisode, onDone = { })
        return true
    }

    private fun readLastAuto(): Long? = try {
        File(store.dir, LAST_AUTO_FILE).takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull()
    } catch (e: Throwable) {
        null
    }

    private fun persistLastAuto(millis: Long) {
        try {
            store.dir.mkdirs()
            File(store.dir, LAST_AUTO_FILE).writeText(millis.toString())
        } catch (e: Throwable) {
            // The limit then only holds for this process.
        }
    }

    /** Saves a report for a Back hold. [onDone] gets whether the file was written (on the worker thread). */
    fun saveManual(onDone: (Boolean) -> Unit) {
        events.log("report manual: Back held")
        run(PlaybackTrigger.Manual, autoEpisode = null, onDone = onDone)
    }

    private fun run(trigger: PlaybackTrigger, autoEpisode: Int?, onDone: (Boolean) -> Unit) {
        try {
            executor.execute {
                val saved = try {
                    write(trigger, autoEpisode)
                } catch (e: Throwable) {
                    false
                }
                try {
                    onDone(saved)
                } catch (e: Throwable) {
                    // the caller's problem
                }
            }
        } catch (e: Throwable) {
            onDone(false)
        }
    }

    private fun write(trigger: PlaybackTrigger, autoEpisode: Int?): Boolean {
        val env = environment()
        val lines = try {
            logSource.linesOf(env.pid)?.filter(PlaybackLogFilter::keep)
        } catch (e: Throwable) {
            null
        }
        val now = clock()
        val text = CrashReportText.playback(now, env, trigger, events.recent(), lines)
        if (autoEpisode == null) return store.write(ReportKind.PLAYBACK, now, text) != null

        persistLastAuto(now)
        val prior = synchronized(lock) {
            episodeFile?.takeIf {
                episodeFileEpisode == autoEpisode && now - episodeFileMillis in 0L..EPISODE_WINDOW_MILLIS && it.isFile
            }
        }
        if (prior != null) {
            // The same failure: keep one report that shows how it went, not a new file per step.
            if (store.rewrite(prior, text)) {
                synchronized(lock) { episodeFileMillis = now }
                return true
            }
        }
        val file = store.write(ReportKind.PLAYBACK, now, text)
        synchronized(lock) {
            episodeFile = file
            episodeFileEpisode = autoEpisode
            episodeFileMillis = now
        }
        return file != null
    }

    companion object {
        const val DIR_NAME = "playback-reports"
        const val MAX_REPORTS = 8
        const val AUTO_MIN_GAP_MILLIS = 3L * 60 * 1000

        /** Automatic reports of one playback within this long share a file. */
        const val EPISODE_WINDOW_MILLIS = 5L * 60 * 1000
        const val LAST_AUTO_FILE = ".last-auto"

        private fun defaultExecutor(): Executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "htv-playback-report").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
    }
}

/**
 * Which logcat lines may go into a playback report. The app's own log can hold a channel or movie
 * name in a few debug lines (`name=...`); reports must not carry names, so those lines are dropped
 * rather than trusting every call site.
 */
object PlaybackLogFilter {
    /** Names, titles and EPG ids (a channel's EPG id is name-like). Older builds' lines are caught too. */
    private val NAMED = Regex("""\b(name|title|channelName|epgChannelId|epg_channel_id|epgId)=""", RegexOption.IGNORE_CASE)

    fun keep(line: String): Boolean = !NAMED.containsMatchIn(line)
}

/**
 * #267: process-wide access to the playback event log and reporter, so the player code logs with
 * one call and no injection. Both are null until [create] runs (unit tests that do not set them
 * up simply record nothing).
 */
object PlaybackDiagnostics {
    @Volatile
    var log: PlaybackEventLog? = null
        private set

    @Volatile
    var reporter: PlaybackReporter? = null
        private set

    /** Installs the real log and reporter for this process. Never throws. */
    fun create(context: Context) {
        try {
            val files = context.applicationContext.filesDir
            val eventLog = PlaybackEventLog(PlaybackEventLog.fileIn(files))
            val store = CrashReportStore(
                dir = File(files, PlaybackReporter.DIR_NAME),
                maxReports = PlaybackReporter.MAX_REPORTS,
                redact = ReportRedactor::redact,
                mirrorDir = ExternalReports.dirSupplier(context.applicationContext),
                mirrorKinds = setOf(ReportKind.PLAYBACK),
                onMirrorError = ExternalReports::logFailure,
            )
            log = eventLog
            reporter = PlaybackReporter(store, eventLog, environment = { CrashRecorder.deviceEnvironment() })
            eventLog.log("app start pid=${Process.myPid()}")
        } catch (e: Throwable) {
            // Diagnostics are optional.
        }
    }

    /** For tests: installs (or clears) the instances. */
    internal fun install(log: PlaybackEventLog?, reporter: PlaybackReporter?) {
        this.log = log
        this.reporter = reporter
    }

    /** Records one event. [text] must not hold a title, name or address. */
    fun event(text: String) {
        log?.log(text)
    }

    /** Saves an automatic report (rate limited). */
    fun autoReport(reason: String, kind: AutoKind = AutoKind.Retrying) {
        reporter?.saveAuto(reason, kind)
    }

    /** A new playback began (a start, a zap): later automatic reports belong to a new episode. */
    fun startEpisode() {
        reporter?.startEpisode()
    }

    /** Saves a report for a Back hold; [onDone] says whether it was written, on a worker thread. */
    fun saveManual(onDone: (Boolean) -> Unit) {
        val r = reporter
        if (r == null) onDone(false) else r.saveManual(onDone)
    }
}
