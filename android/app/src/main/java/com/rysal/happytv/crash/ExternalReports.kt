package com.rysal.happytv.crash

import android.content.Context
import android.util.Log
import java.io.File

/**
 * #280: the external copy of every saved report, `Android/data/com.rysal.happytv/files/reports/`
 * ([Context.getExternalFilesDir] plus [FOLDER]). `adb shell` can read it on release and benchmark
 * builds, where `run-as` is refused, and the app needs no storage permission for it. It is not
 * named by the backup rules (both are include-only and name just the household file), so Android
 * backup and device transfer never carry it.
 */
object ExternalReports {
    const val FOLDER = "reports"
    private const val TAG = "HappyTvReports"

    /** Resolved at each save: external storage can be missing or unmounted. Never throws; null when there is none. */
    fun dirSupplier(context: Context): () -> File? = {
        try {
            context.getExternalFilesDir(null)?.let { File(it, FOLDER) }
        } catch (e: Throwable) {
            null
        }
    }

    /**
     * For the crash path, which makes no Context call: the folder is looked up once on a background
     * thread at startup and the supplier only reads the result (null until it is known).
     */
    fun warmedSupplier(context: Context): () -> File? {
        val lookup = dirSupplier(context)
        val resolved = java.util.concurrent.atomic.AtomicReference<File?>(null)
        try {
            Thread({ resolved.set(lookup()) }, "htv-reports-dir").apply { isDaemon = true }.start()
        } catch (e: Throwable) {
            // the copy is skipped
        }
        return { resolved.get() }
    }

    /** Logs a failed external copy: the exception type only (no message, which could hold a path). */
    fun logFailure(error: Throwable) {
        try {
            Log.w(TAG, "external report copy failed: ${error.javaClass.name}")
        } catch (e: Throwable) {
            // nothing more to do
        }
    }
}
