// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.controller

import androidx.annotation.StringRes
import com.myuverr.codecobo.platform.BluetoothRepository

data class ScreenState(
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
}
