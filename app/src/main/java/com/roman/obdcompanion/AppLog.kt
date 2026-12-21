package com.roman.obdcompanion

import android.content.Context
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent diagnostics log (v1.3.2, summary mode v1.6.4).
 *
 * Until v1.3.2 the log lived only in memory (LiveState), so when the
 * app froze or was closed mid-drive the evidence was gone. This
 * appends log lines to filesDir/app.log with a timestamp, rotated at
 * ~128 KB (one previous generation kept). Since v1.6.4 the default
 * content is events + a per-minute summary (see LogSummary); raw
 * TX/RX is first-cycle/state-change only unless [verbose] is on.
 * An oversized log left by an older version is trimmed to the cap
 * on init/share, keeping the last crash/stop lines. Lines are
 * sanitized defensively: MAC addresses and URLs never reach the
 * file, even if a future caller passes one by mistake. The Home
 * Assistant webhook URL is never logged anywhere by design; this is
 * a second line of defense.
 */
object AppLog {
    private const val MAX_BYTES = LogSummary.MAX_LOG_BYTES.toLong()

    /** Verbose log (full TX/RX), off by default; set from Profile. */
    @Volatile var verbose = false
    private val macRegex = Regex("(?i)\\b[0-9A-F]{2}(:[0-9A-F]{2}){5}\\b")
    private val urlRegex = Regex("(?i)https?://\\S+")
    // 17-char VIN (no I/O/Q), plain or hex-encoded ASCII in a 0902 reply.
    private val vinRegex = Regex("\\b[A-HJ-NPR-Z0-9]{17}\\b")
    private val vinHexRegex = Regex("(?i)(?:3[0-9]|4[1-9A-F]|5[0-9A]){17}")
    private val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    private var file: File? = null
    private var writer: BufferedWriter? = null
    private var approxBytes = -1L

    @Synchronized
    fun init(ctx: Context) {
        val appCtx = ctx.applicationContext
        verbose = appCtx.getSharedPreferences("profile", Context.MODE_PRIVATE)
            .getBoolean("verboseLog", false)
        if (file != null) return
        file = File(appCtx.filesDir, "app.log")
        trimIfOversized()
    }

    /**
     * Cut a log left oversized by an older version down to the cap,
     * so the first share after upgrade is not the old huge file.
     * Caller must hold the AppLog lock (init/fullText are synchronized).
     */
    private fun trimIfOversized() {
        val f = file ?: return
        try {
            if (!f.exists() || f.length() <= MAX_BYTES) return
            try { writer?.close() } catch (_: Exception) {}
            writer = null
            val trimmed = LogSummary.trimToCap(f.readText(), MAX_BYTES.toInt())
            f.writeText(trimmed)
            approxBytes = trimmed.toByteArray(Charsets.UTF_8).size.toLong()
        } catch (_: Exception) {
            // Trimming must never break startup or sharing.
        }
    }

    /** Strip anything that must never be persisted: MACs and URLs. */
    fun sanitize(line: String): String =
        line.replace(macRegex, "[mac]").replace(urlRegex, "[url]")
            .replace(vinHexRegex, "[vin]").replace(vinRegex, "[vin]")

    @Synchronized
    fun log(line: String) {
        val f = file ?: return
        try {
            if (approxBytes < 0) approxBytes = if (f.exists()) f.length() else 0L
            if (approxBytes > MAX_BYTES) { rotate(f); approxBytes = 0L }
            val w = writer ?: BufferedWriter(FileWriter(f, true)).also { writer = it }
            val text = timeFormat.format(Date()) + " " + sanitize(line)
            w.write(text)
            w.newLine()
            w.flush() // survive a crash/kill right after this line
            approxBytes += text.length + 1
        } catch (_: Exception) {
            // Logging must never break tracking.
            try { writer?.close() } catch (_: Exception) {}
            writer = null
        }
    }

    private fun rotate(f: File) {
        try { writer?.close() } catch (_: Exception) {}
        writer = null
        val old = File(f.parentFile, "app.log.1")
        try {
            if (old.exists()) old.delete()
            f.renameTo(old)
        } catch (_: Exception) {}
    }

    @Synchronized
    fun tail(chars: Int = 8000): String = try {
        writer?.flush()
        val f = file
        if (f == null || !f.exists()) "" else {
            val want = minOf(f.length(), chars * 2L + 1024)
            java.io.RandomAccessFile(f, "r").use { raf ->
                raf.seek(f.length() - want)
                val buf = ByteArray(want.toInt()); raf.readFully(buf)
                String(buf, Charsets.UTF_8).takeLast(chars)
            }
        }
    } catch (_: Exception) { "" }

    /** Full current log text for sharing (bounded by the cap). */
    @Synchronized
    fun fullText(): String = try {
        writer?.flush()
        trimIfOversized()
        val f = file
        if (f == null || !f.exists()) "" else f.readText()
    } catch (_: Exception) { "" }

    /** Current log size in bytes (for the diagnostics/share header). */
    @Synchronized
    fun sizeBytes(): Long = try {
        writer?.flush()
        file?.takeIf { it.exists() }?.length() ?: 0L
    } catch (_: Exception) { 0L }

    @Synchronized
    fun clear() {
        try { writer?.close() } catch (_: Exception) {}
        writer = null
        try { file?.delete() } catch (_: Exception) {}
        try { file?.parentFile?.let { File(it, "app.log.1").delete() } } catch (_: Exception) {}
        approxBytes = 0L
    }
}

/**
 * Records uncaught crashes to the persistent log + profile diagnostics
 * before delegating to the previous handler, so a freeze/close in the
 * car leaves evidence for the next open.
 */
object CrashLog {
    @Volatile private var installed = false

    fun install(ctx: Context) {
        if (installed) return
        installed = true
        val appCtx = ctx.applicationContext
        AppLog.init(appCtx)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val where = error.stackTrace.take(6).joinToString(" <- ") {
                    "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}"
                }.ifEmpty { "?" }
                val summary = "${error.javaClass.simpleName}: ${error.message ?: ""} @ $where"
                AppLog.log("CRASH on ${thread.name}: $summary")
                Profile(appCtx).recordCrash(summary)
            } catch (_: Exception) {}
            previous?.uncaughtException(thread, error)
        }
    }
}
