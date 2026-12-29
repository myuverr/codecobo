// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

/** Owns the platform registration, which is not cancellable until Android delivers its proxy. */
internal class A2dpProxy<P : Any>(
    private val request: (Callbacks<P>) -> Boolean,
    private val release: (P) -> Unit,
) {
    interface Callbacks<P> {
        fun connected(service: P)
        fun disconnected()
    }

    data class Snapshot<P>(val service: P? = null, val generation: Long = 0, val awaitingDelivery: Boolean = false)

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
        registration?.let { current -> current.delivered?.let { retire(); release(it) } }
    }

    @Synchronized fun bind() {
        if (observer == null || registration != null) return
        val next = Registration()
        registration = next
        snapshot = snapshot.copy(awaitingDelivery = true)
        var accepted = false
        try {
            accepted = request(next)
        } finally {
            if (!accepted && registration === next) retire()
        }
    }

    private fun retire() {
        registration = null
        val generation = if (snapshot.service == null) snapshot.generation else snapshot.generation + 1
        snapshot = Snapshot(generation = generation)
    }

    private inner class Registration : Callbacks<P> {
        var delivered: P? = null
            private set

        override fun connected(service: P) {
            val changed = synchronized(this@A2dpProxy) {
                val owned = registration === this
                if (owned && observer != null) {
                    delivered = service
                    snapshot = Snapshot(service, snapshot.generation + 1)
                    observer
                } else {
                    if (owned) retire()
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
                snapshot = Snapshot(generation = snapshot.generation + 1, awaitingDelivery = true)
                observer
            }
            changed?.invoke(true)
        }
    }
}
