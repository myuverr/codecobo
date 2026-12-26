// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Owns broadcast freshness across operations and feeds the active setter's observation window. */
internal class CodecWriteReports<T : Any>(private val sameOutput: (T, T) -> Boolean = { a, b -> a == b }) {
    enum class Age { CURRENT, SUPERSEDED, PREVIOUS_CONNECTION }
    data class Cached<T>(val value: T, val age: Age, val currentOutput: T?)

    private data class Stamp(val generation: Long, val at: Long) {
        fun isLaterThan(other: Stamp) = generation > other.generation || generation == other.generation && at > other.at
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

    fun observedDirect(
        address: String, generation: Long, startedAt: Long, completedAt: Long, value: T, onSample: ((T) -> Unit)? = null,
    ) {
        lock.withLock {
            val peer = peers.getOrPut(address, ::Peer)
            // A straddling query can disqualify an ongoing correction, but cannot supply its template or a cache value.
            val straddled = peer.write?.supersedes(Stamp(generation, startedAt)) == true
            val read = Stamp(generation, completedAt)
            if (!straddled && peer.direct?.stamp?.isLaterThan(read) != true) {
                onSample?.invoke(value)
                peer.direct = Observation(read, value)
            }
            active?.takeIf { it.covers(address, generation, startedAt) }?.observe
                ?.invoke(value, if (straddled) startedAt else completedAt, !straddled)
        }
    }

    fun recentOutputAgrees(address: String, generation: Long, floor: Long, admit: () -> Boolean = { true },
        matches: (T) -> Boolean,
    ): Boolean = lock.withLock {
        val peer = peers[address] ?: return@withLock admit()
        fun conflicts(observation: Observation<T>?) = observation != null && observation.stamp.generation == generation &&
            observation.stamp.at > floor && !matches(observation.value)
        !conflicts(peer.broadcast) && !conflicts(peer.direct) && admit()
    }

    fun discardBefore(address: String, floor: Long) {
        lock.withLock {
            val peer = peers[address] ?: return
            if (peer.broadcast?.stamp?.at?.let { it <= floor } == true) peer.broadcast = null
        }
    }

    fun forget(address: String?) = lock.withLock {
        if (address == null) peers.clear() else peers.remove(address)
        if (active?.let { address == null || it.address == address } == true) {
            active = null
            changed.signalAll()
        }
    }

    /** Rejected admission leaves the previous window and freshness intact. Callbacks must stay local. */
    fun dispatch(address: String, generation: Long, clock: () -> Long,
        observe: ((T, Long, Boolean) -> Unit)? = null, cutoff: Long? = null,
        previous: Window? = null, onDispatch: (Long) -> Unit = {}, admit: () -> Boolean = { true },
    ): Window? = lock.withLock {
        if (previous != null && active !== previous || !admit()) return@withLock null
        val floor = clock()
        if (cutoff != null && floor - cutoff >= 0) return@withLock null
        onDispatch(floor)
        Window(address, generation, floor, previous?.operationFloor ?: floor, observe).also {
            peers.getOrPut(address, ::Peer).write = Stamp(generation, floor)
            active = it
            changed.signalAll()
        }
    }

    fun report(address: String, generation: Long, receivedAt: Long, value: T) = lock.withLock {
        val peer = peers.getOrPut(address, ::Peer)
        val received = Stamp(generation, receivedAt)
        if (peer.broadcast?.stamp?.isLaterThan(received) != true) peer.broadcast = Observation(received, value)
        active?.takeIf { it.covers(address, generation, receivedAt) }?.let { window ->
            window.observe?.invoke(value, receivedAt, false)
            if (receivedAt - window.floor > 0) {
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

    inner class Window(val address: String, val generation: Long, val floor: Long,
        internal val operationFloor: Long, internal val observe: ((T, Long, Boolean) -> Unit)?,
    ) : AutoCloseable {
        internal val reports = mutableListOf<Entry<T>>()

        internal fun covers(address: String, generation: Long, at: Long) =
            this.address == address && this.generation == generation && at - operationFloor > 0

        fun isCurrent(): Boolean = lock.withLock { active === this }

        fun <R : Any> whileCurrent(read: () -> R?): R? = lock.withLock {
            if (active === this) read() else null
        }

        fun awaitReport(nanos: Long): Boolean = lock.withLock {
            if (active === this && reports.isEmpty()) changed.awaitNanos(nanos)
            active === this && reports.isNotEmpty()
        }

        fun drain(): List<Entry<T>> = lock.withLock {
            if (active !== this) emptyList() else reports.sortedBy { it.receivedAt }.also { reports.clear() }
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
