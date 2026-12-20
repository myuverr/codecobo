// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.content.Context
import android.os.Process
import android.os.SystemClock
import androidx.room.Room
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Owns diagnostic I/O only; profile commits never share this queue or database. */
internal object DiagnosticJournal {
    const val MAX_BYTES = 8L * 1024 * 1024
    const val MAX_AGE_DAYS = 7L
    const val WAIT_MILLIS = 10_000L
    private const val COPY_BUDGET_MILLIS = 3_000L
    private const val PAGE_SIZE = 1024
    private val writer = ThreadPoolExecutor(
        1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(512),
        { task -> Thread(task, "diagnostics-io").apply { isDaemon = true } },
    ).apply { allowCoreThreadTimeOut(true) }
    private var database: DiagnosticDatabase? = null
    private var needsAnchor = true
    private var exitIdentitySet = false
    private data class ProducerLosses(val queue: Long = 0, val capture: Long = 0)
    // Sample at admission; losses from later submissions must not disappear into a queued clear.
    private var producers = ProducerLosses()
    private var accounted = ProducerLosses()
    private var storageFailures = 0L
    val clears = DiagnosticClear()

    enum class SnapshotFailure { QUEUE_FULL, COPY_BUDGET, DEADLINE, INTERRUPTED, STORAGE_UNAVAILABLE }
    class SnapshotUnavailable(val reason: SnapshotFailure, cause: Throwable? = null) : IllegalStateException(reason.name, cause)

    private fun database(context: Context): DiagnosticDatabase {
        database?.let { return it }
        val opened = Room.databaseBuilder(context, DiagnosticDatabase::class.java, "diagnostics.db")
            // The released v1 database contains only replaceable diagnostic history.
            .fallbackToDestructiveMigrationFrom(true, 1)
            .build()
        try {
            opened.events().initialize()
        } catch (error: RuntimeException) {
            opened.close()
            throw error
        }
        database = opened
        return opened
    }

    fun captureFailed() = synchronized(writer) { producers = producers.copy(capture = producers.capture + 1) }

    fun append(context: Context, event: DiagnosticEvent, address: String?) {
        synchronized(writer) {
            val before = producers
            try {
                writer.execute {
                    try {
                        val dao = database(context).events()
                        val tag = DiagnosticDevices.tags.find(address)
                        val tagged = event.copy(device = tag, eventBytes = event.eventBytes + (tag?.length ?: 0))
                        val losses = pendingLosses(before).copy(
                            deviceMissing = if (address != null && tag == null) 1 else 0,
                        )
                        dao.append(tagged, if (needsAnchor) anchor(event) else null, System.currentTimeMillis(), MAX_BYTES, losses)
                        needsAnchor = false
                        accountLosses(before)
                        if (!exitIdentitySet) {
                            exitIdentitySet = true
                            DiagnosticProcessEvidence.publishIdentity(context, event.process)
                        }
                    } catch (_: RuntimeException) {
                        storageFailures++
                    }
                }
            } catch (_: RejectedExecutionException) {
                producers = producers.copy(queue = producers.queue + 1)
            }
        }
    }

    private fun pendingLosses(before: ProducerLosses) = JournalLosses(
        queueDropped = before.queue - accounted.queue, captureFailed = before.capture - accounted.capture,
        writeFailed = storageFailures,
    )

    private fun accountLosses(before: ProducerLosses) {
        accounted = before
        storageFailures = 0
    }

    private fun anchor(event: DiagnosticEvent): DiagnosticEvent {
        val start = Process.getStartElapsedRealtime()
        return DiagnosticEvent(event.wallMillis, event.elapsedMillis, event.process, null, null,
            "process", "process.first_observation", diagnosticFields {
                number("pid", Process.myPid())
                number("start_elapsed_ms", start)
                number("start_wall_estimate_ms", event.wallMillis - (event.elapsedMillis - start))
            }.encode())
    }

