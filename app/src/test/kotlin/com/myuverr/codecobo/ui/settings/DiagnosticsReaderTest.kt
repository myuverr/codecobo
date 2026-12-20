// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.settings

import android.app.ApplicationExitInfo
import com.myuverr.codecobo.platform.DiagnosticHistoryRead
import com.myuverr.codecobo.platform.DiagnosticJournal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DiagnosticsReaderTest {
    @Test fun `Android enum display keeps both known values and unknown vendor codes`() {
        assertEquals("FREEZER(14)", androidDiagnosticValue(ApplicationExitInfo.REASON_FREEZER, exitReasonNames))
        assertEquals("998", androidDiagnosticValue(998, exitReasonNames))
        assertEquals("unknown", androidDiagnosticValue(null, exitReasonNames))
    }

    @Test fun `journal failures are reported as missing evidence rather than an empty history`() = runBlocking {
        for (reason in DiagnosticJournal.SnapshotFailure.entries) {
            assertEquals(DiagnosticHistoryRead.Unavailable(reason),
                readDiagnosticJournal { throw DiagnosticJournal.SnapshotUnavailable(reason) })
        }
    }

    @Test fun `cancelled journal reads do not continue collecting current details`() = runBlocking {
        for (failure in listOf(CancellationException(), DiagnosticJournal.SnapshotUnavailable(DiagnosticJournal.SnapshotFailure.INTERRUPTED))) {
            var readDetails = false
            launch {
                if (failure !is CancellationException) currentCoroutineContext().cancel()
                readDiagnosticJournal { throw failure }
                readDetails = true
            }.join()
            assertFalse(readDetails)
        }
    }
}
