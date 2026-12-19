// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.myuverr.codecobo.R
import com.myuverr.codecobo.ui.components.*

@Composable
internal fun DiagnosticsScreen(
    page: DiagnosticsPage,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onCopy: (DiagnosticReport.Ready) -> Unit,
    onClear: () -> Unit,
) {
    val report = page.report
    val ready = report as? DiagnosticReport.Ready
    PageLayout(stringResource(R.string.settings_diagnostics), onBack, onRefresh) {
        SettingsGroup(
            listOf(
                SettingsItem(
                    title = stringResource(R.string.restore_diagnostics_copy),
                    icon = R.drawable.ic_settings_info,
                    enabled = ready != null,
                    onClick = { ready?.let(onCopy) },
                ),
                SettingsItem(
                    title = stringResource(R.string.restore_diagnostics_clear),
                    icon = R.drawable.ic_settings_info,
                    enabled = page.canClear,
                    onClick = onClear,
                ),
            ),
        )
        Spacer(Modifier.height(20.dp))
        if (page.clearFailed) PageNote(stringResource(R.string.settings_trace_clear_failed))
        if (report == DiagnosticReport.ClearPending) PageNote(stringResource(R.string.settings_trace_clear_pending))
        if (report == DiagnosticReport.Failed || ready?.incomplete == true) {
            PageNote(stringResource(R.string.notice_read_failed))
        }
        if (report == DiagnosticReport.Loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        else if (ready != null) SelectionContainer {
            Text(
                ready.text,
                Modifier.testTag("diagnostics-text"),
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
