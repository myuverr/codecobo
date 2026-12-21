// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Parcelable
import android.os.SystemClock
import com.myuverr.codecobo.core.VolumeBehavior
import com.myuverr.codecobo.core.normalizeBluetoothAddress
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper

/** The platform's A2DP behavior is shared; the address is not a private state key. */
@SuppressLint("PrivateApi") // There is no public volume-behavior API for this operation.
internal class AbsoluteVolumeAudio(context: Context) {
    private val serviceClass = Class.forName("android.media.IAudioService")
    private val attributesClass = Class.forName("android.media.AudioDeviceAttributes")
    private val caller = if (Shizuku.getUid() == ShellUid) "com.android.shell" else context.packageName
    private val original = HiddenApiBypass.invoke(Class.forName("android.os.ServiceManager"), null,
        "getService", Context.AUDIO_SERVICE) as? IBinder ?: error("AudioService unavailable")
    private val stubClass = Class.forName("android.media.IAudioService\$Stub")
    private val service = asAudioService(ShizukuBinderWrapper(original))

    // Use raw attributes, not the public method that drops unmatched routes when joining audio ports.
    fun routedA2dp(): Set<String?> = a2dp(call("getDevicesForAttributes", Media) as List<*>)

    private fun a2dp(devices: List<*>): Set<String?> = buildSet {
        for (device in devices) {
            checkNotNull(device)
            val type = HiddenApiBypass.invoke(attributesClass, device, "getType") as Int
            if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                val address = HiddenApiBypass.invoke(attributesClass, device, "getAddress") as? String
                add(normalizeBluetoothAddress(address)?.takeUnless { it in UnknownAddresses })
            }
        }
    }

    fun read(address: String): VolumeBehavior = when (call("getDeviceVolumeBehavior", attributes(address))) {
        Variable -> VolumeBehavior.VARIABLE
        Absolute -> VolumeBehavior.ABSOLUTE
        else -> VolumeBehavior.OTHER
    }

    fun disable(address: String, receipt: (requested: Int, started: Long, failure: Throwable?) -> Unit) {
        val device = attributes(address)
        val requested = Variable
        val started = SystemClock.elapsedRealtime()
        try {
            call("setDeviceVolumeBehavior", device, requested, caller)
        } catch (error: Exception) {
            receipt(requested, started, error)
            throw error
        } catch (error: LinkageError) {
            receipt(requested, started, error)
            throw error
        }
        receipt(requested, started, null)
    }

    /** The callback identifies transitions, but is not sufficient evidence for a write. */
    fun watchMediaRoute(changed: (Set<String?>) -> Unit, failed: (Throwable) -> Unit): AutoCloseable {
        val descriptor = "android.media.IDevicesForAttributesCallback"
        val stub = Class.forName("$descriptor\$Stub")
        val transaction = IBinder.FIRST_CALL_TRANSACTION
        check(HiddenApiBypass.invoke(stub, null, "getDefaultTransactionName", transaction) ==
            "onDevicesForAttributesChanged") { "Unrecognized routing callback interface" }
        val creator = HiddenApiBypass.getStaticFields(attributesClass).first { it.name == "CREATOR" }
            .apply { isAccessible = true }.get(null) as Parcelable.Creator<*>
        val receiver = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != transaction) return super.onTransact(code, data, reply, flags)
                data.enforceInterface(descriptor)
                if (Binder.getCallingUid() != SystemUid) return true
                try {
                    data.readTypedObject(AudioAttributes.CREATOR)
                    if (!data.readBoolean()) changed(a2dp(checkNotNull(data.createTypedArrayList(creator))))
                } catch (error: Exception) {
                    failed(error)
                } catch (error: LinkageError) {
                    failed(error)
                }
                return true
            }
        }
        val callback = checkNotNull(HiddenApiBypass.invoke(stub, null, "asInterface", receiver))
        call("addOnDevicesForAttributesChangedListener", Media, callback)
        // AOSP unregisters by callback Binder identity, even after the Shizuku connection is lost.
        return AutoCloseable {
            HiddenApiBypass.invoke(serviceClass, asAudioService(original), "removeOnDevicesForAttributesChangedListener", callback)
        }
    }

    private fun attributes(address: String) = HiddenApiBypass.newInstance(attributesClass,
        OutputRole, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, address)

    private fun asAudioService(binder: IBinder) =
        checkNotNull(HiddenApiBypass.invoke(stubClass, null, "asInterface", binder))

    private fun call(method: String, vararg args: Any) = HiddenApiBypass.invoke(serviceClass, service, method, *args)

    companion object {
        private val Media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        private val UnknownAddresses = setOf("00:00:00:00:00:00", "02:00:00:00:00:00")
        // Hidden AudioDeviceAttributes / AudioManager protocol constants (AOSP 13–17).
        private const val OutputRole = 2
        private const val Variable = 0
        private const val Absolute = 3
        private const val ShellUid = 2000
        private const val RootUid = 0
        private const val SystemUid = 1000

        fun observeUidSupport(): Boolean? = Shizuku.getUid().takeIf { it >= 0 }?.let { it == ShellUid || it == RootUid }

        fun ready(): Boolean = ShizukuBridge.authorized() && runCatching {
            observeUidSupport() == true
        }.getOrDefault(false)
    }
}
