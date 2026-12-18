// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import com.myuverr.codecobo.R
import com.myuverr.codecobo.ui.components.ValueWithUnit
import com.myuverr.codecobo.ui.components.measureValueWithUnit
import com.myuverr.codecobo.ui.theme.LocalAppTypeScale

internal enum class ParameterKind(val tag: String, private val hideSingle: Boolean = true) {
    CODEC("codec", hideSingle = false),
    RATE("rate", hideSingle = false),
    BITS("bits"),
    CHANNEL("channel"),
    QUALITY("quality");

    fun showsOptions(optionCount: Int, targetUnavailable: Boolean = false): Boolean =
        optionCount > 0 && (!hideSingle || optionCount > 1 || targetUnavailable)
}

/**
 * One selectable value. [label] is the complete spoken name; the visual parts are supplied by the
 * caller so this file does not need to know codec families or rate units.
 */
internal data class ParameterOption<T : Any>(
    val value: T,
    val label: String,
    val primary: String = label,
    val secondary: String? = null,
    val unit: String? = null,
)

internal data class ChoiceDisclosure<T : Any>(
    val option: ParameterOption<T>?,
    val emptyLabel: String,
    val expanded: Boolean,
    val onToggle: () -> Unit,
)

internal val ChoiceGap = 8.dp
private const val CompactChoiceColumns = 3

@Composable
internal fun ChoiceTargetMarker(tint: Color, modifier: Modifier = Modifier) {
    Icon(painterResource(R.drawable.ic_choice_target), null, modifier.size(ChoiceMarkerSize), tint = tint)
}

/**
 * Choice label styles are shared by measurement and drawing: measuring with a different style than
 * the one drawn would wrap rows at the wrong place.
 */
private data class ChoiceTypography(
    val primary: TextStyle,
    val secondary: TextStyle,
    val unit: TextStyle,
)

@Composable
private fun choiceTypography(kind: ParameterKind): ChoiceTypography {
    val base = LocalTextStyle.current
    val type = LocalAppTypeScale.current
    return remember(base, type, kind) {
        val primarySize = if (kind == ParameterKind.RATE) type.rate else type.codec
        val primaryLine = if (kind == ParameterKind.RATE) 28f else 26f
        ChoiceTypography(
            primary = base.copy(fontSize = primarySize, lineHeight = type.sp(primaryLine),
                fontWeight = FontWeight.Medium, letterSpacing = type.sp(0f)),
            secondary = base.copy(fontSize = type.variant, lineHeight = type.sp(18f),
                letterSpacing = type.sp(0f)),
            unit = base.copy(fontSize = type.unit, letterSpacing = type.sp(0f)),
        )
    }
}

private data class ChoiceStyle(val typography: ChoiceTypography, val geometry: ChoiceGeometry, val compact: Boolean)

@Composable
private fun choiceStyle(kind: ParameterKind, compact: Boolean = false): ChoiceStyle {
    val density = LocalDensity.current
    val minimumInteractiveSize = LocalMinimumInteractiveComponentSize.current
    val geometry = remember(density, minimumInteractiveSize, compact) {
        ChoiceGeometry(density, minimumInteractiveSize, compact)
    }
    return ChoiceStyle(choiceTypography(kind), geometry, compact)
}

@Composable
internal fun <T : Any> ParameterChoices(
    kind: ParameterKind,
    options: List<ParameterOption<T>>,
    selected: T?,
    actual: T?,
    enabled: Boolean,
    onSelected: (T) -> Unit,
    compact: Boolean = false,
) {
    val style = choiceStyle(kind, compact)
    val (typography, geometry) = style
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val minWidths = remember(options, typography, geometry, measurer) {
        options.map { option ->
            val primary = option.unit?.let {
                measurer.measureValueWithUnit(option.primary, it, typography.primary, typography.unit, density)
            } ?: measurer.measure(option.primary, typography.primary, softWrap = false).size
            val secondary = option.secondary?.let {
                measurer.measure(it, typography.secondary, softWrap = false).size
            } ?: IntSize.Zero
            geometry.minimumWidth(IntSize(maxOf(primary.width, secondary.width), primary.height + secondary.height))
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val availableWidth = constraints.maxWidth
        val gap = with(density) { ChoiceGap.roundToPx() }
        val maxEqualColumns = if (compact) CompactChoiceColumns else null
        val rows = remember(minWidths, availableWidth, gap, maxEqualColumns) {
            choiceRows(minWidths, availableWidth, gap, maxEqualColumns)
        }
        Column(Modifier.fillMaxWidth().selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(ChoiceGap)) {
            for (row in rows) {
                ChoiceRow(kind, options.slice(row), style, selected, actual, enabled, onSelected,
                    weights = if (compact) null else minWidths.slice(row))
            }
        }
    }
}

@Composable
internal fun <T : Any> ParameterChoiceRow(
    kind: ParameterKind,
    options: List<ParameterOption<T>>,
    selected: T?,
    actual: T?,
    enabled: Boolean,
    onSelected: (T) -> Unit,
    disclosure: ChoiceDisclosure<T>,
) {
    ChoiceRow(kind, options, choiceStyle(kind), selected, actual, enabled, onSelected,
        modifier = Modifier.selectableGroup(), disclosure = disclosure)
}

@Composable
private fun <T : Any> ChoiceRow(
    kind: ParameterKind,
    options: List<ParameterOption<T>>,
    style: ChoiceStyle,
    selected: T?,
    actual: T?,
    enabled: Boolean,
    onSelected: (T) -> Unit,
    modifier: Modifier = Modifier,
    weights: List<Int>? = null,
    disclosure: ChoiceDisclosure<T>? = null,
) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ChoiceGap)) {
        if (disclosure != null) {
            val option = disclosure.option
            Choice(option, option?.label ?: disclosure.emptyLabel, kind.tag, style, selected, actual,
                enabled, disclosure.onToggle, roundStart = true, roundEnd = options.isEmpty(),
                modifier = Modifier.weight(1f), expanded = disclosure.expanded)
        }
        options.forEachIndexed { index, option ->
            key(option.value) {
                Choice(option, option.label, kind.tag, style, selected, actual, enabled, { onSelected(option.value) },
                    roundStart = disclosure == null && index == 0, roundEnd = index == options.lastIndex,
                    modifier = Modifier.weight(weights?.get(index)?.toFloat() ?: 1f))
            }
        }
    }
}

