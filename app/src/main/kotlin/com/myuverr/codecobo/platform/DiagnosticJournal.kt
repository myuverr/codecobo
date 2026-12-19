// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.content.Context
import android.util.Log
import androidx.room.Room
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Owns diagnostic I/O only; profile commits never share this queue or database. */
internal object DiagnosticJournal {
    const val MAX_ENTRIES = 160
    const val MAX_LINE = 480
    const val WAIT_MILLIS = 10_000L
    private val writer = ThreadPoolExecutor(
        1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(512),
        { task -> Thread(task, "diagnostics-io").apply { isDaemon = true } },
    )
    private val queueDrops = AtomicLong()
    private val storageFailures = AtomicLong()
    private var database: DiagnosticDatabase? = null
    val clears = DiagnosticClear()

    data class Snapshot(
        val lines: List<String>, val dropped: Long,
        val queueDropped: Long, val failures: Long,
    )

    private fun database(context: Context): DiagnosticDatabase {
        database?.let { return it }
        val opened = Room.databaseBuilder(context.applicationContext, DiagnosticDatabase::class.java, "diagnostics.db").build()
        try {
            opened.runInTransaction {
                val dao = opened.events()
                if (dao.state() == null) dao.putState(JournalState())
            }
        } catch (error: RuntimeException) {
            opened.close()
            throw error
        }
        database = opened
        return opened
    }

    fun append(context: Context, line: String) {
        val app = context.applicationContext
        try {
            writer.execute {
                try {
                    database(app).events().append(line, MAX_ENTRIES)
                } catch (_: RuntimeException) {
                    storageFailures.incrementAndGet()
                    Log.w("RestoreTrace", "Diagnostic write unavailable")
                }
            }
        } catch (_: RejectedExecutionException) {
            queueDrops.incrementAndGet()
        }
    }

    fun snapshot(context: Context): Snapshot {
        val app = context.applicationContext
        val future = FutureTask {
            val dao = database(app).events()
            val state = checkNotNull(dao.state())
            val lines = dao.events().map(DiagnosticEvent::line)
            Snapshot(lines, state.dropped, queueDrops.get(), storageFailures.get())
        }
        writer.execute(future)
        try {
            return future.get(WAIT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (error: InterruptedException) {
            future.cancel(false)
            writer.remove(future)
            Thread.currentThread().interrupt()
            throw IllegalStateException("Diagnostic snapshot interrupted", error)
        } catch (error: ExecutionException) {
            throw IllegalStateException("Diagnostic snapshot unavailable", error.cause)
        } catch (error: TimeoutException) {
            future.cancel(false)
            writer.remove(future)
            throw IllegalStateException("Diagnostic snapshot deadline exceeded", error)
        }
    }

    fun clear(context: Context) = clears.request {
        val app = context.applicationContext
        val cleared = CompletableDeferred<Boolean>()
        try {
            writer.execute {
                try {
                    database(app).events().clear()
                    queueDrops.set(0)
                    storageFailures.set(0)
                    cleared.complete(true)
                } catch (_: RuntimeException) {
                    storageFailures.incrementAndGet()
                    Log.w("RestoreTrace", "Diagnostic clear unavailable")
                    cleared.complete(false)
                }
            }
        } catch (_: RejectedExecutionException) {
            storageFailures.incrementAndGet()
            Log.w("RestoreTrace", "Diagnostic clear queue full")
            cleared.complete(false)
        }
        cleared
    }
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
