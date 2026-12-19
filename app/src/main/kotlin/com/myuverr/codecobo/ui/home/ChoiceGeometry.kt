// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.takeOrElse
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sqrt

/** Equal-width columns must each fit the widest choice in their row. */
internal fun choiceRows(
    widths: List<Int>, available: Int, gap: Int, maxEqualColumns: Int? = null,
): List<IntRange> {
    if (widths.isEmpty()) return emptyList()
    if (available <= 0) return widths.indices.map { it..it }
    val result = mutableListOf<IntRange>()
    var start = 0
    var totalWidth = 0
    var widestWidth = 0
    for (i in widths.indices) {
        val count = i - start + 1
        val width = widths[i].coerceAtMost(available)
        val nextTotal = totalWidth + width
        val nextWidest = maxOf(widestWidth, width)
        val contentWidth = if (maxEqualColumns == null) nextTotal else nextWidest * count
        val fits = (maxEqualColumns == null || count <= maxEqualColumns) &&
            contentWidth + gap * (count - 1) <= available
        if (fits) {
            totalWidth = nextTotal
            widestWidth = nextWidest
        } else {
            result += start until i
            start = i
            totalWidth = width
            widestWidth = width
        }
    }
    result += start..widths.lastIndex
    return result
}

private data class ChoiceCorner(
    val resting: CornerSize, val pressed: CornerSize, val roundness: Float,
) : CornerSize {
    override fun toPx(shapeSize: Size, density: Density): Float {
        val full = shapeSize.minDimension / 2
        val rest = resting.toPx(shapeSize, density).coerceAtMost(full)
        val target = if (roundness < 0f) pressed.toPx(shapeSize, density).coerceAtMost(full) else full
        return rest + (target - rest) * abs(roundness).coerceAtMost(1f)
    }
}

// Corner progress runs from pressed (-1) through resting (0) to capsule (1).
internal fun parameterChoiceShape(
    resting: CornerBasedShape, pressed: CornerBasedShape, startRoundness: Float, endRoundness: Float,
) = RoundedCornerShape(
    topStart = ChoiceCorner(resting.topStart, pressed.topStart, startRoundness),
    bottomStart = ChoiceCorner(resting.bottomStart, pressed.bottomStart, startRoundness),
    topEnd = ChoiceCorner(resting.topEnd, pressed.topEnd, endRoundness),
    bottomEnd = ChoiceCorner(resting.bottomEnd, pressed.bottomEnd, endRoundness),
)

private val ChoiceVisualMinHeight = 72.dp
internal val ChoiceMarkerSize = 14.dp
private val MarkerLabelGap = 4.dp
private val MarkerVerticalGap = 4.dp

// Insetting both axes by r * (1 - 1/sqrt(2)) clears a corner of radius r. Use the
// largest possible radius (half the shorter side) so the budget never depends on shape state.
private val CapsuleInsetFraction = (1f - 1f / sqrt(2f)) / 2f

internal data class ChoiceInsets(val horizontal: Int, val vertical: Int) {
    fun labelWidth(width: Int) = (width - 2 * horizontal).coerceAtLeast(0)
}

internal class ChoiceGeometry(density: Density, minimumInteractiveSize: Dp, compact: Boolean) {
    private val padding = if (compact) ButtonDefaults.ExtraSmallContentPadding else ButtonDefaults.MediumContentPadding
    private val baseHorizontal = with(density) { padding.calculateLeftPadding(LayoutDirection.Ltr).roundToPx() }
    private val baseVertical = with(density) { padding.calculateTopPadding().roundToPx() }
    private val interactiveMin = with(density) { minimumInteractiveSize.takeOrElse { 0.dp }.roundToPx() }
    private val minHeight = if (compact) interactiveMin
        else maxOf(with(density) { ChoiceVisualMinHeight.roundToPx() }, interactiveMin)
    val markerSize = with(density) { ChoiceMarkerSize.roundToPx() }
    private val markerRail = markerSize + with(density) { MarkerLabelGap.roundToPx() }
    private val markerStackHeight = 2 * markerSize + with(density) { MarkerVerticalGap.roundToPx() }
    val labelShift = markerRail / 2
    val markerEndOffset = markerRail - labelShift

    fun minimumWidth(label: IntSize): Int {
        fun widthFor(insets: ChoiceInsets) = maxOf(interactiveMin, label.width + 2 * insets.horizontal)
        val insets = safeInsets { IntSize(widthFor(it), minimumHeight(label.height, it)) }
        return widthFor(insets)
    }

    fun paddingFor(constraints: Constraints, labelHeight: (Int) -> Int): ChoiceInsets =
        safeInsets { insets ->
            val width = constraints.maxWidth
            IntSize(width, heightFor(constraints, insets, labelHeight(insets.labelWidth(width))))
        }

    fun heightFor(constraints: Constraints, insets: ChoiceInsets, labelHeight: Int): Int =
        constraints.constrainHeight(minimumHeight(labelHeight, insets))

    private fun minimumHeight(labelHeight: Int, insets: ChoiceInsets): Int =
        maxOf(minHeight, maxOf(labelHeight, markerStackHeight) + 2 * insets.vertical)

    private inline fun safeInsets(sizeFor: (ChoiceInsets) -> IntSize): ChoiceInsets {
        var insets = ChoiceInsets(baseHorizontal, baseVertical)
        while (true) {
            val (width, height) = sizeFor(insets)
            val safe = ceil(minOf(width, height) * CapsuleInsetFraction).toInt()
            // A marked label shifts to start; the rail extends equally far at end (up to rounding).
            val horizontal = maxOf(insets.horizontal, safe + markerEndOffset)
            val vertical = maxOf(insets.vertical, safe)
            if (horizontal == insets.horizontal && vertical == insets.vertical) return insets
            insets = ChoiceInsets(horizontal, vertical)
        }
    }
}
