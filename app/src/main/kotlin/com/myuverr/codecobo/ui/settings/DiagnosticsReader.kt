// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.settings

import android.content.Context
import com.myuverr.codecobo.platform.BackgroundStatus
import com.myuverr.codecobo.platform.ProfileDiagnostics
import com.myuverr.codecobo.platform.ProfileStore
import com.myuverr.codecobo.platform.RestoreTrace
import com.myuverr.codecobo.ui.management.readOwnAssociations
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

internal class DiagnosticsReader(context: Context) {
    private val app = context.applicationContext

    suspend fun read(): DiagnosticReport.Ready = withContext(Dispatchers.IO) {
        readDiagnosticReport(
            header = RestoreTrace.header(app),
            readJournal = { runInterruptible { RestoreTrace.dumpJournal(app) } },
            readCurrentDetails = ::readCurrentDetails,
        )
    }

    private suspend fun readCurrentDetails(): DiagnosticReport.Ready {
        val profiles = try {
            runInterruptible { ProfileStore(app).diagnosticSnapshot() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            // Retain the current journal even if profile storage cannot be read.
            currentCoroutineContext().ensureActive()
            null
        }
        return runInterruptible { describeCurrentState(profiles) }
    }

    private fun describeCurrentState(profiles: ProfileDiagnostics?): DiagnosticReport.Ready {
        val associations = readOwnAssociations(app)
        val report = buildString {
            append("\n[Background observations]\n").append(BackgroundStatus.describe(app, profiles))
            append("\n[Associations]\nassociation_read=").append(associations.error ?: "ok")
                .append(" count=").append(if (associations.error == null) associations.records.size else "unknown")
            append("\n[Saved configurations]\n")
            if (profiles == null) append("profile_read=unavailable\n")
            else for (row in profiles.rows) {
                val profile = row.stored.profile() ?: continue
                val session = row.session
                append("device=").append(RestoreTrace.safe(profile.address))
                append(" restore_enabled=").append(profile.enabled)
                append(" revision=").append(profile.revision)
                append(" target=").append(profile.request)
                append(" stored=")
                if (session == null) append("none")
                else append("{connected=${session.connected} generation=${session.generation} attempted=${session.attempted}}")
                append(" result=").append(if (row.hasResult) "available" else "none")
                append('\n')
            }
            append("Device names and localized result/error text are not exported; stored originals are retained.\n")
        }
        return DiagnosticReport.Ready(report, incomplete = profiles == null)
    }
}

internal suspend fun readDiagnosticReport(
    header: String,
    readJournal: suspend () -> String,
    readCurrentDetails: suspend () -> DiagnosticReport.Ready,
): DiagnosticReport.Ready {
    val journal = try {
        readJournal()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RuntimeException) {
        null
    }
    // A blocking journal read can translate interruption into a storage error.
    currentCoroutineContext().ensureActive()
    val current = readCurrentDetails()
    val report = header + (journal ?: "log_read=unavailable (diagnostic failure does not mean restoration stopped)\n") + current.text
    val marker = "\n[Report truncated: additional snapshot details omitted]\n"
    val text = if (report.length > 85_000) report.take(85_000 - marker.length) + marker else report
    return DiagnosticReport.Ready(text, incomplete = journal == null || current.incomplete)
}
