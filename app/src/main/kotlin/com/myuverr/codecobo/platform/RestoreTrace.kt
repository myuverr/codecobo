// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.myuverr.codecobo.R
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/** Bounded, best-effort observations; never a source of restore eligibility. */
internal object RestoreTrace {
    private const val MAX_LINE = DiagnosticJournal.MAX_LINE
    private const val DUMP_UNAVAILABLE = "log_read=unavailable (diagnostic failure does not mean restoration stopped)\n"
    private val utc = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).withZone(ZoneOffset.UTC)
    private val mac = Regex("(?i)[0-9a-f]{2}(?:[:-][0-9a-f]{2}){5}")

    fun id(): String = UUID.randomUUID().toString().substring(0, 18)

    /** Escapes non-ASCII log fields and redacts Bluetooth addresses. */
    fun safe(value: String?): String {
        if (value == null) return "-"
        val redacted = mac.replace(value.take(2048)) {
            "**:**:**:**:" + it.value.substring(12).replace('-', ':').uppercase(Locale.ROOT)
        }
        return buildString {
            for (char in redacted) {
                if (char in ' '..'~') append(char)
                else append(String.format(Locale.ROOT, "\\u%04X", char.code))
            }
            if (value.length > 2048) append(" [value truncated]")
        }
    }

    private fun field(value: String?): String = safe(value).ifEmpty { "-" }.replace(' ', '_')

    fun event(context: Context, id: String?, source: String?, event: String?, detail: String?) {
        append(context, id, source, event, detail, "INFO")
    }

    fun failure(context: Context, id: String?, source: String?, event: String?, error: Throwable) {
        try {
            val detail = buildString {
                append("exception=").append(error.javaClass.name)
                var frames = 0
                for (frame in error.stackTrace) {
                    if (!frame.className.startsWith("com.myuverr.codecobo.")) continue
                    append(" at=").append(frame.className).append('.')
                        .append(frame.methodName).append(':').append(frame.lineNumber)
                    if (++frames == 3) break
                }
            }
            append(context, id, source, event, detail, "ERROR")
        } catch (_: RuntimeException) {
            Log.w("RestoreTrace", "Diagnostic event unavailable")
        }
    }

    private fun append(context: Context, id: String?, source: String?, event: String?, detail: String?, level: String) {
        try {
            val line = "${utc.format(Instant.now())} elapsed=${SystemClock.elapsedRealtime()}" +
                " pid=${Process.myPid()} level=$level id=${field(id)}" +
                " source=${field(source)} event=${field(event)} ${safe(detail)}"
            val marker = " truncated=true"
            DiagnosticJournal.append(context, if (line.length > MAX_LINE) line.take(MAX_LINE - marker.length) + marker else line)
        } catch (_: RuntimeException) {
            Log.w("RestoreTrace", "Diagnostic event unavailable")
        }
    }

    fun dump(context: Context): String = try {
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
        val header = "${safe(context.getString(R.string.app_name))} diagnostics\n" +
            "package=${safe(context.packageName)} version=${safe(info.versionName)}" +
            " code=${info.longVersionCode} snapshot_utc=${utc.format(Instant.now())}\n" +
            "manufacturer=${safe(Build.MANUFACTURER)} model=${safe(Build.MODEL)}" +
            " sdk=${Build.VERSION.SDK_INT} build=${safe(Build.DISPLAY)}\n" +
            "Observations are not proof of applied settings. Missing logs do not prove missing system events.\n" +
            "Async persistence may lose the final events on abrupt process exit. Different pid means a different process.\n"
        val snapshot = DiagnosticJournal.snapshot(context)
        header + "retention_entries=${DiagnosticJournal.MAX_ENTRIES}" +
            " max_line_chars=$MAX_LINE dropped_events=${snapshot.dropped}" +
            " queue_dropped_events=${snapshot.queueDropped}" +
            " storage_failures=${snapshot.failures}\n\n[Events]\n" +
            if (snapshot.lines.isEmpty()) "No events.\n" else snapshot.lines.joinToString("\n", postfix = "\n")
    } catch (_: RuntimeException) {
        DUMP_UNAVAILABLE
    } catch (_: PackageManager.NameNotFoundException) {
        DUMP_UNAVAILABLE
    }

    fun clear(context: Context) {
        DiagnosticJournal.clear(context)
    }
}
