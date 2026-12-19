// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.settings

import com.myuverr.codecobo.platform.DiagnosticClear
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

class DiagnosticsLoaderTest {
    @Test fun `refresh replaces a report even if the old read cannot be interrupted`() = runBlocking {
        withTimeout(5_000) {
            val reads = Channel<Continuation<String>>(Channel.UNLIMITED)
            val loader = loader(reads)
            val loading = launch { loader.loadOnRequests() }
            val old = reads.receive()
            loader.refresh()
            old.resume("old report")
            val latest = reads.receive()
            val beforeLatest = loader.state.value.report
            latest.resume("new report")
            assertEquals(DiagnosticReport.Loading, beforeLatest)
            assertEquals(DiagnosticReport.Ready("new report"), loader.finished().report)
            loading.cancelAndJoin()
        }
    }

    @Test fun `leaving during a refresh does not publish late data or start another read`() = runBlocking {
        withTimeout(5_000) {
            val reads = Channel<Continuation<String>>(Channel.UNLIMITED)
            val loader = loader(reads)
            val loading = launch { loader.loadOnRequests() }
            val old = reads.receive()
            loader.refresh()
            loading.cancel()
            old.resume("old report")
            loading.join()
            assertEquals(DiagnosticReport.Loading, loader.state.value.report)
            assertEquals(null, reads.tryReceive().getOrNull())

            val reopened = loader(reads)
            val reloading = launch { reopened.loadOnRequests() }
            reads.receive().resume("reopened report")
            assertEquals(DiagnosticReport.Ready("reopened report"), reopened.finished().report)
            reloading.cancelAndJoin()
        }
    }

    @Test fun `timeout and reentry do not enqueue a second clear that would erase an intervening append`() = runBlocking {
        withTimeout(16_000) {
            val clears = DiagnosticClear()
            val entries = mutableListOf("old event")
            val queue = ArrayDeque<() -> Unit>()
            fun clear() = clears.request {
                val reply = CompletableDeferred<Boolean>()
                queue.addLast { entries.clear(); reply.complete(true) }
                reply
            }
            fun open() = DiagnosticsLoader({ DiagnosticReport.Ready(entries.joinToString()) }, clears.receipts, ::clear)

            val loader = open()
            val loading = launch { loader.loadOnRequests() }
            assertEquals(DiagnosticReport.Ready("old event"), loader.finished().report)
            loader.clear()
            queue.addLast { entries.add("new event") }
            loading.cancelAndJoin()

            val reopened = open()
            val reloading = launch { reopened.loadOnRequests() }
            val unconfirmed = reopened.state.first { it.report == DiagnosticReport.ClearPending }
            assertFalse(unconfirmed.canClear)
            assertFalse(unconfirmed.clearFailed)
            reopened.clear()
            reopened.refresh()
            // Even a stale request reaching the journal shares the first command's receipt.
            clear()
            while (queue.isNotEmpty()) queue.removeFirst().invoke()
            assertEquals(DiagnosticReport.Ready("new event"), reopened.finished().report)
            assertEquals(listOf("new event"), entries)
            reloading.cancelAndJoin()
        }
    }

    @Test fun `late clear failure is visible after reentry and can be retried`() = runBlocking {
        withTimeout(5_000) {
            val clears = DiagnosticClear()
            val first = CompletableDeferred<Boolean>()
            val second = CompletableDeferred<Boolean>()
            var attempts = 0
            fun open() = DiagnosticsLoader(
                read = { DiagnosticReport.Ready(if (second.isCompleted) "after retry" else "retained log") },
                clearReceipts = clears.receipts,
                requestClear = { clears.request { if (attempts++ == 0) first else second } },
            )
            val loader = open()
            val loading = launch { loader.loadOnRequests() }
            loader.finished()
            loader.clear()
            loading.cancelAndJoin()
            first.complete(false)

            val reopened = open()
            val reloading = launch { reopened.loadOnRequests() }
            val failed = reopened.finished()
            assertTrue(failed.clearFailed)
            assertEquals(DiagnosticReport.Ready("retained log"), failed.report)
            reopened.clear()
            second.complete(true)
            val retried = reopened.finished()
            assertFalse(retried.clearFailed)
            assertEquals(DiagnosticReport.Ready("after retry"), retried.report)
            reloading.cancelAndJoin()
        }
    }

    @Test fun `queue rejection can be retried without waiting for a diagnostic read`() = runBlocking {
        withTimeout(5_000) {
            val clears = DiagnosticClear()
            var attempts = 0
            val loader = DiagnosticsLoader(
                read = {
                    if (attempts == 1) awaitCancellation()
                    DiagnosticReport.Ready(if (attempts == 0) "old log" else "cleared log")
                },
                clearReceipts = clears.receipts,
                requestClear = { clears.request { CompletableDeferred(++attempts > 1) } },
            )
            val loading = launch { loader.loadOnRequests() }
            loader.finished()
            loader.clear()
            assertTrue(loader.state.first { it.clearFailed }.canClear)
            loader.clear()
            assertEquals(DiagnosticsPage(DiagnosticReport.Ready("cleared log")), loader.finished())
            loading.cancelAndJoin()
        }
    }

    @Test fun `a failed refresh discards the visible report and a later refresh can recover`() = runBlocking {
        withTimeout(5_000) {
            val reads = Channel<() -> String>(Channel.UNLIMITED)
            val loader = DiagnosticsLoader(
                read = { DiagnosticReport.Ready(reads.receive().invoke()) },
                clearReceipts = DiagnosticClear().receipts,
                requestClear = { error("not requested") },
            )
            val loading = launch { loader.loadOnRequests() }
            reads.send { "last good report" }
            assertEquals(DiagnosticReport.Ready("last good report"), loader.finished().report)
            loader.refresh()
            reads.send { error("read failed") }
            assertEquals(DiagnosticReport.Failed, loader.finished().report)
            loader.refresh()
            reads.send { "recovered report" }
            assertEquals(DiagnosticReport.Ready("recovered report"), loader.finished().report)
            loading.cancelAndJoin()
        }
    }

    private suspend fun DiagnosticsLoader.finished() = state.first {
        it.report is DiagnosticReport.Ready || it.report == DiagnosticReport.Failed
    }

    private fun loader(reads: Channel<Continuation<String>>) = DiagnosticsLoader(
        read = { DiagnosticReport.Ready(suspendCoroutine { check(reads.trySend(it).isSuccess) }) },
        clearReceipts = DiagnosticClear().receipts,
        requestClear = { error("not requested") },
    )
}
