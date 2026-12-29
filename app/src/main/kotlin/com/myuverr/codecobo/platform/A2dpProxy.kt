// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

/** Owns the platform registration, which is not cancellable until Android delivers its proxy. */
internal class A2dpProxy<P : Any>(
    private val request: (Callbacks<P>) -> Boolean,
    private val release: (P) -> Unit,
    private val schedule: (Runnable) -> Unit,
    private val cancel: (Runnable) -> Unit,
) {
    interface Callbacks<P> {
        fun connected(service: P)
        fun disconnected()
    }

    enum class Wait { IDLE, WAITING, RESTART_REQUIRED }
    data class Snapshot<P>(val service: P? = null, val generation: Long = 0, val wait: Wait = Wait.IDLE)

    @Volatile var snapshot = Snapshot<P>()
        private set
    private var observer: ((lostService: Boolean) -> Unit)? = null
    private var registration: Registration? = null

    @Synchronized fun attach(changed: (lostService: Boolean) -> Unit) {
        check(observer == null)
        observer = changed
    }

    @Synchronized fun detach() {
        observer = null
        // If no proxy was delivered, keep using the same registration on a later lease.
        registration?.let { current -> current.delivered?.let { retire(current); release(it) } }
    }

    @Synchronized fun bind(radioRestarted: Boolean = false) {
        if (observer == null || snapshot.service != null) return
        val current = registration
        if (current != null) {
            // The platform reconnects the existing registration when Bluetooth comes back on.
            if (radioRestarted) {
                current.cancelTimeout()
                current.awaitDelivery()
            }
            return
        }
        val next = Registration()
        registration = next
        next.awaitDelivery()
        var accepted = false
        try {
            accepted = request(next)
        } finally {
            if (!accepted && registration === next) retire(next)
        }
    }

    private fun retire(current: Registration) {
        registration = null
        current.cancelTimeout()
        val generation = if (snapshot.service == null) snapshot.generation else snapshot.generation + 1
        snapshot = Snapshot(generation = generation)
    }

    private inner class Registration : Callbacks<P> {
        var delivered: P? = null
            private set
        private var timeout: Runnable? = null

        fun awaitDelivery() {
            snapshot = snapshot.copy(wait = Wait.WAITING)
            val deadline = object : Runnable {
                override fun run() {
                    val changed = synchronized(this@A2dpProxy) {
                        if (registration !== this@Registration || timeout !== this) return
                        timeout = null
                        snapshot = snapshot.copy(wait = Wait.RESTART_REQUIRED)
                        observer
                    }
                    changed?.invoke(false)
                }
            }
            timeout = deadline
            schedule(deadline)
        }

        fun cancelTimeout() {
            timeout?.let(cancel)
            timeout = null
        }

        override fun connected(service: P) {
            val changed = synchronized(this@A2dpProxy) {
                val owned = registration === this
                if (owned && observer != null) {
                    cancelTimeout()
                    delivered = service
                    snapshot = Snapshot(service, snapshot.generation + 1)
                    observer
                } else {
                    if (owned) retire(this)
                    if (service !== delivered) release(service)
                    delivered = service
                    null
                }
            }
            changed?.invoke(false)
        }

        override fun disconnected() {
            val changed = synchronized(this@A2dpProxy) {
                if (registration !== this || snapshot.service == null) return
                snapshot = Snapshot(generation = snapshot.generation + 1)
                awaitDelivery()
                observer
            }
            changed?.invoke(true)
        }
    }
}
