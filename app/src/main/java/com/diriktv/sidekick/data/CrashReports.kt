package com.diriktv.sidekick.data

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Crash reports that stay on the TV until the viewer chooses to send one. A crash is written to a
 * file; the next time the app opens it offers to report it, with [Feedback]. Nothing here is sent
 * by itself; reports that are, for viewers who turn them on, are [ProblemReports].
 */
object CrashReports {
    private const val FILE = "last_crash.txt"

    private fun file(context: Context) = File(context.filesDir, FILE)

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // Never let writing the report get in the way of the crash itself.
            runCatching { file(app).writeText(report(error, thread.name)) }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun report(e: Throwable, thread: String): String {
        val trace = StringWriter().also { e.printStackTrace(PrintWriter(it)) }.toString()
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        return "Crashed $time on thread $thread\n$trace"
    }

    /** The crash from last time, if there is one the viewer hasn't dealt with yet. */
    fun pending(context: Context): String? = file(context).takeIf { it.exists() }?.let { runCatching { it.readText() }.getOrNull() }

    fun clear(context: Context) {
        file(context).delete()
    }

    fun device(): String = "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
}
