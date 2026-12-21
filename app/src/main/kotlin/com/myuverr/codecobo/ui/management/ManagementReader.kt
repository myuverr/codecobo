// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.management

import android.companion.AssociationInfo
import android.content.Context
import android.content.pm.PackageManager
import com.myuverr.codecobo.R
import com.myuverr.codecobo.core.normalizeBluetoothAddress
import com.myuverr.codecobo.platform.BatterySettings
import com.myuverr.codecobo.platform.CompanionAssociations

class ManagementReader(context: Context) {
    private val app = context.applicationContext

    fun read(): ManagementData {
        val associations = readOwnAssociations(app)
        val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(0))
        return ManagementData(
            associations = associations.records.map {
                OwnAssociation(it.id, normalizeBluetoothAddress(it.deviceMacAddress?.toString()), it.displayName?.toString())
            },
            associationError = associations.error,
            batteryExempt = BatterySettings.alreadyExempt(app),
            version = info.versionName ?: app.getString(R.string.notice_version_unknown),
        )
    }
}

private data class AssociationRead(val records: List<AssociationInfo>, val error: String? = null)

private fun readOwnAssociations(context: Context): AssociationRead = try {
    val records = CompanionAssociations.readOwn(context)
    if (records == null) AssociationRead(emptyList(), "unavailable")
    else AssociationRead(records)
} catch (error: RuntimeException) {
    AssociationRead(emptyList(), "failed exception=${error.javaClass.name}")
}
