// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.settings

import androidx.lifecycle.SavedStateHandle
import org.junit.Assert.*
import org.junit.Test

class DiagnosticsViewModelTest {
    @Test fun `only one picker and one accepted callback can produce a write`() {
        val saved = SavedStateHandle()
        val model = DiagnosticsViewModel(saved)
        assertFalse(model.pickerReturned(hasTarget = true))
        assertTrue(model.requestPicker())
        assertFalse(model.requestPicker())
        assertTrue(model.pickerReturned(hasTarget = true))
        assertFalse(model.pickerReturned(hasTarget = true))
        assertFalse(model.requestPicker())
        model.exportFinished(written = true)
        assertEquals(DiagnosticExportState.IDLE, model.export)
        assertTrue(model.requestPicker())
        model.exportFinished(written = false)
        assertEquals(DiagnosticExportState.CHOOSING, model.export)
        assertFalse(model.pickerReturned(hasTarget = false))
        assertEquals(DiagnosticExportState.IDLE, model.export)
        assertTrue(model.requestPicker())
        assertTrue(model.pickerReturned(hasTarget = true))
        model.exportFinished(written = false)
        assertEquals(DiagnosticExportState.FAILED, model.export)
    }

    @Test fun `recreated owner accepts the pending picker but never replays a lost write`() {
        val saved = SavedStateHandle()
        assertTrue(DiagnosticsViewModel(saved).requestPicker())
        val restored = DiagnosticsViewModel(saved)
        assertEquals(DiagnosticExportState.CHOOSING, restored.export)
        assertFalse(restored.requestPicker())
        assertTrue(restored.pickerReturned(hasTarget = true))
        val interrupted = DiagnosticsViewModel(saved)
        assertEquals(DiagnosticExportState.FAILED, interrupted.export)
        assertFalse(interrupted.pickerReturned(hasTarget = true))
        assertTrue(interrupted.requestPicker())
        interrupted.pickerUnavailable()
        assertEquals(DiagnosticExportState.FAILED, interrupted.export)
    }
}
