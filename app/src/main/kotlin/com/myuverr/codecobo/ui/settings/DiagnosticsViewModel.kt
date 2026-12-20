// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel

internal enum class DiagnosticExportState {
    IDLE, CHOOSING, WRITING, FAILED;

    val busy get() = this == CHOOSING || this == WRITING
}

/** The activity's registry, not the diagnostics route, owns the picker result. */
internal class DiagnosticsViewModel(private val savedState: SavedStateHandle) : ViewModel() {
    var export by mutableStateOf(when (savedState.get<String>(EXPORT_PHASE)) {
        DiagnosticExportState.CHOOSING.name -> DiagnosticExportState.CHOOSING
        DiagnosticExportState.WRITING.name -> DiagnosticExportState.FAILED // No write is replayed after process death.
        else -> DiagnosticExportState.IDLE
    })
        private set

    fun requestPicker(): Boolean {
        if (export.busy) return false
        update(DiagnosticExportState.CHOOSING)
        return true
    }

    fun pickerReturned(hasTarget: Boolean): Boolean {
        if (export != DiagnosticExportState.CHOOSING) return false
        update(if (hasTarget) DiagnosticExportState.WRITING else DiagnosticExportState.IDLE)
        return hasTarget
    }

    fun pickerUnavailable() {
        if (export == DiagnosticExportState.CHOOSING) update(DiagnosticExportState.FAILED)
    }

    fun exportFinished(written: Boolean) {
        if (export != DiagnosticExportState.WRITING) return
        update(if (written) DiagnosticExportState.IDLE else DiagnosticExportState.FAILED)
    }

    private fun update(state: DiagnosticExportState) {
        savedState[EXPORT_PHASE] = state.name
        export = state
    }

    private companion object { const val EXPORT_PHASE = "diagnostics.exportPhase" }
}
