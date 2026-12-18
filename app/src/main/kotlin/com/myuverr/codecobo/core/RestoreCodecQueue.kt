// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

/** Main owns the queue. A cancelled batch loses its work, but not the in-flight executor slot. */
internal class RestoreCodecQueue<T> {
    class Batch<T> {
        @Volatile var cancelled = false
            private set
        internal val waiting = ArrayDeque<T>()
        private var lease: WriteArbiter.Lease? = null

        @Synchronized
        fun eligible(arbiter: WriteArbiter, probeVersion: Long) =
            !cancelled && arbiter.automaticEligible(probeVersion)

        @Synchronized
        fun acquire(arbiter: WriteArbiter, probeVersion: Long): WriteArbiter.Lease? {
            if (cancelled) return null
            check(lease == null)
            return arbiter.automatic(probeVersion)?.also { lease = it }
        }

        @Synchronized
        fun admitSetter(candidate: WriteArbiter.Lease): Boolean =
            !cancelled && lease === candidate && candidate.beginAutomaticSetter()

        @Synchronized
        fun release(candidate: WriteArbiter.Lease) {
            candidate.close()
            if (lease === candidate) lease = null
        }

        @Synchronized
        internal fun revoke() {
            cancelled = true
            lease?.close()
            lease = null
        }
    }

    class Run<T>(val batch: Batch<T>, val request: T)

    var batch: Batch<T>? = null
        private set
    private var inFlight: Run<T>? = null

    val pending: Int
        get() = batch?.let { it.waiting.size + if (inFlight?.batch === it) 1 else 0 } ?: 0

    fun enqueue(request: T): Batch<T> {
        val current = batch ?: Batch<T>().also { batch = it }
        current.waiting.addLast(request)
        return current
    }

    fun take(): Run<T>? {
        if (inFlight != null) return null
        val current = batch ?: return null
        val request = current.waiting.removeFirstOrNull() ?: return null
        return Run(current, request).also { inFlight = it }
    }

    fun finish(run: Run<T>) {
        check(inFlight === run)
        inFlight = null
        if (batch === run.batch && run.batch.waiting.isEmpty()) batch = null
    }

    fun cancel() {
        batch?.let {
            it.revoke()
            it.waiting.clear()
        }
        batch = null
    }
}
