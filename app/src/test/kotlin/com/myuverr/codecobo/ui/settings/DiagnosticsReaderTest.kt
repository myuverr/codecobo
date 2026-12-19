// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.settings

import java.util.concurrent.RejectedExecutionException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsReaderTest {
    @Test fun `unavailable journal still gives a fresh copyable report with current observations`() = runBlocking {
        for (failure in listOf(RejectedExecutionException(), IllegalStateException("journal unavailable"))) {
            val report = readDiagnosticReport(
                header = "Codecobo diagnostics\nsnapshot_utc=now\n",
                readJournal = { throw failure },
                readCurrentDetails = {
                    DiagnosticReport.Ready("[Associations]\ncount=2\n[Saved configurations]\nrevision=4\n")
                },
            )
            assertTrue(report.incomplete)
            assertTrue(report.text.contains("snapshot_utc=now"))
            assertTrue(report.text.contains("log_read=unavailable"))
            assertTrue(report.text.contains("count=2\n[Saved configurations]\nrevision=4"))
            assertFalse(report.text.contains("No events."))
        }
    }

    @Test fun `cancelled journal reads do not continue collecting current details`() = runBlocking {
        for (failure in listOf(CancellationException(), IllegalStateException("snapshot interrupted"))) {
            var readDetails = false
            launch {
                readDiagnosticReport(
                    header = "",
                    readJournal = {
                        if (failure !is CancellationException) currentCoroutineContext().cancel()
                        throw failure
                    },
                    readCurrentDetails = {
                        readDetails = true
                        DiagnosticReport.Ready("should not be read")
                    },
                )
            }.join()
            assertFalse(readDetails)
        }
    }
}
