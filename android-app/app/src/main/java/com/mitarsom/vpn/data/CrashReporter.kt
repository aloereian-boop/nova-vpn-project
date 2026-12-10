package com.mitarsom.vpn.data

import android.content.Context
import com.mitarsom.vpn.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * Phone crashes are otherwise invisible: nobody has the device attached to adb and the process just
 * dies. Every uncaught exception is therefore written to a file immediately, delivered to the bot on
 * the next launch, and the newest one is readable on the about screen.
 */
object CrashReporter {
    private const val KEEP = 6
    private const val MAX_TEXT = 8000
    private lateinit var dir: File
    private var installed = false

    fun init(ctx: Context) {
        dir = File(ctx.filesDir, "crashes").apply { mkdirs() }
        if (installed) return
        installed = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // Only file IO here: the network is not reachable from a dying process and a blocking
            // call would hang the system crash dialog.
            runCatching { record("crash", "uncaught on ${thread.name}", error) }
            previous?.uncaughtException(thread, error)
        }
    }

    /** A non-fatal problem worth reading later, such as a sticker that failed to decode. */
    fun note(ctx: Context, what: String, error: Throwable? = null) {
        runCatching {
            init(ctx)
            record("note", what, error)
        }
    }

    private fun record(prefix: String, what: String, error: Throwable?): File? {
        if (!::dir.isInitialized) return null
        val stamp = System.currentTimeMillis()
        val body = buildString {
            append(what).append('\n')
            append("v").append(BuildConfig.VERSION_NAME)
            append(" (build ").append(BuildConfig.VERSION_CODE).append(")\n")
            if (error != null) append(trace(error))
        }.take(MAX_TEXT)
        val file = File(dir, "$prefix-$stamp.txt").apply { writeText(body) }
        dir.listFiles { f -> f.name.startsWith(prefix) }?.sortedByDescending { it.name }
            ?.drop(KEEP)?.forEach { runCatching { it.delete() } }
        if (prefix == "crash") Prefs.lastCrash = body
        return file
    }

    /** Sends whatever is still on disk; files are removed only once the bot has taken them. */
    fun flush(ctx: Context) {
        runCatching {
            init(ctx)
            val files = dir.listFiles()?.sortedBy { it.name } ?: return
            for (f in files.takeLast(KEEP)) {
                val text = runCatching { f.readText() }.getOrNull() ?: continue
                if (!ApiClient.reportCrash(if (f.name.startsWith("crash")) "crash" else "note", text)) break
                runCatching { f.delete() }
            }
        }
    }

    fun newest(): String? = runCatching {
        if (!::dir.isInitialized) return null
        dir.listFiles()?.filter { it.name.startsWith("crash") }?.maxByOrNull { it.name }?.readText()
    }.getOrNull()

    private fun trace(t: Throwable): String {
        val sw = StringWriter()
        val pw = PrintWriter(sw)
        var error: Throwable? = t
        var depth = 0
        while (error != null && depth < 5) {
            if (depth > 0) pw.append("\nCaused by: ")
            error.printStackTrace(pw)
            error = error.cause
            depth++
        }
        pw.flush()
        return sw.toString()
    }
}
