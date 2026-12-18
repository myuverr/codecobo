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

    fun associated(address: String?): Boolean {
        if (manager == null || address == null) return false
        return manager.myAssociations.any { info ->
            normalAssociation(info) && info.deviceMacAddress?.toString().equals(address, ignoreCase = true)
        }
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
        fun normalAssociation(info: AssociationInfo): Boolean {
            if (Build.VERSION.SDK_INT >= 35) return !info.isSelfManaged
            return try {
                !(HiddenApiBypass.invoke(AssociationInfo::class.java, info, "isSelfManaged") as Boolean)
            } catch (_: ReflectiveOperationException) {
                false
            } catch (_: RuntimeException) {
                false
            } catch (_: LinkageError) {
                false
            }
        }
    }
}
