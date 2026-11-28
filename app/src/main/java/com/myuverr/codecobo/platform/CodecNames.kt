// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.bluetooth.BluetoothCodecConfig
import android.content.res.Resources
import android.os.Build
import com.myuverr.codecobo.R
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.DeviceProfile
import org.lsposed.hiddenapibypass.HiddenApiBypass

internal object CodecNames {
    fun actual(resources: Resources, snapshot: BluetoothRepository.Snapshot): String =
        label(resources, snapshot.actual.id, snapshot.actualConfig)

    fun saved(resources: Resources, profile: DeviceProfile): String =
        usableName(profile.codecName) ?: fallback(resources, profile.request.id)

    fun candidates(resources: Resources, snapshot: BluetoothRepository.Snapshot, ids: List<CodecId>): Map<CodecId, String> {
        val names = ids.associateWith {
            label(resources, it, snapshot.candidateConfigs[it.key])
        }
        val counts = names.values.groupingBy { it }.eachCount()
        return names.mapValues { (id, name) -> if (counts.getValue(name) > 1) "$name #${id.rawValue}" else name }
    }

    private fun label(resources: Resources, id: CodecId?, config: BluetoothCodecConfig?): String {
        val system = if (id != null && config != null) systemName(config, id) else null
        return usableName(system) ?: fallback(resources, id)
    }

    fun fallback(resources: Resources, id: CodecId?): String = if (id == null) {
        resources.getString(R.string.notice_unknown)
    } else resources.getString(R.string.notification_codec_unknown, id.rawValue)

    internal fun usableName(name: String?): String? = name?.trim()?.takeUnless {
        it.isEmpty() || it.equals("Unknown", ignoreCase = true) ||
            it.equals("INVALID CODEC", ignoreCase = true) || it.startsWith("UNKNOWN CODEC(", ignoreCase = true)
    }

    private fun systemName(config: BluetoothCodecConfig, id: CodecId): String? = try {
        when (id) {
            is CodecId.Legacy -> HiddenApiBypass.invoke(
                BluetoothCodecConfig::class.java, null, "getCodecName", id.type,
            ) as? String
            is CodecId.Extended -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                config.extendedCodecType?.codecName
            } else null
        }
    } catch (_: ReflectiveOperationException) {
        null
    } catch (_: RuntimeException) {
        null
    } catch (_: LinkageError) {
        null
    }
}
