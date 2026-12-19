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

    fun observedDirect(address: String, generation: Long, startedAt: Long, completedAt: Long, value: T) {
        lock.withLock {
            val peer = peers.getOrPut(address, ::Peer)
            // A query that straddled a setter cannot discredit that setter's reports.
            if (peer.write?.supersedes(Stamp(generation, startedAt)) == true) return
            val read = Stamp(generation, completedAt)
            if (peer.direct?.stamp?.isLaterThan(read) != true) peer.direct = Observation(read, value)
        }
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
        active?.let { window ->
            if (address == window.address && generation == window.generation && receivedAt > window.floor) {
                window.reports += Entry(receivedAt, value)
                changed.signalAll()
            }
        }
    }

    fun invalidate() = lock.withLock {
        active = null
        changed.signalAll()
    }

    data class Entry<T>(val receivedAt: Long, val value: T)

    inner class Window(val address: String, val generation: Long, val floor: Long) : AutoCloseable {
        internal val reports = mutableListOf<Entry<T>>()

        fun isCurrent(): Boolean = lock.withLock { active === this }

        // Arm collection before admission; advance freshness only if the setter is about to run.
        fun markDispatched() = lock.withLock {
            peers.getOrPut(address, ::Peer).write = Stamp(generation, floor)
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
