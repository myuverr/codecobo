// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.controller

import androidx.annotation.StringRes
import com.myuverr.codecobo.R
import com.myuverr.codecobo.core.LhdcProbe
import com.myuverr.codecobo.core.LhdcProbeReport
import com.myuverr.codecobo.platform.BluetoothRepository

internal data class ScreenState(
    val devices: List<BluetoothRepository.DeviceInfo>,
    val selectedAddress: String?,
    val snapshot: BluetoothRepository.Snapshot?,
    val busy: Boolean,
    val bluetoothPermission: Boolean,
    val shizukuRequested: Boolean,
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
    val authorization: Authorization = Authorization.IDLE,
    val homeAssociation: HomeAssociation = HomeAssociation.UNCHECKED,
    val deviceListStatus: DeviceListStatus = DeviceListStatus.UNREAD,
    val readingAudioOptions: Boolean = false,
    val restorePreferencePendingAddress: String? = null,
) {
    enum class Authorization(@StringRes val failureMessage: Int = 0) {
        IDLE, REQUESTING,
        NOT_GRANTED(R.string.notice_access_request_failed),
        UNAVAILABLE(R.string.notice_shizuku_unavailable),
        NO_RESULT(R.string.notice_access_no_result),
    }

    enum class OperationFailure { NONE, RESTORE, PROFILE, PROFILE_CHANGED }

    val devicesKnown get() = deviceListStatus.known
    val connectedSelection: String? get() = selectedAddress.takeIf { bluetoothPermission && hasSelectedDevice(it) }
    val canEdit: Boolean get() = !busy && connectedSelection != null && !snapshot?.capabilities.isNullOrEmpty()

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
            !hasProbeTargets -> ProbeReadiness.UNAVAILABLE
            probeAssociated -> ProbeReadiness.READY
            shizukuRequested && !shizukuReady -> ProbeReadiness.ACCESS
            else -> ProbeReadiness.ASSOCIATION_REQUIRED
        }
    }
}

internal enum class DeviceListStatus(val known: Boolean = false) {
    UNREAD, READING, WAITING_FOR_BLUETOOTH, WAITING_FOR_PROXY,
    PROXY_TIMED_OUT, BLUETOOTH_OFF(true), NO_ADAPTER(true), READ(true), FAILED,
}

internal enum class HomeAssociation { UNCHECKED, CHECKING, REQUIRED, REQUESTING, PAUSED, FAILED, ASSOCIATED }

internal enum class ProbeReadiness {
    WAITING, NEARBY, UNAVAILABLE, ACCESS, ASSOCIATION_REQUIRED, READY
}
