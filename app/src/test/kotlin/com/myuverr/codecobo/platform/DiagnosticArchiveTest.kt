// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.time.ZoneId
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class DiagnosticArchiveTest {
    private val now = 1_783_000_000_000L
    private fun archive() = DiagnosticArchive(now, ZoneId.of("Asia/Tokyo")) { null }
    private val unavailable = DiagnosticHistoryRead.Unavailable(DiagnosticJournal.SnapshotFailure.DEADLINE)

    @Test fun `unreadable and confirmed empty histories remain distinct in two-entry archives`() {
        fun entries(history: DiagnosticHistoryRead): Map<String, String> {
            val out = ByteArrayOutputStream()
            archive().write(out, history, now + 1, listOf(DiagnosticReportSection("Current state", "value=利用できます\n")))
            return ZipInputStream(out.toByteArray().inputStream(), Charsets.UTF_8).use { zip ->
                buildMap {
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        assertEquals(ZipEntry.DEFLATED, entry.method)
                        assertFalse(containsKey(entry.name))
                        put(entry.name, zip.readBytes().toString(Charsets.UTF_8))
                    }
                }
            }
        }
        val missing = entries(unavailable)
        assertEquals(setOf("report.txt", "events.jsonl"), missing.keys)
        assertEquals("", missing.getValue("events.jsonl"))
        assertTrue(missing.getValue("report.txt").contains("history=unavailable reason=DEADLINE snapshot_boundary=unknown"))
        assertTrue(missing.getValue("report.txt").contains("value=利用できます"))
        assertTrue(missing.getValue("report.txt").contains("+09:00 zone=Asia/Tokyo"))
        val empty = entries(DiagnosticHistoryRead.Retained(JournalState(), now, emptySequence()))
        assertTrue(empty.getValue("report.txt").contains("events=0 event_bytes=0"))
        assertTrue(empty.getValue("report.txt").contains("range=none_retained"))
    }

    @Test fun `write and close failures propagate and close is attempted once`() {
        for (failWrite in listOf(true, false)) {
            var closed = 0
            val out = object : OutputStream() {
                override fun write(value: Int) { if (failWrite) throw IOException("write") }
                override fun close() { closed++; if (!failWrite) throw IOException("close") }
            }
            val failure = assertThrows(IOException::class.java) {
                archive().write(out, unavailable, now, emptyList())
            }
            assertEquals(if (failWrite) "write" else "close", failure.message)
            assertEquals(1, closed)
        }
    }

    @Test fun `cancellation between target writes closes without completing the archive`() {
        val out = object : ByteArrayOutputStream() {
            var closed = false
            override fun close() { closed = true }
        }
        assertThrows(CancellationException::class.java) {
            archive().write(out, unavailable, now, emptyList()) {
                if (out.size() > 8) throw CancellationException("export interrupted")
            }
        }
        assertTrue(out.closed)
        assertFalse(out.toByteArray().toString(Charsets.ISO_8859_1).contains("PK\u0005\u0006"))
    }

    @Test fun `failed history iteration is not presented as a finished ZIP`() {
        val history = DiagnosticHistoryRead.Retained(JournalState(), now, sequence { throw IOException("snapshot") })
        val out = ByteArrayOutputStream()
        val failure = assertThrows(IOException::class.java) { archive().write(out, history, now, emptyList()) }
        assertEquals("snapshot", failure.message)
        // EOCD signature can only be written after both entries were generated successfully.
        assertFalse(out.toByteArray().toString(Charsets.ISO_8859_1).contains("PK\u0005\u0006"))
    }
}
