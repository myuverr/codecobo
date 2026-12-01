// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.roundToInt

@Composable
internal fun <T : Any> ExpandableParameterChoices(
    kind: ParameterKind,
    label: String,
    orderedOptions: List<ParameterOption<T>>,
    alternate: ParameterOption<T>?,
    emptyLabel: String,
    selected: T?,
    actual: T?,
    enabled: Boolean,
    onSelected: (T) -> Unit,
) {
    val alternateOptions = listOfNotNull(alternate)
    if (orderedOptions.size < 2) {
        ParameterChoices(kind, orderedOptions + alternateOptions, selected, actual, enabled, onSelected)
        return
    }

    var expanded by rememberSaveable { mutableStateOf(false) }
    val selectedIndex = orderedOptions.indexOfFirst { it.value == selected }
    val selectedOption = orderedOptions.getOrNull(selectedIndex)
    val selectAndCollapse: (T) -> Unit = { value ->
        onSelected(value)
        expanded = false
    }
    val motion = MaterialTheme.motionScheme
    Column(Modifier.fillMaxWidth()) {
        ParameterChoiceRow(kind, alternateOptions, selected, actual, enabled, selectAndCollapse,
            disclosure = ChoiceDisclosure(selectedOption, emptyLabel, expanded) { expanded = !expanded })
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(motion.fastSpatialSpec(), expandFrom = Alignment.Top) + fadeIn(motion.fastEffectsSpec()),
            exit = shrinkVertically(motion.defaultSpatialSpec(), shrinkTowards = Alignment.Top) + fadeOut(motion.fastEffectsSpec()),
        ) {
            val panelRequester = remember { BringIntoViewRequester() }
            var panelPlaced by remember { mutableStateOf(false) }
            if (expanded && panelPlaced) {
                LaunchedEffect(panelRequester) { panelRequester.bringIntoView() }
            }
            Surface(
                // Use the panel's full bounds rather than the animated wrapper's clipped bounds.
                modifier = Modifier.fillMaxWidth().padding(top = ChoiceGap)
                    .bringIntoViewRequester(panelRequester).onPlaced { panelPlaced = true },
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Box(Modifier.padding(ChoiceGap)) {
                    ParameterChoices(kind, orderedOptions, selected, actual, enabled && expanded, selectAndCollapse,
                        compact = true)
                }
            }
        }
        if (enabled && selectedOption != null) {
            ParameterSlider(kind, label, orderedOptions, selectedIndex, onSelected,
                modifier = Modifier.padding(top = ChoiceGap))
        }
    }
}

@Composable
private fun <T : Any> ParameterSlider(
    kind: ParameterKind,
    title: String,
    options: List<ParameterOption<T>>,
    selectedIndex: Int,
    onSelected: (T) -> Unit,
    modifier: Modifier,
) {
    val lastIndex = options.lastIndex
    val state = remember(lastIndex) { SliderState(steps = lastIndex - 1, trackRange = 0f..lastIndex.toFloat()) }
    state.value = selectedIndex.toFloat()
    val selectIndex: (Int) -> Unit = { index ->
        if (index != selectedIndex) onSelected(options[index].value)
    }
    val selectedLabel = options[selectedIndex].label
    val endpointInput = if (lastIndex == 1) {
        Modifier.twoEndpointInput(selectedIndex, LocalLayoutDirection.current, selectIndex)
    } else Modifier
    Slider(
        state = state,
        onValueChange = { selectIndex(it.roundToInt()) },
        modifier = modifier.fillMaxWidth().testTag("${kind.tag}-slider").semantics {
            contentDescription = title
            stateDescription = selectedLabel
        }.then(endpointInput),
    )
}

// With zero intermediate steps, Material's fractional key and accessibility increments won't change the option.
private fun Modifier.twoEndpointInput(
    selectedIndex: Int,
    layoutDirection: LayoutDirection,
    selectIndex: (Int) -> Unit,
): Modifier = semantics {
    setProgress { target ->
        if (target == selectedIndex.toFloat()) return@setProgress false
        selectIndex(if (target > selectedIndex) 1 else 0)
        true
    }
}.onPreviewKeyEvent { event ->
    val rightIndex = if (layoutDirection == LayoutDirection.Ltr) 1 else 0
    val index = when (event.key) {
        Key.DirectionLeft, Key.NumPadDirectionLeft -> 1 - rightIndex
        Key.DirectionRight, Key.NumPadDirectionRight -> rightIndex
        Key.PageUp, Key.NumPadPageUp -> 1
        Key.PageDown, Key.NumPadPageDown -> 0
        else -> return@onPreviewKeyEvent false
    }
    if (event.type == KeyEventType.KeyDown) selectIndex(index)
    true
}