    fun snapshot(context: Context, file: DiagnosticSnapshotFile): DiagnosticHistoryRead.Retained {
        val app = context.applicationContext
        val cancelled = AtomicBoolean()
        val future = try {
            synchronized(writer) {
                val before = producers
                FutureTask { copySnapshot(app, before, cancelled, file) }.also(writer::execute)
            }
        } catch (error: RejectedExecutionException) {
            throw SnapshotUnavailable(SnapshotFailure.QUEUE_FULL, error)
        }
        try {
            return future.get(WAIT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (error: InterruptedException) {
            cancelRead(cancelled, future)
            Thread.currentThread().interrupt()
            throw SnapshotUnavailable(SnapshotFailure.INTERRUPTED, error)
        } catch (error: ExecutionException) {
            throw (error.cause as? SnapshotUnavailable
                ?: SnapshotUnavailable(SnapshotFailure.STORAGE_UNAVAILABLE, error.cause))
        } catch (error: TimeoutException) {
            cancelRead(cancelled, future)
            throw SnapshotUnavailable(SnapshotFailure.DEADLINE, error)
        }
    }

    private fun copySnapshot(
        app: Context, before: ProducerLosses, cancelled: AtomicBoolean,
        file: DiagnosticSnapshotFile,
    ): DiagnosticHistoryRead.Retained {
        val deadline = SystemClock.elapsedRealtime() + COPY_BUDGET_MILLIS
        fun checkBudget() {
            if (cancelled.get() || SystemClock.elapsedRealtime() >= deadline)
                throw SnapshotUnavailable(SnapshotFailure.COPY_BUDGET)
        }
        checkBudget()
        val boundary = System.currentTimeMillis()
        val dao = database(app).events()
        val state = dao.retained(boundary, pendingLosses(before))
        accountLosses(before)
        // Only the bounded, sequential local copy is on the FIFO. Once it returns, neither
        // formatting nor the user-selected provider can stall later appends and clears.
        var after = 0L
        var count = 0
        do {
            checkBudget()
            val page = dao.page(after, PAGE_SIZE)
            for (row in page) {
                checkBudget()
                file.write(row)
            }
            count += page.size
            if (page.isNotEmpty()) after = page.last().sequence
        } while (page.size == PAGE_SIZE)
        checkBudget()
        file.flush()
        checkBudget()
        return DiagnosticHistoryRead.Retained(state, boundary, file.events(count))
    }

    private fun cancelRead(cancelled: AtomicBoolean, future: FutureTask<DiagnosticHistoryRead.Retained>) {
        cancelled.set(true)
        future.cancel(false)
        writer.remove(future)
    }

    fun clear(context: Context) = clears.request {
        val app = context.applicationContext
        val cleared = CompletableDeferred<Boolean>()
        synchronized(writer) {
            val before = producers
            try {
                writer.execute {
                    try {
                        database(app).events().clear()
                        accountLosses(before)
                        needsAnchor = true
                        cleared.complete(true)
                    } catch (_: RuntimeException) {
                        cleared.complete(false)
                    }
                }
            } catch (_: RejectedExecutionException) {
                cleared.complete(false)
            }
        }
        cleared
    }
}

internal sealed interface DiagnosticHistoryRead {
    data class Retained(
        val state: JournalState, val boundaryMillis: Long, val events: Sequence<DiagnosticEvent>,
    ) : DiagnosticHistoryRead {
        val recordsMissing get() = state.losses.run { queueDropped != 0L || captureFailed != 0L || writeFailed != 0L }
    }

    data class Unavailable(val reason: DiagnosticJournal.SnapshotFailure) : DiagnosticHistoryRead
}

/** Retains just the latest command's receipt across diagnostics page lifetimes. */
internal class DiagnosticClear {
    private val latest = MutableStateFlow<Deferred<Boolean>?>(null)
    val receipts = latest.asStateFlow()

    @Synchronized
    fun request(enqueue: () -> Deferred<Boolean>) {
        if (latest.value?.isCompleted != false) latest.value = enqueue()
    }
}
