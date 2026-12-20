// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.settings

import com.myuverr.codecobo.platform.DiagnosticClear
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class DiagnosticClearStatusTest {
    @Test fun `overdue clear continues observing the same receipt and does not admit a second clear`() = runBlocking<Unit> {
        val clears = DiagnosticClear()
        val status = MutableStateFlow(DiagnosticClearStatus.IDLE)
        val receipt = CompletableDeferred<Boolean>()
        clears.request { receipt }
        val observation = launch { observeDiagnosticClears(clears.receipts, timeoutMillis = 5) { status.value = it } }
        try {
            withTimeout(1_000) { status.first { it == DiagnosticClearStatus.PENDING } }
            clears.request { error("an overdue receipt is still pending") }
            receipt.complete(true)
            withTimeout(1_000) { status.first { it == DiagnosticClearStatus.IDLE } }
            clears.request { CompletableDeferred(false) }
            withTimeout(1_000) { status.first { it == DiagnosticClearStatus.FAILED } }
            clears.request { CompletableDeferred(true) }
            withTimeout(1_000) { status.first { it == DiagnosticClearStatus.IDLE } }
        } finally {
            observation.cancel()
        }
    }
}
