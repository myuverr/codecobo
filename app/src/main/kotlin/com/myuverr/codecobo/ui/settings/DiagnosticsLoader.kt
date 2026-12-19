// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.settings

import com.myuverr.codecobo.platform.DiagnosticJournal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface DiagnosticReport {
    data object Loading : DiagnosticReport
    data object ClearPending : DiagnosticReport
    data object Failed : DiagnosticReport
    data class Ready(val text: String, val incomplete: Boolean = false) : DiagnosticReport
}

internal data class DiagnosticsPage(val report: DiagnosticReport = DiagnosticReport.Loading, val clearFailed: Boolean = false) {
    val canClear get() = clearFailed || (report != DiagnosticReport.Loading && report != DiagnosticReport.ClearPending)
}

/** Only collected while the diagnostics route is active. */
internal class DiagnosticsLoader(
    private val read: suspend () -> DiagnosticReport.Ready,
    private val clearReceipts: StateFlow<Deferred<Boolean>?>,
    private val requestClear: () -> Unit,
) {
    private val refreshes = MutableStateFlow(Any())
    private val page = MutableStateFlow(DiagnosticsPage())
    val state = page.asStateFlow()

    fun refresh() {
        page.value = DiagnosticsPage()
        refreshes.value = Any()
    }

    fun clear() {
        if (!page.value.canClear) return
        page.value = DiagnosticsPage()
        requestClear()
    }

    suspend fun loadOnRequests() {
        refreshes.combine(clearReceipts, ::Pair).collectLatest { (refresh, clear) ->
            suspend fun publish(value: DiagnosticsPage): Boolean {
                currentCoroutineContext().ensureActive()
                if (refresh !== refreshes.value || clear !== clearReceipts.value) return false
                page.value = value
                return true
            }

            if (!publish(DiagnosticsPage())) return@collectLatest
            val cleared = clear?.let {
                withTimeoutOrNull(DiagnosticJournal.WAIT_MILLIS) { it.await() } ?: run {
                    // Stop showing a loading indicator, but keep observing the one accepted command.
                    publish(DiagnosticsPage(DiagnosticReport.ClearPending))
                    it.await()
                }
            }
            if (!publish(DiagnosticsPage(clearFailed = cleared == false))) return@collectLatest
            val report = try {
                read()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: RuntimeException) {
                DiagnosticReport.Failed
            }
            publish(DiagnosticsPage(report, clearFailed = cleared == false))
        }
    }
}
