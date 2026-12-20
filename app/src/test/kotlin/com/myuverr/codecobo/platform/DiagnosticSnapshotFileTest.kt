// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import java.io.EOFException
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class DiagnosticSnapshotFileTest {
    @Test fun `private snapshot has no directory entry and preserves row order and optional values`() {
        val directory = Files.createTempDirectory("diagnostic-snapshot-test").toFile()
        val first = RestoreTrace.id()
        val restart = RestoreTrace.id()
        val operation = RestoreTrace.id()
        val rows = listOf(
            DiagnosticEvent(77, 10, first, null, "scope/tag", "process", "process.first_observation",
                diagnosticFields { number("connected", 1); reference("earlier", operation) }.encode(), 71),
            DiagnosticEvent(70, 14, restart, operation, null, "restore", "restore.queued",
                diagnosticFields { flag("connected", false); number("session", 0) }.encode(), 78),
        )
        try {
            DiagnosticSnapshotFile.open(directory).use { snapshot ->
                assertTrue(directory.list().orEmpty().isEmpty())
                rows.forEach(snapshot::write)
                snapshot.flush()
                val retained = snapshot.events(rows.size).toList()
                assertEquals(rows, retained)
                val fields = retained.map { DiagnosticFields.decode(it.fields) }
                assertEquals(listOf(1L, false), fields.map { it["connected"] })
                assertEquals(DiagnosticReference(retained[1].operation!!), fields[0]["earlier"])
            }
            assertTrue(directory.list().orEmpty().isEmpty())
        } finally {
            directory.delete()
        }
    }

    @Test fun `incomplete snapshot cannot masquerade as a complete event sequence`() {
        val directory = Files.createTempDirectory("diagnostic-snapshot-test").toFile()
        try {
            DiagnosticSnapshotFile.open(directory).use { snapshot ->
                val events = snapshot.events(1)
                assertThrows(EOFException::class.java) { events.forEach { } }
            }
        } finally {
            directory.delete()
        }
    }
}
