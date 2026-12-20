// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.IdentityHashMap

/** Shares one A2DP proxy and cache across process-local clients. */
object BluetoothRuntime {
    private val main = Handler(Looper.getMainLooper())
    private val entries = IdentityHashMap<Context, Entry>()

    internal class Entry(val context: Context) {
        val owners = mutableListOf<Lease>()
        val repository = BluetoothRepository(context, ::changed)

        private fun changed() {
            val snapshot = synchronized(entries) { owners.toList() }
            for (owner in snapshot) owner.notifyChanged()
        }
    }

    class Lease internal constructor(private val entry: Entry, private val changed: Runnable) : AutoCloseable {
        @Volatile private var closed = false
        internal var expiry: Runnable? = null

        fun repository(): BluetoothRepository = entry.repository

        internal fun notifyChanged() {
            if (!closed) changed.run()
        }

        override fun close() {
            synchronized(entries) {
                if (closed) return
                closed = true
                entry.owners.remove(this)
                expiry?.let(main::removeCallbacks)
                if (entry.owners.isEmpty()) {
                    entries.remove(entry.context)
                    entry.repository.close()
                }
            }
        }
    }

    /** Keeps the proxy briefly for a succeeding client. */
    internal fun handoff(context: Context) {
        synchronized(entries) {
            val guard = acquire(context) {}
            val expiry = Runnable(guard::close)
            guard.expiry = expiry
            main.postDelayed(expiry, 5_000)
        }
    }

    internal fun existing(context: Context): BluetoothRepository? =
        synchronized(entries) { entries[context.applicationContext]?.repository }

    fun acquire(context: Context, changed: Runnable): Lease {
        val app = context.applicationContext
        return synchronized(entries) {
            val entry = entries.computeIfAbsent(app, ::Entry)
            val owner = Lease(entry, changed)
            entry.owners.add(owner)
            for (previous in entry.owners.toList()) {
                if (previous.expiry != null) previous.close()
            }
            owner
        }
    }
}
