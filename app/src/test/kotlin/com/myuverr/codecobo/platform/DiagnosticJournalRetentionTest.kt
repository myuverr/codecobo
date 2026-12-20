// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.TimeUnit.DAYS

class DiagnosticJournalRetentionTest {
    @Test fun `indexed wall age expires rows even if their timestamps are not in append order`() {
        val dao = Rows()
        val now = DAYS.toMillis(20)
        dao.append(event(now, 100), null, now, 500, JournalLosses())
        dao.append(event(now - DAYS.toMillis(8), 300), null, now, 500, JournalLosses(queueDropped = 2))
        dao.append(event(now - DAYS.toMillis(7), 100), null, now, 500, JournalLosses(writeFailed = 1))

        assertEquals(listOf(1L, 3L), dao.rows.map { it.sequence })
        assertEquals(200L, dao.state().bytes)
        assertEquals(1L, dao.state().expired)
        assertEquals(0L, dao.state().capacityRemoved)
        assertEquals(JournalLosses(queueDropped = 2, writeFailed = 1), dao.state().losses)
        assertTrue(dao.page(1L, 1).single().sequence == 3L)
    }

    @Test fun `byte budget evicts oldest first and an idle snapshot enforces age without clearing later records`() {
        val dao = Rows()
        val now = DAYS.toMillis(20)
        dao.append(event(now, 100), null, now, 500, JournalLosses())
        dao.append(event(now, 100), null, now, 500, JournalLosses())
        dao.append(event(now + 1, 350), null, now, 500, JournalLosses(deviceMissing = 1))
        assertEquals(listOf(2L, 3L), dao.rows.map { it.sequence })
        assertEquals(450L, dao.state().bytes)
        assertEquals(1L, dao.state().capacityRemoved)

        val afterIdle = dao.retained(now + DAYS.toMillis(7) + 1, JournalLosses(captureFailed = 3))
        assertEquals(listOf(3L), dao.rows.map { it.sequence })
        assertEquals(350L, afterIdle.bytes)
        assertEquals(1L, afterIdle.expired)
        assertEquals(3L, afterIdle.losses.captureFailed)

        dao.clear()
        dao.append(event(now + DAYS.toMillis(7) + 2, 120), null, now + DAYS.toMillis(7) + 2, 500, JournalLosses(queueDropped = 1))
        assertEquals(listOf(4L), dao.rows.map { it.sequence })
        assertEquals(JournalState(bytes = 120L, losses = JournalLosses(queueDropped = 1)), dao.state())
    }

    @Test fun `a detached copy retains its FIFO boundary after clear while a later copy sees only new rows`() {
        val dao = Rows()
        val now = DAYS.toMillis(20)
        val directory = Files.createTempDirectory("diagnostic-clear-snapshot-test").toFile()
        try {
            DiagnosticSnapshotFile.open(directory).use { beforeClear ->
                repeat(3) { dao.append(event(now, 100), null, now, 500, JournalLosses()) }
                val firstBoundary = dao.retained(now, JournalLosses())
                val firstPage = dao.page(0, 2)
                firstPage.forEach(beforeClear::write)
                dao.page(firstPage.last().sequence, 2).forEach(beforeClear::write)
                beforeClear.flush()

                // The selected provider has not consumed the detached copy yet. A later FIFO
                // command can clear the live store and accept another row without revoking it.
                dao.clear()
                dao.append(event(now + 1, 100), null, now + 1, 500, JournalLosses())
                DiagnosticSnapshotFile.open(directory).use { afterClear ->
                    dao.page(0, 2).forEach(afterClear::write)
                    afterClear.flush()
                    assertEquals(listOf(4L), afterClear.events(1).map { it.sequence }.toList())
                    assertEquals(listOf(1L, 2L, 3L), beforeClear.events(3).map { it.sequence }.toList())
                    assertEquals(300L, firstBoundary.bytes)
                    assertEquals(100L, dao.state().bytes)
                }
            }
        } finally {
            directory.delete()
        }
    }

    private fun event(time: Long, bytes: Int) = DiagnosticEvent(time, 0, "process", null, null,
        "a2dp_broadcast", "connection.a2dp_event", "state=2", eventBytes = bytes)

    // Room generates these SQL operations; use in-memory rows to exercise the transaction's actual retention policy.
    private class Rows : DiagnosticDao() {
        val rows = mutableListOf<DiagnosticEvent>()
        private var sequence = 0L
        private var state = JournalState()
        override fun insert(event: DiagnosticEvent) { rows += event.copy(sequence = ++sequence) }
        override fun putState(state: JournalState) { this.state = state }
        override fun state() = state
        override fun page(after: Long, limit: Int) = rows.filter { it.sequence > after }.take(limit)
        override fun expired(cutoff: Long): JournalRemoval = rows.filter { it.wallMillis < cutoff }.let {
            JournalRemoval(it.size.toLong(), it.sumOf { row -> row.eventBytes.toLong() })
        }
        override fun deleteExpired(cutoff: Long) { rows.removeAll { it.wallMillis < cutoff } }
        override fun oldest() = rows.take(16).map { JournalOldest(it.sequence, it.eventBytes) }
        override fun deleteThrough(last: Long) { rows.removeAll { it.sequence <= last } }
        override fun deleteEvents() { rows.clear() }
    }
}
