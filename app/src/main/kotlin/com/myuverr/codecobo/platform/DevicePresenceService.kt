// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.annotation.SuppressLint
import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import com.myuverr.codecobo.core.CompanionPresence
import com.myuverr.codecobo.core.CompanionPresence.Transport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Companion-device callbacks enqueue storage checks without blocking the service thread. */
@Suppress("OVERRIDE_DEPRECATION") // These callbacks remain required on API 33–35.
class DevicePresenceService : CompanionDeviceService() {
    private val main = Handler(Looper.getMainLooper())
    private val events = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val associationRead = Dispatchers.IO.limitedParallelism(1)
    private val presence = CompanionPresence()
    private class PresentAssociation(val id: Int) {
        var address: String? = null
        @Volatile var present = true
    }

    private val associations = mutableMapOf<Int, PresentAssociation>()
    private var codecDevices = emptySet<PresentAssociation>()
    private val profileFacts by lazy { ProfileStore(this).facts() }
    private val statusPreferences by lazy { StatusNotifications.preferences(this) }
    private val statusChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "enabled" || key == null) reconcileCodec()
    }
    @Volatile private var lease: BluetoothRuntime.Lease? = null
    private var volumeObservation: AutoCloseable? = null
    @Volatile private var closed = false
    private var lastGeneration = 0L

    override fun onCreate() {
        super.onCreate()
        active = this
        volumeObservation = AbsoluteVolumeControl.get(this).observeInCompanion()
        statusPreferences.registerOnSharedPreferenceChangeListener(statusChanged)
        events.launch { profileFacts.collect { reconcileCodec() } }
        ServiceDiagnostics.record(this, "companion_presence", "connection.presence_handler_created")
    }

    private fun reconcileCodec(recheck: Boolean = true) {
        if (closed) return
        val status = StatusNotifications.enabled(this)
        val facts = profileFacts.value.facts
        val previous = codecDevices
        codecDevices = associations.values.filterTo(mutableSetOf()) {
            val address = it.address
            address != null && DevicePresence.publishedCodecDemand(status, facts, address) == true
        }
        observeCodecConnections()
        if (recheck) {
            for (target in codecDevices - previous) {
                val receipt = DeviceConnectionChecks.Completion(applicationContext, null)
                checkAssociation(target, receipt)
            }
        }
    }

    private fun checkAssociation(target: PresentAssociation, receipt: DeviceConnectionChecks.Completion, session: Long = 0) {
        val address = target.address ?: return
        if (closed || !target.present || receipt.isExpired) return
        DeviceConnectionChecks.associated(applicationContext, target.id, address, true, receipt, session) { target.present }
    }

    private fun observeCodecConnections() {
        if (codecDevices.isEmpty()) {
            lease?.close()
            lease = null
            return
        }
        if (lease != null) return
        lease = BluetoothRuntime.acquire(this, ::codecConnectionChanged)
        val current = requireNotNull(lease)
        lastGeneration = current.repository().connectionGeneration
        current.repository().bind()
    }

    private fun codecConnectionChanged() {
        val current = lease ?: return
        val repository = current.repository()
        val generation = repository.connectionGeneration
        if (closed || generation == lastGeneration) return
        lastGeneration = generation
        val app = applicationContext
        val receipt = DeviceConnectionChecks.Completion(app, null)
        val devices = codecDevices.associateWith { requireNotNull(it.address) }
        val facts = profileFacts
        // Qualify the wake-up from committed facts. The queued check still verifies pending sessions in Room.
        DeviceConnectionChecks.requestWithReceipt(app, null, false, true, "companion_connection_change", receipt) {
            if (closed || lease !== current || repository.connectionGeneration != generation) false
            else {
                val status = StatusNotifications.enabled(app)
                val committed = facts.value.facts
                devices.any { (target, address) ->
                    target.present && DevicePresence.publishedCodecDemand(status, committed, address) == true
                }
            }
        }
    }

    private fun event(id: Int, address: String?, appeared: Boolean, transport: Transport) {
        if (closed || id < 0) return
        val edge = presence.record(id, transport, appeared) ?: return
        val app = applicationContext
        val target = if (edge.present) associations.getOrPut(id) { PresentAssociation(id) }
            else associations.remove(id)?.also { it.present = false }
        if (!edge.present) reconcileCodec()

        val receipt = if (edge.checkCodec) DeviceConnectionChecks.Completion(app, null) else null
        RestoreTrace.event(this, receipt?.id.orEmpty(), "companion_presence", "connection.presence_received",
            "association=$id device=$address appeared=$appeared transport=$transport")
        AbsoluteVolumeControl.get(app).presenceEvent(address)
        if (receipt == null) return
        events.launch {
            val resolved = target?.address ?: withContext(associationRead) {
                if (receipt.isExpired) null else DevicePresence.resolve(app, id)
            }
            if (resolved == null) return@launch
            if (appeared) {
                if (target == null || !target.present) return@launch
                target.address = resolved
                reconcileCodec(recheck = false)
                if (target in codecDevices) checkAssociation(target, receipt)
            } else if (!receipt.isExpired) {
                DeviceConnectionChecks.associated(app, id, resolved, false, receipt, 0) { true }
            }
        }
    }

    // API 36+ observers use the typed association request. AOSP can send both callbacks
    // for it; older callbacks do not identify which transport changed.
    override fun onDeviceAppeared(info: AssociationInfo) {
        if (Build.VERSION.SDK_INT < 36)
            event(info.id, info.deviceMacAddress?.toString(), true, Transport.LEGACY)
    }

    override fun onDeviceDisappeared(info: AssociationInfo) {
        if (Build.VERSION.SDK_INT < 36)
            event(info.id, info.deviceMacAddress?.toString(), false, Transport.LEGACY)
    }

    @RequiresApi(36)
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        val (transport, appeared) = when (event.event) {
            DevicePresenceEvent.EVENT_BT_CONNECTED -> Transport.CLASSIC to true
            DevicePresenceEvent.EVENT_BT_DISCONNECTED -> Transport.CLASSIC to false
            DevicePresenceEvent.EVENT_BLE_APPEARED -> Transport.LE to true
            DevicePresenceEvent.EVENT_BLE_DISAPPEARED -> Transport.LE to false
            else -> return
        }
        event(event.associationId, null, appeared, transport)
    }

    override fun onDestroy() {
        closed = true
        if (active === this) active = null
        associations.values.forEach { it.present = false }
        statusPreferences.unregisterOnSharedPreferenceChangeListener(statusChanged)
        events.cancel()
        volumeObservation?.close()
        lease?.close()
        ServiceDiagnostics.record(this, "companion_presence", "connection.presence_handler_destroyed")
        super.onDestroy()
    }

    companion object {
        @SuppressLint("StaticFieldLeak") // The bound instance clears this identity in onDestroy.
        @Volatile private var active: DevicePresenceService? = null

        internal fun connectionCommitted(address: String, session: Long, probeVersion: Long) {
            val service = active ?: return
            val receipt = DeviceConnectionChecks.Completion(service.applicationContext, null, probeVersion)
            service.main.post {
                val target = service.codecDevices.firstOrNull { it.address == address }
                if (active === service && target != null && receipt.canRestore())
                    service.checkAssociation(target, receipt, session)
            }
        }
    }
}
