/*
 * Copyright (c) 2026 Auxio Project
 * CrashLog.kt is part of Auxio.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
 
package org.oxycblt.auxio.util

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Process
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.oxycblt.auxio.BuildConfig
import org.oxycblt.auxio.R

/**
 * Keeps a record of crashes. When the app crashes, the error and the recent log are saved to a
 * file before the app closes. The log can then be opened from Settings, shared or cleared. Opening
 * it also captures the log right now, which helps with problems that are not crashes.
 */
object CrashLog {
    private const val FILE = "crash_log.txt"
    private const val MAX_CHARS = 200_000
    private const val LOG_LINES = 400
    private const val PREVIEW_CHARS = 12_000
    // Kept well under Android's limit for what one share can carry.
    private const val SHARE_CHARS = 100_000

    /** Catch crashes from now on. Call once when the app starts. */
    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }
                write(app, buildString {
                    appendLine("=== Crash ${now()} on thread \"${thread.name}\" ===")
                    appendLine(header())
                    appendLine(trace)
                    appendLine("--- Recent log ---")
                    appendLine(logcat())
                })
            } catch (_: Throwable) {
                // Never let the crash log get in the way of the crash itself.
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /** Whether a crash has been saved since the log was last cleared. */
    fun hasCrash(context: Context) = file(context).let { it.exists() && it.length() > 0 }

    /**
     * Show the saved crashes plus the log as it is right now, with Share and Clear. The log is read
     * in the background, and only the start of it is shown on screen, since a very long text view is
     * enough to freeze or crash the app on its own. Share sends the full report.
     */
    fun show(context: Context) {
        val app = context.applicationContext
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        Thread {
                val report =
                    try {
                        buildReport(app)
                    } catch (e: Throwable) {
                        "Couldn't read the log: $e"
                    }
                main.post { showDialog(context, report) }
            }
            .start()
    }

    private fun buildReport(context: Context): String {
        val saved =
            try {
                file(context).takeIf { it.exists() }?.readText().orEmpty()
            } catch (e: Throwable) {
                "(saved crashes unreadable: $e)"
            }
        return buildString {
            appendLine("AuxioPlus log, captured ${now()}")
            appendLine(header())
            appendLine()
            if (saved.isBlank()) appendLine("No crashes saved.") else append(saved)
            appendLine()
            appendLine("=== Log right now ===")
            appendLine(logcat())
        }
    }

    private fun showDialog(context: Context, report: String) {
        try {
            val preview =
                if (report.length <= PREVIEW_CHARS) report
                else report.take(PREVIEW_CHARS) + "\n\n... (tap Share for the full log)"
            val density = context.resources.displayMetrics.density
            val text =
                TextView(context).apply {
                    this.text = preview
                    typeface = Typeface.MONOSPACE
                    textSize = 10f
                    val pad = (16 * density).toInt()
                    setPadding(pad, pad, pad, pad)
                }
            MaterialAlertDialogBuilder(context)
                .setTitle(R.string.set_crash_log)
                .setView(ScrollView(context).apply { addView(text) })
                .setPositiveButton(R.string.lbl_share) { _, _ -> share(context, report) }
                .setNeutralButton(R.string.lbl_clear) { _, _ -> file(context).delete() }
                .setNegativeButton(R.string.lbl_close, null)
                .show()
        } catch (e: Throwable) {
            // The page may have closed while the log was being read.
            android.widget.Toast.makeText(context.applicationContext, "$e", android.widget.Toast.LENGTH_LONG)
                .show()
        }
    }

    private fun share(context: Context, report: String) {
        val send =
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "AuxioPlus log")
                putExtra(Intent.EXTRA_TEXT, report.take(SHARE_CHARS))
            }
        try {
            context.startActivity(Intent.createChooser(send, null))
        } catch (e: Throwable) {
            android.widget.Toast.makeText(context, "$e", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun write(context: Context, entry: String) {
        val f = file(context)
        // Newest crash first, and only keep so much.
        val old = if (f.exists()) f.readText() else ""
        f.writeText((entry + "\n" + old).take(MAX_CHARS))
    }

    private fun file(context: Context) = File(context.filesDir, FILE)

    private fun now() = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date())

    private fun header() =
        "App ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}), " +
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), " +
            "${Build.MANUFACTURER} ${Build.MODEL}"

    /** This app's own recent log lines. */
    private fun logcat(): String =
        try {
            val p =
                Runtime.getRuntime()
                    .exec(
                        arrayOf("logcat", "-d", "-v", "time", "-t", "$LOG_LINES",
                            "--pid=${Process.myPid()}"))
            p.inputStream.bufferedReader().use { it.readText() }.ifBlank { "(empty)" }
        } catch (e: Exception) {
            "(log unavailable: ${e.message})"
        }
}
