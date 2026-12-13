// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.myuverr.codecobo.R
import com.myuverr.codecobo.platform.VendorMode
import com.myuverr.codecobo.ui.theme.LocalWorkbenchColors
import com.myuverr.codecobo.ui.theme.adaptiveSp

/** A device-side switch that applies immediately instead of waiting for a submission. */
@Composable
internal fun VendorModePreference(
    mode: VendorMode,
    title: String,
    caption: String,
    checked: Boolean,
    enabled: Boolean,
    busy: Boolean,
    onChanged: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier.size(32.dp).background(LocalWorkbenchColors.current.tint, RoundedCornerShape(13.dp, 9.dp, 14.dp, 9.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.ic_headphones), null,
                Modifier.size(20.dp).testTag("vendor-${mode.name}-icon"), tint = colors.primary)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, fontSize = 12.adaptiveSp, lineHeight = 17.adaptiveSp, fontWeight = FontWeight.Medium)
            Text(caption, fontSize = 11.adaptiveSp, lineHeight = 17.adaptiveSp, color = colors.onSurfaceVariant)
        }
        // The switch keeps its previous value until the earbuds report the new state.
        if (busy) {
            CircularProgressIndicator(
                Modifier.size(28.dp).testTag("vendor-${mode.name}-busy").semantics {
                    contentDescription = title
                    stateDescription = caption
                },
                color = colors.primary, strokeWidth = 2.dp,
            )
        } else {
            Switch(
                checked = checked,
                enabled = enabled,
                onCheckedChange = onChanged,
                modifier = Modifier.testTag("vendor-${mode.name}").semantics {
                    contentDescription = title
                    stateDescription = caption
                },
                colors = SwitchDefaults.colors(checkedIconColor = colors.primary),
                thumbContent = {
                    Icon(painterResource(if (checked) R.drawable.ic_choice_check else R.drawable.ic_restore_off),
                        null, Modifier.size(SwitchDefaults.IconSize))
                },
            )
        }
    }
}
