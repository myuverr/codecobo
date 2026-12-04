// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.controller

import androidx.annotation.StringRes
import com.myuverr.codecobo.core.LhdcProbe
import com.myuverr.codecobo.core.LhdcProbeReport
import com.myuverr.codecobo.platform.BluetoothRepository

internal data class ScreenState(
    val devices: List<BluetoothRepository.DeviceInfo>,
    val selectedAddress: String?,
    val snapshot: BluetoothRepository.Snapshot?,
    val busy: Boolean,
    val bluetoothPermission: Boolean,
    val accessMode: AccessMode,
    val shizukuReady: Boolean,
    @StringRes val messageId: Int,
    val operationFailure: OperationFailure,
    val detail: String,
    val editorRevision: Long,
    val savePending: Boolean,
    val submissionFeedback: SubmissionFeedback?,
    val probeInProgress: Boolean = false,
    val probeAssociated: Boolean = false,
    val probeReport: LhdcProbeReport? = null,
    val probeIntroDismissed: Boolean = false,
    val probeAuthorizing: Boolean = false,
) {
    enum class AccessMode {
        SYSTEM, AUTHORIZING, SHIZUKU, AUTHORIZATION_FAILED;

        val requested: Boolean get() = this == AUTHORIZING || this == SHIZUKU
    }

    enum class OperationFailure { NONE, RESTORE, PROFILE, PROFILE_CHANGED }

    val shizukuMode: Boolean get() = accessMode.requested
    val modeAvailable: Boolean get() = !shizukuMode || shizukuReady
    val canPrepareEdit: Boolean get() = !busy && bluetoothPermission && modeAvailable &&
        selectedAddress != null && devices.any { it.address == selectedAddress }
    val canEdit: Boolean get() = canPrepareEdit && !snapshot?.capabilities.isNullOrEmpty()

    private val probeCandidates get() = snapshot?.takeUnless { it.lastKnown }?.capabilities.orEmpty()
    private val hasProbeTargets by lazy(LazyThreadSafetyMode.NONE) { LhdcProbe.hasTargets(probeCandidates) }

    fun canDiscoverProbe(address: String?) = bluetoothPermission && hasSelectedDevice(address) && hasProbeTargets

    private fun hasSelectedDevice(address: String?) =
        address != null && address == selectedAddress && devices.any { it.address == address }

    fun probeReadiness(address: String): ProbeReadiness {
        return when {
            busy -> ProbeReadiness.WAITING
            !bluetoothPermission -> ProbeReadiness.NEARBY
            !hasSelectedDevice(address) -> ProbeReadiness.UNAVAILABLE
            !modeAvailable -> ProbeReadiness.ACCESS
            !hasProbeTargets -> ProbeReadiness.UNAVAILABLE
            !probeAssociated -> ProbeReadiness.ASSOCIATION_REQUIRED
            else -> ProbeReadiness.READY
        }
    }
}

internal enum class ProbeReadiness {
    WAITING, NEARBY, UNAVAILABLE, ACCESS, ASSOCIATION_REQUIRED, READY
}
