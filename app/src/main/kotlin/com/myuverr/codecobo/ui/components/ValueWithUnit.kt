// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

private val UnitGap = 4.dp

@Composable
internal fun ValueWithUnit(value: String, unit: String, valueStyle: TextStyle, unitStyle: TextStyle, color: Color) {
    // Keep the number–unit order within the label even when the surrounding layout is RTL.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(horizontalArrangement = Arrangement.spacedBy(UnitGap), verticalAlignment = Alignment.CenterVertically) {
            Text(value, style = valueStyle, color = color)
            Text(unit, style = unitStyle, color = color)
        }
    }
}

internal fun TextMeasurer.measureValueWithUnit(
    value: String,
    unit: String,
    valueStyle: TextStyle,
    unitStyle: TextStyle,
    density: Density,
): IntSize {
    val valueSize = measure(value, valueStyle, softWrap = false, layoutDirection = LayoutDirection.Ltr).size
    val unitSize = measure(unit, unitStyle, softWrap = false, layoutDirection = LayoutDirection.Ltr).size
    return IntSize(valueSize.width + with(density) { UnitGap.roundToPx() } + unitSize.width,
        maxOf(valueSize.height, unitSize.height))
}
