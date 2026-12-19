// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

/** Process-wide write arbitration; manual work preempts automatic work, never a probe. */
class WriteArbiter {
    companion object {
        val SHARED = WriteArbiter()
    }

    internal enum class Kind { MANUAL, AUTOMATIC, PROBE }

    private var owner: Lease? = null
    // An admitted system call survives revocation of its business lease.
    private var automaticSetter: Lease? = null
    private var probeVersion = 0L

    inner class Lease internal constructor(internal val kind: Kind) : AutoCloseable {
        fun current(): Boolean = synchronized(this@WriteArbiter) { owner === this }

        internal fun beginAutomaticSetter(): Boolean = synchronized(this@WriteArbiter) {
            if (kind != Kind.AUTOMATIC || owner !== this || automaticSetter != null) return false
            automaticSetter = this
            true
        }

        fun finishAutomaticSetter() {
            synchronized(this@WriteArbiter) {
                if (automaticSetter === this) automaticSetter = null
            }
        }

        override fun close() {
            synchronized(this@WriteArbiter) {
                if (owner === this) {
                    owner = null
                    if (kind == Kind.PROBE) probeVersion++
                }
            }
        }
    }

    @Synchronized
    fun manual(): Lease? {
        if (probing()) return null
        return Lease(Kind.MANUAL).also { owner = it }
    }

    @Synchronized
    fun probe(): Lease? {
        if (owner != null || automaticSetter != null) return null
        probeVersion++
        return Lease(Kind.PROBE).also { owner = it }
    }

    @Synchronized
    fun probing(): Boolean = owner?.kind == Kind.PROBE

    /** Queued observations or restore requests must not cross either edge of a probe. */
    @Synchronized
    fun probeVersion(): Long = probeVersion

    @Synchronized
    fun automaticEligible(queuedProbeVersion: Long): Boolean = queuedProbeVersion == probeVersion && !probing()

    @Synchronized
    fun automatic(queuedProbeVersion: Long): Lease? {
        if (!automaticEligible(queuedProbeVersion) || owner != null || automaticSetter != null) return null
        return Lease(Kind.AUTOMATIC).also { owner = it }
    }

    @Synchronized
    fun cancelAutomatic() {
        if (owner?.kind == Kind.AUTOMATIC) owner = null
    }
}
