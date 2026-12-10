package com.rysal.happytv.ui.player

/**
 * #271: stable names for the playback event log and playback reports. R8 renames app classes in
 * the benchmark and release builds, so nothing written to a report may come from `::class`,
 * `simpleName` or an enum's `toString()`: these `when`s are the names, and they cannot drift with
 * obfuscation or a class rename.
 */
internal fun PlayerUiState.logLabel(): String = when (this) {
    PlayerUiState.Loading -> "Loading"
    PlayerUiState.NeedsAuth -> "NeedsAuth"
    PlayerUiState.StreamNotFound -> "StreamNotFound"
    is PlayerUiState.ReplayUnsupported -> "ReplayUnsupported"
    is PlayerUiState.Ready -> "Ready"
    is PlayerUiState.Offline -> "Offline"
    is PlayerUiState.UnsupportedFormat -> "UnsupportedFormat"
    is PlayerUiState.InsecureRedirect -> "InsecureRedirect"
}

/**
 * The reason for the automatic "how it ended" report when this state is shown, or null when the
 * state is not an ending. Decided on the type, never on a name.
 */
internal fun PlayerUiState.endingReason(): String? = when (this) {
    is PlayerUiState.Offline -> "playback ended offline"
    is PlayerUiState.UnsupportedFormat -> "playback ended unsupported format"
    is PlayerUiState.InsecureRedirect -> "playback ended insecure redirect"
    PlayerUiState.Loading,
    PlayerUiState.NeedsAuth,
    PlayerUiState.StreamNotFound,
    is PlayerUiState.ReplayUnsupported,
    is PlayerUiState.Ready,
    -> null
}

internal fun HostMode.logLabel(): String = when (this) {
    HostMode.Idle -> "Idle"
    HostMode.Full -> "Full"
    HostMode.Preview -> "Preview"
}

internal fun PlaybackMode.logLabel(): String = when (this) {
    PlaybackMode.Live -> "Live"
    PlaybackMode.Movie -> "Movie"
    PlaybackMode.Replay -> "Replay"
}

/**
 * #280: a stable name for an exception in a report. R8 renames Media3, OkHttp and app classes in
 * benchmark and release builds (`ex=t`, `cause=v`), so a name never comes from `simpleName` of
 * such a class. Known Media3 types are matched with `is` (most specific first); anything else
 * takes the name of its nearest `java.`, `javax.` or `android.` superclass, which the platform
 * keeps; a type with none says `Throwable`.
 */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
internal fun stableExceptionName(error: Throwable): String = when (error) {
    is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException -> "InvalidResponseCodeException"
    is androidx.media3.datasource.HttpDataSource.InvalidContentTypeException -> "InvalidContentTypeException"
    is androidx.media3.datasource.HttpDataSource.CleartextNotPermittedException -> "CleartextNotPermittedException"
    is androidx.media3.datasource.HttpDataSource.HttpDataSourceException -> "HttpDataSourceException"
    is androidx.media3.datasource.DataSourceException -> "DataSourceException"
    is androidx.media3.common.ParserException -> "ParserException"
    is androidx.media3.exoplayer.source.BehindLiveWindowException -> "BehindLiveWindowException"
    is androidx.media3.exoplayer.source.UnrecognizedInputFormatException -> "UnrecognizedInputFormatException"
    else -> platformSuperName(error.javaClass)
}

private fun platformSuperName(type: Class<*>): String {
    var current: Class<*>? = type
    while (current != null) {
        val name = current.name
        if (name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("android.")) return current.simpleName
        current = current.superclass
    }
    return "Throwable"
}

/**
 * #280: whether a bandwidth estimate is worth a line in the event log. The first estimate, a change
 * of [FACTOR] or more against the last logged one (either way), or [MAX_QUIET_MILLIS] since the last
 * line; never more often than [MIN_GAP_MILLIS], so a swinging estimate cannot refill the log.
 */
internal object BandwidthLogPolicy {
    const val FACTOR = 2.0
    const val MAX_QUIET_MILLIS = 5L * 60 * 1000
    const val MIN_GAP_MILLIS = 10_000L

    fun shouldLog(lastKbps: Long?, lastAtMillis: Long?, kbps: Long, nowMillis: Long): Boolean {
        if (lastKbps == null || lastAtMillis == null) return true
        val since = nowMillis - lastAtMillis
        if (since in 0 until MIN_GAP_MILLIS) return false
        if (since >= MAX_QUIET_MILLIS || since < 0) return true
        val low = minOf(lastKbps, kbps).coerceAtLeast(1)
        val high = maxOf(lastKbps, kbps)
        return high.toDouble() / low >= FACTOR
    }
}
