// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.settings

import com.myuverr.codecobo.platform.DiagnosticJournal
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withTimeoutOrNull

internal enum class DiagnosticClearStatus {
    IDLE, CLEARING, PENDING, FAILED;

    val busy get() = this == CLEARING || this == PENDING
}

internal suspend fun observeDiagnosticClears(
    receipts: StateFlow<Deferred<Boolean>?>,
    timeoutMillis: Long = DiagnosticJournal.WAIT_MILLIS,
    show: (DiagnosticClearStatus) -> Unit,
) {
    receipts.collectLatest { receipt ->
        if (receipt == null) {
            show(DiagnosticClearStatus.IDLE)
        } else {
            if (!receipt.isCompleted) show(DiagnosticClearStatus.CLEARING)
            val cleared = withTimeoutOrNull(timeoutMillis) { receipt.await() } ?: run {
                // The timeout is not a result. Rejection and completion come from the one FIFO receipt.
                show(DiagnosticClearStatus.PENDING)
                receipt.await()
            }
            if (receipts.value === receipt) show(if (cleared) DiagnosticClearStatus.IDLE else DiagnosticClearStatus.FAILED)
        }
    }
}
