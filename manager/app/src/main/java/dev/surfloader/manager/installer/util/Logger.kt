package dev.surfloader.manager.installer.util

import android.util.Log
import androidx.compose.runtime.Stable

/**
 * Used to log events done during the patching process. Upstream Revenge
 * Manager extended an LSPatch logger; SurfLoader does not embed LSPatch, so
 * this is a standalone logger with the same `d`/`i`/`e` surface.
 *
 * @param tag The tag to use for logcat
 */
@Stable
class Logger(
    private val tag: String,
) {

    /** All logs made with this [Logger]. */
    val logs = mutableListOf<LogEntry>()

    fun d(msg: String?) {
        log(msg, LogEntry.Level.DEBUG)
        Log.d(tag, msg.toString())
    }

    fun i(msg: String?) {
        log(msg, LogEntry.Level.INFO)
        Log.i(tag, msg.toString())
    }

    fun e(msg: String?) {
        log(msg, LogEntry.Level.ERROR)
        Log.e(tag, msg.toString())
    }

    /** Prints an error message and stacktrace with a preceding empty line. */
    fun e(msg: String?, th: Throwable?) {
        newline()
        e(msg)
        if (th != null) e(th.stackTraceToString().trim())
    }

    private fun log(msg: String?, level: LogEntry.Level) {
        msg?.let {
            it.split("\n").forEach { line ->
                logs += LogEntry(line, level)
            }
        }
    }

    private fun newline() {
        i("\n")
    }
}
