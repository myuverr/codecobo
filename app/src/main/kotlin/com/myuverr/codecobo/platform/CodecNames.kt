// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.content.res.Resources
import com.myuverr.codecobo.R
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.DeviceProfile
import com.myuverr.codecobo.core.LhdcCodec

internal object CodecNames {
    fun actual(resources: Resources, snapshot: BluetoothRepository.Snapshot): String =
        label(resources, snapshot.actual.id, snapshot.actual.systemName)

    fun saved(resources: Resources, profile: DeviceProfile): String =
        lhdcName(profile.request.id) ?: usableName(profile.codecName)
            ?: fallback(resources, profile.request.id)

    fun candidates(resources: Resources, snapshot: BluetoothRepository.Snapshot, ids: List<CodecId>): Map<CodecId, String> {
        val rows = snapshot.capabilities.distinctBy { it.id.key }.associateBy { it.id.key }
        val names = ids.associateWith { label(resources, it, rows[it.key]?.systemName) }
        val counts = names.values.groupingBy { it }.eachCount()
        return names.mapValues { (id, name) -> if (counts.getValue(name) > 1) "$name #${id.rawValue}" else name }
    }

    private fun label(resources: Resources, id: CodecId?, systemName: String?): String =
        lhdcName(id) ?: usableName(systemName) ?: fallback(resources, id)

    fun fallback(resources: Resources, id: CodecId?): String = if (id == null) {
        resources.getString(R.string.notice_unknown)
    } else resources.getString(R.string.notification_codec_unknown, id.rawValue)

    internal fun usableName(name: String?): String? = name?.trim()?.takeUnless {
        it.isEmpty() || it.equals("Unknown", ignoreCase = true) ||
            it.equals("INVALID CODEC", ignoreCase = true) || it.startsWith("UNKNOWN CODEC(", ignoreCase = true)
    }

    internal fun lhdcName(id: CodecId?): String? = lhdcVersionName(LhdcCodec.fromId(id))

    internal fun lhdcVersionName(codec: LhdcCodec?): String? = when (codec) {
        LhdcCodec.V1 -> "LHDC V1"
        LhdcCodec.LL -> "LHDC LL"
        LhdcCodec.V1_LL -> "LHDC V1/LL"
        LhdcCodec.V2 -> "LHDC V2"
        LhdcCodec.V34 -> "LHDC V3/4"
        LhdcCodec.V5 -> "LHDC V5"
        LhdcCodec.UNKNOWN, null -> null
    }
}
