// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Owns broadcast freshness across operations and feeds the active setter's observation window. */
internal class CodecWriteReports<T : Any>(private val sameOutput: (T, T) -> Boolean = { a, b -> a == b }) {
    enum class Age { CURRENT, SUPERSEDED, PREVIOUS_CONNECTION }
    data class Cached<T>(val value: T, val age: Age, val currentOutput: T?)

    private data class Stamp(val generation: Long, val at: Long) {
        fun isLaterThan(other: Stamp) = generation > other.generation ||
            generation == other.generation && at > other.at
    }
    private data class Observation<T>(val stamp: Stamp, val value: T)
    private data class Peer<T>(
        var broadcast: Observation<T>? = null,
        var write: Stamp? = null,
        var direct: Observation<T>? = null,
    )

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var active: Window? = null
    private var followUp: Pair<Window, (T) -> Unit>? = null
    private val peers = mutableMapOf<String, Peer<T>>()

    fun cached(address: String, generation: Long): Cached<T>? {
        val (broadcast, write, direct) = lock.withLock { peers[address]?.copy() } ?: return null
        val (received, value) = broadcast ?: return null
        val newerDirect = direct?.takeIf { it.stamp.supersedes(received) }?.value
        val age = when {
            received.generation != generation -> Age.PREVIOUS_CONNECTION
            write?.supersedes(received) == true -> Age.SUPERSEDED
            newerDirect != null && !sameOutput(newerDirect, value) -> Age.SUPERSEDED
            else -> Age.CURRENT
        }
        // A matching broadcast can supply capabilities, but the newer query supplies the opaque codec fields.
        return Cached(value, age, if (age == Age.CURRENT) newerDirect ?: value else null)
    }

    private fun Stamp.supersedes(received: Stamp) = generation == received.generation && at >= received.at

    fun observedDirect(
        address: String, generation: Long, startedAt: Long, completedAt: Long, value: T, onSample: ((T) -> Unit)? = null,
    ) {
        lock.withLock {
            val peer = peers.getOrPut(address, ::Peer)
            // A query that straddled a setter cannot discredit that setter's reports.
            if (peer.write?.supersedes(Stamp(generation, startedAt)) == true) return
            val read = Stamp(generation, completedAt)
            if (peer.direct?.stamp?.isLaterThan(read) != true) {
                onSample?.invoke(value)
                peer.direct = Observation(read, value)
            }
            observeFollowUp(address, generation, completedAt, value)
        }
    }

    /** Compare only observations made during or after the evidence being checked, not cached history. */
    fun outputAgreesSince(address: String, generation: Long, floor: Long, matches: (T) -> Boolean): Boolean = lock.withLock {
        val peer = peers[address] ?: return@withLock true
        fun conflicts(observed: Observation<T>?) = observed != null && observed.stamp.generation == generation &&
            observed.stamp.at > floor && !matches(observed.value)
        !conflicts(peer.broadcast) && !conflicts(peer.direct)
    }

    fun discardBefore(address: String, floor: Long) {
        lock.withLock {
            val peer = peers[address] ?: return
            if (peer.broadcast?.stamp?.at?.let { it <= floor } == true) peer.broadcast = null
        }
    }

    fun forget(address: String?) {
        lock.withLock {
            if (address == null) peers.clear() else peers.remove(address)
            if (address == null || followUp?.first?.address == address) followUp = null
        }
    }

    fun begin(address: String, generation: Long, floor: Long): Window = lock.withLock {
        Window(address, generation, floor).also {
            active = it
            changed.signalAll()
        }
    }

    fun report(address: String, generation: Long, receivedAt: Long, value: T) = lock.withLock {
        peers.getOrPut(address, ::Peer).broadcast = Observation(Stamp(generation, receivedAt), value)
        observeFollowUp(address, generation, receivedAt, value)
        active?.let { window ->
            if (address == window.address && generation == window.generation && receivedAt > window.floor) {
                window.reports += Entry(receivedAt, value)
                changed.signalAll()
            }
        }
    }

    private fun observeFollowUp(address: String, generation: Long, at: Long, value: T) {
        val (window, observe) = followUp ?: return
        if (window.address == address && window.generation == generation && at > window.floor) observe(value)
    }

    fun invalidate() = lock.withLock {
        active = null
        followUp = null
        changed.signalAll()
    }

    data class Entry<T>(val receivedAt: Long, val value: T)

    inner class Window(val address: String, val generation: Long, val floor: Long) : AutoCloseable {
        internal val reports = mutableListOf<Entry<T>>()
        private var dispatchedSequence: Long? = null

        fun isCurrent(): Boolean = lock.withLock { active === this }

        // Arm collection before admission; advance freshness only if the setter is about to run.
        fun markDispatched(sequence: Long, beforeMark: () -> Unit = {}) = lock.withLock {
            beforeMark()
            recordDispatch(sequence)
        }

        // These callbacks must be local. Runtime validity is checked after any wait for the report lock.
        fun markFollowUpDispatched(sequence: Long, evidenceCurrent: () -> Boolean, runtimeCurrent: () -> Boolean): Boolean =
            lock.withLock {
                if (active !== this || !evidenceCurrent() || !runtimeCurrent()) return@withLock false
                recordDispatch(sequence)
                true
            }

        private fun recordDispatch(sequence: Long) {
            dispatchedSequence = sequence
            peers.getOrPut(address, ::Peer).write = Stamp(generation, floor)
        }

        /** Follow-up observations survive closing the readback window, not releasing its receipt. */
        fun watchFollowUp(observe: (T) -> Unit): Boolean = lock.withLock {
            if (active !== this || dispatchedSequence == null) return@withLock false
            followUp = this to observe
            true
        }

        fun stopWatchingFollowUp() = lock.withLock {
            if (followUp?.first === this) followUp = null
        }

        fun <R : Any> withFollowUp(latestSetter: Long, read: () -> R?): R? = lock.withLock {
            if (followUp?.first !== this || dispatchedSequence != latestSetter || peers[address]?.write != Stamp(generation, floor)) null
            else read()
        }

        fun awaitReport(nanos: Long): Boolean = lock.withLock {
            if (active === this && reports.isEmpty()) changed.awaitNanos(nanos)
            active === this && reports.isNotEmpty()
        }

        fun drain(): List<Entry<T>> = lock.withLock {
            if (active !== this) emptyList() else reports.toList().also { reports.clear() }
        }

        override fun close() = lock.withLock {
            reports.clear()
            if (active === this) {
                active = null
                changed.signalAll()
            }
        }
    }
}
