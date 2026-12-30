// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.app.Activity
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

internal enum class ConsentResult {
    ACCEPTED, CANCELLED, FAILED, LAUNCH_FAILED;

    companion object {
        fun activityResult(code: Int) = when (code) {
            Activity.RESULT_OK -> ACCEPTED
            // RESULT_USER_REJECTED was made public on API 34; CDM also used 1 on Android 13.
            Activity.RESULT_CANCELED, 1 -> CANCELLED
            else -> FAILED
        }
    }
}

/** CDM associations are separate from Bluetooth pairing. */
internal class CompanionAssociations(context: Context) {
    private val app = context.applicationContext
    private val manager = context.getSystemService(CompanionDeviceManager::class.java)

    enum class Observation { SERVICE_UNAVAILABLE, ADDRESS_UNAVAILABLE, UNKNOWN_MATCH, NO_NORMAL_MATCH, ASSOCIATED }

    /** Once the system prompt opens, its activity result owns the outcome regardless of CDM callback order. */
    class PromptResult(private val result: (ConsentResult, String) -> Unit) {
        private var launched = false

        fun launch(open: ((ConsentResult) -> Unit) -> Unit) {
            if (launched) return
            launched = true
            open { result(it, "") }
        }

        fun failedBeforeLaunch(error: String) {
            if (!launched) result(ConsentResult.FAILED, error)
        }
    }

    fun associated(address: String?) = association(address) == Observation.ASSOCIATED

    fun association(address: String?): Observation {
        if (manager == null) return Observation.SERVICE_UNAVAILABLE
        if (address == null) return Observation.ADDRESS_UNAVAILABLE
        var unknown = false
        for (info in manager.myAssociations) {
            if (!info.deviceMacAddress?.toString().equals(address, ignoreCase = true)) continue
            when (selfManaged(info)) {
                false -> return Observation.ASSOCIATED
                null -> unknown = true
                true -> Unit
            }
        }
        return if (unknown) Observation.UNKNOWN_MATCH else Observation.NO_NORMAL_MATCH
    }

    fun request(address: String, diagnostic: DiagnosticOperation, pending: (IntentSender) -> Unit, failed: (String) -> Unit) {
        if (manager == null) {
            failed("Companion device service unavailable")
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
                diagnostic.event("association.system_created_callback")
            }

            override fun onFailure(error: CharSequence?) {
                failed(error?.toString().orEmpty())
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
