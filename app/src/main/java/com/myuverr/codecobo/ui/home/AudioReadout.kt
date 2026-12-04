// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

@Composable
internal fun AudioReadout(
    value: String,
    unit: String?,
    valueStyle: TextStyle,
    unitStyle: TextStyle,
    color: Color = Color.Unspecified,
) {
    if (unit == null) {
        Text(value, color = color, style = valueStyle)
    } else CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(value, Modifier.alignByBaseline(), color = color, style = valueStyle)
            Text(unit, Modifier.alignByBaseline(), color = color, style = unitStyle)
        }
    }
}
