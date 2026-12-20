// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.app.ActivityManager
import android.content.Context
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** A stuck ActivityManager call must not keep the journal or the report waiting for it. */
internal object DiagnosticProcessEvidence {
    private val worker = ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, ArrayBlockingQueue(2),
        { job -> Thread(job, "diagnostic-process-evidence").apply { isDaemon = true } },
    ).apply { allowCoreThreadTimeOut(true) }

    fun publishIdentity(context: Context, process: String) {
        try {
            worker.execute {
                try {
                    context.getSystemService(ActivityManager::class.java)
                        ?.setProcessStateSummary(process.toByteArray(Charsets.US_ASCII))
                } catch (_: RuntimeException) {
                    // Exit records can still be reported without exact instance correlation.
                }
            }
        } catch (_: RejectedExecutionException) {
            // Optional Android evidence; the journal remains usable.
        }
    }

    fun <T> read(query: () -> T): T {
        val result = FutureTask(query)
        try {
            worker.execute(result)
            return result.get(750, TimeUnit.MILLISECONDS)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Process query interrupted", error)
        } catch (error: TimeoutException) {
            throw IOException("Process query timed out", error)
        } catch (error: ExecutionException) {
            throw IOException("Process query failed", error.cause)
        } finally {
            // Withdraw queued work without assuming an in-flight Binder call can be interrupted.
            result.cancel(false)
            worker.remove(result)
        }
    }
}
