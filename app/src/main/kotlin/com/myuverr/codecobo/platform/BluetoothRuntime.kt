// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.IdentityHashMap

/** Shares the A2DP registration and, while it is leased, one connection cache. */
@SuppressLint("MissingPermission")
object BluetoothRuntime {
    private val main = Handler(Looper.getMainLooper())
    private val entries = IdentityHashMap<Context, Entry>()
    private const val ProxyDeliveryTimeoutMillis = 15_000L

    internal class Entry(private val context: Context) {
        val owners = mutableListOf<Lease>()
        var repository: BluetoothRepository? = null
        private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        private val profile = A2dpProxy<BluetoothA2dp>(
            request = { callbacks ->
                adapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, service: BluetoothProfile) =
                        callbacks.connected(service as BluetoothA2dp)
                    override fun onServiceDisconnected(profile: Int) = callbacks.disconnected()
                }, BluetoothProfile.A2DP) == true
            },
            release = { adapter?.closeProfileProxy(BluetoothProfile.A2DP, it) },
            schedule = { main.postDelayed(it, ProxyDeliveryTimeoutMillis) },
            cancel = main::removeCallbacks,
        )

        fun getOrCreateRepository() = repository ?: BluetoothRepository(context, adapter, profile, ::changed)
            .also { repository = it }

        private fun changed(source: BluetoothRepository) {
            val snapshot = synchronized(entries) { if (source === repository) owners.toList() else emptyList() }
            for (owner in snapshot) owner.notifyChanged()
        }
    }

    class Lease internal constructor(
        private val entry: Entry, private val repository: BluetoothRepository, private val changed: Runnable,
    ) : AutoCloseable {
        @Volatile private var closed = false
        internal var expiry: Runnable? = null

        fun repository(): BluetoothRepository = repository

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
                    entry.repository = null
                    repository.close()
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
            val owner = Lease(entry, entry.getOrCreateRepository(), changed)
            entry.owners.add(owner)
            for (previous in entry.owners.toList()) {
                if (previous.expiry != null) previous.close()
            }
            owner
        }
    }
}
