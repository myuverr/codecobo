// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.IntentSender
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.lsposed.hiddenapibypass.HiddenApiBypass

/** CDM associations are separate from Bluetooth pairing. */
internal class CompanionAssociations(context: Context) {
    private val app = context.applicationContext
    private val manager = context.getSystemService(CompanionDeviceManager::class.java)

    enum class Observation { SERVICE_UNAVAILABLE, ADDRESS_UNAVAILABLE, NO_NORMAL_MATCH, ASSOCIATED }

    fun associated(address: String?) = association(address) == Observation.ASSOCIATED

    fun association(address: String?): Observation {
        if (manager == null) return Observation.SERVICE_UNAVAILABLE
        if (address == null) return Observation.ADDRESS_UNAVAILABLE
        val found = manager.myAssociations.any { info ->
            normalAssociation(info) && info.deviceMacAddress?.toString().equals(address, ignoreCase = true)
        }
        return if (found) Observation.ASSOCIATED else Observation.NO_NORMAL_MATCH
    }

    fun request(address: String, pending: (IntentSender) -> Unit, created: () -> Unit, result: (String) -> Unit) {
        if (manager == null) {
            result("Companion device service unavailable")
            return
        }
        val filter = BluetoothDeviceFilter.Builder().setAddress(address).build()
        val request = AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(true).build()
        manager.associate(request, object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(sender: IntentSender) {
                pending(sender)
            }

            override fun onAssociationCreated(association: AssociationInfo) {
                DevicePresence.sync(app)
                created()
            }

            override fun onFailure(error: CharSequence?) {
                result("Device association incomplete: $error")
            }
        }, Handler(Looper.getMainLooper()))
    }

    companion object {
        fun readOwn(context: Context): List<AssociationInfo>? =
            context.getSystemService(CompanionDeviceManager::class.java)?.myAssociations

        fun normalAssociation(info: AssociationInfo): Boolean = selfManaged(info) == false

        fun selfManaged(info: AssociationInfo): Boolean? {
            if (Build.VERSION.SDK_INT >= 35) return info.isSelfManaged
            return try {
                HiddenApiBypass.invoke(AssociationInfo::class.java, info, "isSelfManaged") as Boolean
            } catch (_: ReflectiveOperationException) {
                null
            } catch (_: RuntimeException) {
                null
            } catch (_: LinkageError) {
                null
            }
        }
    }
}
