// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.util.JsonWriter
import java.io.OutputStream
import java.io.Writer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal data class DiagnosticReportSection(val title: String, val text: String, val failed: Boolean = false)

/** The aliases and clock are local to one export, including its current observations. */
internal class DiagnosticArchive(
    private val exportedAt: Long,
    private val zone: ZoneId,
    private val deviceTag: (String) -> String?,
) {
    private val time = DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(zone)
    private val devices = mutableMapOf<String, String>()
    private val currentDevices = mutableMapOf<String, String>()
    private val historicalScopes = mutableSetOf<String>()
    private val currentScopes = mutableSetOf<String>()
    private val processes = mutableMapOf<String, String>()
    private val operations = mutableMapOf<String, String>()

    fun timestamp(millis: Long): String = time.format(Instant.ofEpochMilli(millis))
    fun process(raw: String): String = processes.getOrPut(raw) { "P${processes.size + 1}" }
    private fun operation(raw: String): String = operations.getOrPut(raw) { "O${operations.size + 1}" }
    private fun deviceAlias(raw: String): String = devices.getOrPut(raw) { "D${devices.size + 1}" }

    fun device(address: String?): String? {
        val known = DiagnosticDevices.usableAddress(address) ?: return null
        return currentDevices.getOrPut(known) {
            val tag = deviceTag(known)
            currentScopes += tag?.substringBefore('/', "").orEmpty()
            // A current-only address identifies the device in memory, never in the archive.
            deviceAlias(tag ?: "current:$known")
        }
    }

    /** Returns only after both entries, the central directory and the target close succeed. */
    fun write(
        target: OutputStream, history: DiagnosticHistoryRead, sampledAt: Long, sections: List<DiagnosticReportSection>,
        checkActive: () -> Unit = {},
    ) {
        // On a generation or I/O failure, close resources without issuing a central directory
        // that makes truncated output look like a completed archive.
        var aborted = false
        val destination = object : OutputStream() {
            override fun write(value: Int) {
                if (aborted) return
                checkActive()
                target.write(value)
            }
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (aborted) return
                checkActive()
                target.write(bytes, offset, length)
            }
            override fun close() = target.close()
        }
        ZipOutputStream(destination).use { zip ->
            val out = zip.bufferedWriter(Charsets.UTF_8)
            try {
                zip.putNextEntry(entry("events.jsonl"))
                val range = EventRange()
                if (history is DiagnosticHistoryRead.Retained) {
                    for (event in history.events) {
                        checkActive()
                        range.add(event)
                        writeEvent(out, event)
                    }
                }
                out.flush()
                zip.closeEntry()
                checkActive()
                zip.putNextEntry(entry("report.txt"))
                writeReport(out, history, range, sampledAt, sections)
                out.flush()
                zip.closeEntry()
                checkActive()
                zip.finish()
            } finally {
                // use still releases the Deflater and closes the SAF stream on failure.
                aborted = true
            }
        }
    }

    private fun entry(name: String) = ZipEntry(name).apply { time = exportedAt }

    private fun writeEvent(out: Writer, event: DiagnosticEvent) {
        val json = JsonWriter(out)
        json.beginObject()
        json.name("seq").value(event.sequence)
        json.name("time").value(timestamp(event.wallMillis))
        json.name("elapsed_ms").value(event.elapsedMillis)
        json.name("process").value(process(event.process))
        event.operation?.takeIf(::isDiagnosticId)?.let { json.name("op").value(operation(it)) }
        event.device?.let {
            historicalScopes += it.substringBefore('/', "")
            json.name("device").value(deviceAlias(it))
        }
        json.name("source").value(event.source)
        json.name("event").value(event.name)
        val fields = DiagnosticFields.decode(event.fields).toMutableMap()
        for (prefix in CODEC_PREFIXES) {
            for ((key, value) in diagnosticCodecLabels(prefix, fields)) {
                if (!fields.containsKey(key)) fields[key] = value
            }
        }
        for ((key, raw) in fields) {
            val value = if (raw is DiagnosticReference) operation(raw.id) else raw
            json.name(key)
            when (value) {
                null -> json.nullValue()
                is Number -> json.value(value)
                is Boolean -> json.value(value)
                is String -> json.value(value)
                else -> error("Unexpected diagnostic field type")
            }
        }
        json.endObject()
        out.append('\n')
    }

    private fun writeReport(
        out: Writer, history: DiagnosticHistoryRead, range: EventRange, sampledAt: Long, sections: List<DiagnosticReportSection>,
    ) {
        out.appendLine("Codecobo diagnostic report v1")
        out.appendLine("export_started=${timestamp(exportedAt)} zone=$zone")
        out.appendLine("current_snapshot_started=${timestamp(sampledAt)}")
        out.appendLine("Current observations are not one atomic reading. Saved preferences do not establish applied settings.")
        out.appendLine("D, P and O labels identify devices, process instances and operations only within this archive.")
        for (section in sections) {
            out.appendLine("\n[${section.title}]")
            out.append(section.text)
        }
        out.appendLine("\n[Retained history]")
        out.appendLine("max_event_bytes=${DiagnosticJournal.MAX_BYTES} max_age_days=${DiagnosticJournal.MAX_AGE_DAYS}")
        val limited = "" in currentScopes || "" in historicalScopes || historicalScopes.size > 1 ||
            historicalScopes.isNotEmpty() && !historicalScopes.containsAll(currentScopes) ||
            history is DiagnosticHistoryRead.Retained && history.state.losses.deviceMissing > 0
        if (limited) out.appendLine("Device association is limited. Different labels do not necessarily mean different devices.")
        when (history) {
            is DiagnosticHistoryRead.Unavailable -> out.appendLine(
                "history=unavailable reason=${history.reason} snapshot_boundary=unknown " +
                    "events=unknown range=unknown losses=unknown (events.jsonl contains no records)",
            )
            is DiagnosticHistoryRead.Retained -> {
                val state = history.state
                val losses = state.losses
                out.appendLine("history=available snapshot_boundary=${timestamp(history.boundaryMillis)} " +
                    "events=${range.count} event_bytes=${state.bytes}")
                out.appendLine("expired=${state.expired} capacity_removed=${state.capacityRemoved} queue_drops=${losses.queueDropped} " +
                    "capture_failures=${losses.captureFailed} write_failures=${losses.writeFailed} device_tags_unavailable=${losses.deviceMissing}")
                if (history.recordsMissing) out.appendLine("records=known_missing")
                if (range.count == 0L) out.appendLine("range=none_retained")
                else out.appendLine("range=${timestamp(range.oldest)} .. ${timestamp(range.newest)} " +
                    "sequence=${range.first}..${range.last}")
            }
        }
        out.appendLine("Unavailable current sections=${sections.count { it.failed }}")
        out.appendLine("events.jsonl is in journal sequence order. Wall time may move backward; elapsed time is monotonic within a boot.")
        out.appendLine("A dispatch return is not service entry; a setter return is not verification. A missing terminal event does not establish its cause.")
        out.appendLine("Loss counts are known since the last clear. An abrupt exit can lose queued records and unrecorded counts.")
        out.appendLine("No device names, addresses, internal identity tags, exception messages or command output are exported.")
    }

    private class EventRange {
        var count = 0L
        var first = 0L
        var last = 0L
        var oldest = Long.MAX_VALUE
        var newest = Long.MIN_VALUE

        fun add(event: DiagnosticEvent) {
            if (count++ == 0L) first = event.sequence
            last = event.sequence
            oldest = minOf(oldest, event.wallMillis)
            newest = maxOf(newest, event.wallMillis)
        }
    }

    private companion object {
        val CODEC_PREFIXES = listOf("target", "actual", "stage_output")
    }
}
