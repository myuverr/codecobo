// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.settings

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.myuverr.codecobo.R
import com.myuverr.codecobo.ui.components.PageLayout
import com.myuverr.codecobo.ui.components.PageNote

@Composable
internal fun DiagnosticsScreen(
    export: DiagnosticExportState,
    clear: DiagnosticClearStatus,
    onBack: () -> Unit,
    onExport: () -> Unit,
    onClear: () -> Unit,
) {
    val exporting = export == DiagnosticExportState.WRITING
    PageLayout(stringResource(R.string.settings_diagnostics), onBack) {
        SettingsGroup(
            listOf(
                SettingsItem(
                    title = stringResource(if (exporting) R.string.diagnostics_exporting else R.string.diagnostics_export),
                    icon = R.drawable.ic_action_export_file,
                    enabled = !export.busy,
                    onClick = onExport,
                    trailing = if (exporting) ({ CircularProgressIndicator(Modifier.size(20.dp)) }) else null,
                ),
                SettingsItem(
                    title = stringResource(if (clear == DiagnosticClearStatus.PENDING) R.string.diagnostics_clear_pending else R.string.diagnostics_clear),
                    icon = R.drawable.ic_action_delete,
                    enabled = !clear.busy,
                    onClick = onClear,
                    trailing = if (clear.busy) ({ CircularProgressIndicator(Modifier.size(20.dp)) }) else null,
                ),
            ),
        )
        val feedback = Modifier.padding(top = 12.dp).semantics { liveRegion = LiveRegionMode.Polite }
        if (export == DiagnosticExportState.FAILED) PageNote(stringResource(R.string.diagnostics_export_failed), feedback)
        if (clear == DiagnosticClearStatus.FAILED) PageNote(stringResource(R.string.diagnostics_clear_failed), feedback)
    }
}
