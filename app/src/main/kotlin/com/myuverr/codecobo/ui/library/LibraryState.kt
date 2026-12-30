// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.library

import androidx.navigation3.runtime.NavKey
import com.myuverr.codecobo.controller.ScreenState
import com.myuverr.codecobo.controller.SubmissionFeedback
import com.myuverr.codecobo.core.AbsoluteVolumeWork
import com.myuverr.codecobo.core.DeviceProfile
import com.myuverr.codecobo.core.normalizeBluetoothAddress
import com.myuverr.codecobo.platform.BluetoothRepository.Snapshot
import com.myuverr.codecobo.platform.ProfileObservation
import com.myuverr.codecobo.ui.management.ManagementData
import kotlinx.serialization.Serializable

@Serializable
internal data class DeviceKey(val address: String?, val associationId: Int? = null) : NavKey {
    val fromLibrary get() = associationId == null
}

internal enum class AssociationStatus { READING, UNAVAILABLE, PRESENT, MISSING }

internal data class DeviceDetail(
    val key: DeviceKey,
    val name: String?,
    val preferenceName: String?,
    val saved: DeviceProfile?,
    val volumeDisabled: Boolean,
    val connected: Boolean?,
    val actual: Snapshot?,
)

internal data class LibraryState(
    val connection: ScreenState? = null,
    val data: ManagementData = ManagementData(loading = true),
    val profiles: ProfileObservation = ProfileObservation.Unread,
    val volume: AbsoluteVolumeWork.Preferences = AbsoluteVolumeWork.Preferences(),
    val devicesKnown: Boolean = false,
) {
    val savedProfiles = profiles.facts?.profiles.orEmpty()
    private val profilesByAddress = savedProfiles.mapNotNull { profile ->
        normalizeBluetoothAddress(profile.address)?.let { it to profile }
    }.toMap()
    // Use committed membership, not effective runtime demand during a write.
    private val volumeRecords = volume.records.orEmpty()
    val libraryDevices get() = (profilesByAddress.keys + volumeRecords.keys)
        .mapNotNull { detail(DeviceKey(it)) }
        .sortedWith(compareByDescending<DeviceDetail> { it.connected == true }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name ?: it.key.address.orEmpty() }
            .thenBy { it.key.address })
    val paused get() = profiles.facts?.paused == true
    val profilesKnown get() = profiles.facts != null && !profiles.readFailed
    val readingProfiles get() = profiles.facts == null && !profiles.readFailed
    val savedContentKnown get() = profilesKnown && volume.records != null
    val readingSavedContent get() = readingProfiles || (volume.records == null && !volume.readFailed)

    fun shouldReturnToLibrary(key: DeviceKey): Boolean {
        if (!key.fromLibrary || !savedContentKnown) return false
        val address = normalizeBluetoothAddress(key.address)
        if (address in volume.edits || hasSavedContentAt(address)) return false
        val submission = connection?.submissionFeedback ?: return true
        return !(submission.address == address && submission.intent.saves &&
            submission.status == SubmissionFeedback.Status.RUNNING)
    }

    fun hasSavedContent(key: DeviceKey): Boolean = hasSavedContentAt(normalizeBluetoothAddress(key.address))

    private fun hasSavedContentAt(address: String?): Boolean = address in profilesByAddress || address in volumeRecords

    fun associationStatus(key: DeviceKey): AssociationStatus? {
        val id = key.associationId ?: return null
        return when {
            data.loading -> AssociationStatus.READING
            data.associationError != null -> AssociationStatus.UNAVAILABLE
            data.associations.any { it.id == id } -> AssociationStatus.PRESENT
            else -> AssociationStatus.MISSING
        }
    }

    fun profile(address: String?): DeviceProfile? = profilesByAddress[normalizeBluetoothAddress(address)]

    fun detail(key: DeviceKey): DeviceDetail? {
        val keyAddress = normalizeBluetoothAddress(key.address)
        val association = data.associations.find {
            if (key.fromLibrary) keyAddress != null && keyAddress == normalizeBluetoothAddress(it.address)
            else it.id == key.associationId
        }
        val address = keyAddress ?: normalizeBluetoothAddress(association?.address)
        val saved = profilesByAddress[address]
        val volumeDisabled = address in volumeRecords
        val device = address?.let { target -> connection?.devices?.find { target == normalizeBluetoothAddress(it.address) } }
        if (saved == null && !volumeDisabled && (key.fromLibrary || (association == null && device == null))) return null

        val name = sequenceOf(saved?.name, device?.knownName, association?.name, volumeRecords[address])
            .filterNotNull().firstOrNull { it.isNotBlank() && !it.equals(address, ignoreCase = true) }
        val preferenceName = device?.knownName?.takeUnless { it.equals(address, ignoreCase = true) } ?: name
        val connected = (device != null).takeIf {
            address != null && devicesKnown && connection?.bluetoothPermission == true
        }
        return DeviceDetail(
            key.copy(address = address), name, preferenceName, saved, volumeDisabled, connected,
            connection?.snapshot?.takeIf { connected == true && address == normalizeBluetoothAddress(connection.selectedAddress) },
        )
    }
}