@Composable
private fun <T : Any> Choice(
    option: ParameterOption<T>?,
    label: String,
    tagPrefix: String,
    style: ChoiceStyle,
    selectedValue: T?,
    actualValue: T?,
    enabled: Boolean,
    onClick: () -> Unit,
    roundStart: Boolean,
    roundEnd: Boolean,
    modifier: Modifier,
    expanded: Boolean? = null,
) {
    val (typography, geometry, compact) = style
    val value = option?.value
    val selected = value != null && value == selectedValue
    val actual = value != null && value == actualValue
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val shape = animatedChoiceShape(interaction, selected, roundStart, roundEnd, compact)
    val foreground = if (selected) colors.onPrimary else colors.onSurface
    val rippleColor = rememberUpdatedState(foreground)
    // Updating tint must not recreate an in-flight ripple.
    val indication = remember { ripple(color = { rippleColor.value }) }

    val background = if (selected) colors.primary else colors.surfaceContainerHigh
    val status = stringResource(when {
        selected && actual -> R.string.home_state_both
        selected -> R.string.home_state_target
        actual -> R.string.home_state_actual
        else -> R.string.home_state_none
    })
    val action = if (expanded == null) {
        Modifier.selectable(
            selected = selected, enabled = enabled, role = Role.RadioButton,
            interactionSource = interaction, indication = indication, onClick = onClick,
        )
    } else {
        Modifier.clickable(
            interactionSource = interaction, indication = indication, enabled = enabled, role = Role.Button,
            onClickLabel = stringResource(if (expanded) R.string.home_collapse_choices else R.string.home_expand_choices),
            onClick = onClick,
        )
    }
    val tag = if (expanded == null) "$tagPrefix-$value" else "$tagPrefix-disclosure"
    Layout(
        modifier = modifier.clip(shape).background(background).then(action).testTag(tag)
            .semantics(mergeDescendants = true) {
                contentDescription = label
                stateDescription = status
            },
        content = {
            Row(horizontalArrangement = Arrangement.spacedBy(ButtonDefaults.IconSpacing),
                verticalAlignment = Alignment.CenterVertically) {
                Column(
                    modifier = if (expanded == null) Modifier else Modifier.weight(1f, fill = false),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (option?.unit != null) {
                        ValueWithUnit(option.primary, option.unit, typography.primary, typography.unit, foreground)
                    } else {
                        Text(option?.primary ?: label, style = typography.primary, color = foreground)
                    }
                    option?.secondary?.let { Text(it, style = typography.secondary, color = foreground) }
                }
                if (expanded != null) {
                    Icon(painterResource(R.drawable.ic_home_expand), null,
                        Modifier.size(ButtonDefaults.IconSize).rotate(if (expanded) 180f else 0f),
                        tint = foreground)
                }
            }
            Box {
                if (selected) ChoiceTargetMarker(foreground, Modifier.align(Alignment.TopEnd))
                if (actual) Icon(
                    painterResource(R.drawable.ic_choice_bluetooth), null,
                    Modifier.align(Alignment.BottomEnd).size(ChoiceMarkerSize), tint = foreground,
                )
            }
        },
    ) { (label, markers), constraints ->
        val width = constraints.maxWidth
        val insets = geometry.paddingFor(constraints, label::minIntrinsicHeight)
        val text = label.measure(constraints.copy(minWidth = 0, minHeight = 0)
            .offset(-2 * insets.horizontal, -2 * insets.vertical))
        val height = geometry.heightFor(constraints, insets, text.height)
        val markerColumn = markers.measure(Constraints.fixed(geometry.markerSize,
            (height - 2 * insets.vertical).coerceAtLeast(0)))

        layout(width, height) {
            val shift = if (selected || actual) geometry.labelShift else 0
            text.placeRelative((width - text.width) / 2 - shift, (height - text.height) / 2)
            markerColumn.placeRelative(width - insets.horizontal + geometry.markerEndOffset - markerColumn.width,
                insets.vertical)
        }
    }
}

@Composable
private fun animatedChoiceShape(
    interaction: MutableInteractionSource, selected: Boolean, roundStart: Boolean, roundEnd: Boolean, compact: Boolean,
): Shape {
    val pressed by interaction.collectIsPressedAsState()
    val restingShape = if (compact) MaterialTheme.shapes.small else MaterialTheme.shapes.medium
    val pressedShape = if (compact) MaterialTheme.shapes.extraSmall else restingShape
    val pressedRoundness = if (compact) -1f else 0f
    fun cornerTarget(rowEdge: Boolean) = when {
        pressed -> pressedRoundness
        selected || (!compact && rowEdge) -> 1f
        else -> 0f
    }
    val motion = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    val startRoundness by animateFloatAsState(cornerTarget(roundStart), motion, label = "choiceStartCorner")
    val endRoundness by animateFloatAsState(cornerTarget(roundEnd), motion, label = "choiceEndCorner")
    return parameterChoiceShape(restingShape, pressedShape, startRoundness, endRoundness)
}
