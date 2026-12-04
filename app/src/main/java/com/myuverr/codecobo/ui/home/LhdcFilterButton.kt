// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.myuverr.codecobo.R
import com.myuverr.codecobo.ui.theme.LocalWorkbenchColors
import com.myuverr.codecobo.ui.theme.StatusTone

private val LhdcFilterStatus.labelRes get() = when (this) {
    LhdcFilterStatus.UNFILTERED -> R.string.probe_unfiltered
    LhdcFilterStatus.FILTERED -> R.string.probe_filtered
    LhdcFilterStatus.NEEDS_RETEST -> R.string.probe_needs_retest
}

internal val LhdcFilterStatus.iconRes get() = when (this) {
    LhdcFilterStatus.UNFILTERED -> R.drawable.ic_probe_filter
    LhdcFilterStatus.FILTERED -> R.drawable.ic_probe_filtered
    LhdcFilterStatus.NEEDS_RETEST -> R.drawable.ic_probe_attention
}

@Composable
internal fun LhdcFilterStatus.tone(): StatusTone = when (this) {
    LhdcFilterStatus.UNFILTERED -> LocalWorkbenchColors.current.unfiltered
    LhdcFilterStatus.FILTERED -> LocalWorkbenchColors.current.filtered
    LhdcFilterStatus.NEEDS_RETEST -> with(MaterialTheme.colorScheme) { StatusTone(errorContainer, onErrorContainer) }
}

@Composable
internal fun LhdcFilterButton(status: LhdcFilterStatus, enabled: Boolean, onOpen: () -> Unit) {
    val colors = status.tone()
    val label = stringResource(status.labelRes)
    val description = stringResource(R.string.probe_filter_lhdc)
    FilledTonalButton(
        onClick = onOpen,
        enabled = enabled,
        modifier = Modifier.testTag("lhdc-filter").semantics {
            contentDescription = description
            stateDescription = label
        },
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = colors.container, contentColor = colors.content,
        ),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(status.iconRes), null, Modifier.size(ButtonDefaults.IconSize))
            Text(label, Modifier.clearAndSetSemantics {})
            Icon(painterResource(R.drawable.ic_probe_open), null, Modifier.size(16.dp))
        }
    }
}
