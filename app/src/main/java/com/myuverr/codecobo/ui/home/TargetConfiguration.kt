// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.myuverr.codecobo.R
import com.myuverr.codecobo.controller.SubmissionFeedback
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.LHDC_ADAPTIVE_LEVEL
import com.myuverr.codecobo.platform.CodecNames
import com.myuverr.codecobo.platform.VendorMode
import com.myuverr.codecobo.presentation.AudioText
import com.myuverr.codecobo.presentation.lhdcBitrateKbps
import com.myuverr.codecobo.ui.LocalNavigationActionSize
import com.myuverr.codecobo.ui.components.PageNote
import com.myuverr.codecobo.ui.theme.adaptiveSp

@Composable
internal fun PendingTarget(state: HomeState, names: Map<CodecId, String>) {
    val summary = homePendingSummary(state, LocalResources.current, names)
    val unavailable = state.submission == null && (state.savedDraftUnavailable || state.targetUnavailable)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 27.dp)
            .semantics { liveRegion = LiveRegionMode.Polite }.padding(horizontal = 2.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        if (state.changingDevice || unavailable) {
            Text(stringResource(when {
                state.changingDevice -> R.string.home_switching_device
                state.savedDraftUnavailable -> R.string.home_saved_unavailable
                else -> R.string.home_target_unavailable
            }),
                fontSize = 11.adaptiveSp, lineHeight = 17.adaptiveSp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else if (summary != null) {
            Icon(painterResource(R.drawable.ic_home_target), null, Modifier.size(13.dp),
                tint = MaterialTheme.colorScheme.primary)
            Text(summary, Modifier.weight(1f).testTag("pending-summary"),
                fontSize = 11.adaptiveSp, lineHeight = 17.adaptiveSp,
                color = if (state.submission != null)
                    MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun TargetConfiguration(state: HomeState, actions: HomeActions, names: Map<CodecId, String>) {
    if (state.connection == null) return
    val resources = LocalResources.current
    val audio = AudioText(resources)
    val codecs = state.codecIds.map { id ->
        val name = names[id] ?: CodecNames.fallback(resources, id)
        val label = codecLabel(name)
        ParameterOption(id.key, name, label.family, label.variant)
    }
    val rateUnit = stringResource(R.string.audio_rate_unit)
    val bitsUnit = stringResource(R.string.audio_bits_unit)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(17.dp)) {
        ParameterGroup(
            ParameterKind.CODEC, stringResource(R.string.home_codec), codecs.size,
            trailing = if (codecs.isEmpty()) null else { { ChoiceLegend() } },
        ) {
            ParameterChoices(ParameterKind.CODEC, codecs, state.selectedCodecId?.key, state.observedCodecId,
                state.canEditDraft, actions.onCodecSelected)
            state.selectedAddress?.takeIf { state.showProbeIntro && state.parameters.lhdcCodec == null }?.let { address ->
                LhdcProbeIntro(state.canOpenProbe, { actions.onOpenProbe(address) }) {
                    actions.onDismissProbeIntro(address)
                }
            }
        }
        VendorModePreference(
            mode = VendorMode.LOW_LATENCY, title = stringResource(R.string.vendor_low_latency_title),
            caption = stringResource(R.string.vendor_low_latency_caption),
            checked = state.vendorModeEnabled(VendorMode.LOW_LATENCY),
            enabled = state.canChangeVendorMode && !state.vendorBusy.contains(VendorMode.LOW_LATENCY),
            busy = state.vendorBusy.contains(VendorMode.LOW_LATENCY),
        ) { actions.onVendorModeChanged(VendorMode.LOW_LATENCY, it) }
        AudioParameterGroup(
            state, actions, ParameterKind.RATE, stringResource(R.string.home_rate), ParameterValues::sampleRate,
        ) { ParameterOption(it, audio.rate(it), audio.rateValue(it), unit = rateUnit) }
        AudioParameterGroup(
            state, actions, ParameterKind.BITS, stringResource(R.string.home_bits), ParameterValues::bitsPerSample,
        ) { ParameterOption(it, audio.bitsLabel(it), audio.bitsValue(it), unit = bitsUnit) }
        AudioParameterGroup(
            state, actions, ParameterKind.QUALITY, stringResource(R.string.home_quality), ParameterValues::ldacPolicy,
        ) { ParameterOption(it, audio.policyLabel(it)) }
        LhdcParameterGroup(state, actions, audio)
        VendorModePreference(
            mode = VendorMode.HI_RES, title = stringResource(R.string.vendor_hires_title),
            caption = stringResource(R.string.vendor_hires_caption),
            checked = state.vendorModeEnabled(VendorMode.HI_RES),
            enabled = state.canChangeVendorMode && !state.vendorBusy.contains(VendorMode.HI_RES),
            busy = state.vendorBusy.contains(VendorMode.HI_RES),
        ) { actions.onVendorModeChanged(VendorMode.HI_RES, it) }
        AudioParameterGroup(
            state, actions, ParameterKind.CHANNEL, stringResource(R.string.home_channel), ParameterValues::channelMode,
        ) { ParameterOption(it, audio.channelLabel(it)) }
    }
}

@Composable
private fun <T : Any> AudioParameterGroup(
    state: HomeState,
    actions: HomeActions,
    kind: ParameterKind,
    title: String,
    field: (ParameterValues) -> ParameterValue<T>,
    format: (T) -> ParameterOption<T>,
) {
    val parameter = field(state.parameters)
    ParameterGroup(kind, title, parameter.options.size, targetUnavailable = parameter.unavailable) {
        ParameterChoices(kind, parameter.options.map(format), parameter.selected, parameter.observed, state.canEditDraft,
            { actions.onParameterSelected(parameterEdit(field, it)) })
    }
}

@Composable
private fun LhdcParameterGroup(state: HomeState, actions: HomeActions, audio: AudioText) {
    val codec = state.parameters.lhdcCodec ?: return
    val parameter = state.parameters.lhdcLevel
    val title = stringResource(R.string.home_target_bitrate)
    val filterAddress = state.selectedAddress?.takeIf { state.canDiscoverProbe }
    key(codec) {
        ParameterGroup(
            ParameterKind.QUALITY, title, parameter.options.size,
            targetUnavailable = parameter.unavailable,
            trailing = if (filterAddress != null) {
                {
                    LhdcFilterButton(state.parameters.lhdcFilterStatus, state.canOpenProbe) {
                        actions.onOpenProbe(filterAddress)
                    }
                }
            } else null,
        ) {
            val tested = state.parameters.lhdcFilterStatus == LhdcFilterStatus.FILTERED
            // The protocol and the capability mask describe what the hardware could do, not what it
            // does on this device; a level is only adjustable once it has been probed here.
            if (!tested) PageNote(stringResource(R.string.home_bitrate_untested))
            val (fixedLevels, adaptiveLevels) = parameter.options.partition { it != LHDC_ADAPTIVE_LEVEL }
            val unit = stringResource(R.string.audio_bitrate_unit)
            val fixedOptions = fixedLevels.sorted().map { level ->
                val bitrate = checkNotNull(lhdcBitrateKbps(codec, level))
                ParameterOption(level, audio.bitrateLabel(bitrate), primary = bitrate.toString(), unit = unit)
            }
            val adaptiveOption = adaptiveLevels.firstOrNull()?.let { ParameterOption(it, audio.adaptiveLabel()) }
            ExpandableParameterChoices(
                kind = ParameterKind.QUALITY,
                label = title,
                orderedOptions = fixedOptions,
                alternate = adaptiveOption,
                emptyLabel = stringResource(R.string.home_fixed_bitrate),
                selected = parameter.selected,
                actual = parameter.observed,
                enabled = state.canEditDraft && tested,
                onSelected = { actions.onParameterSelected(parameterEdit(ParameterValues::lhdcLevel, it)) },
            )
        }
    }
}

@Composable
private fun ParameterGroup(
    kind: ParameterKind,
    title: String,
    optionCount: Int,
    targetUnavailable: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
    hint: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val showOptions = kind.showsOptions(optionCount, targetUnavailable)
    if (!showOptions && trailing == null && hint == null) return
    Column(Modifier.testTag("${kind.tag}-group"), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        ParameterHeading(title, trailing)
        if (showOptions) content() else hint?.invoke()
    }
}

@Composable
private fun ParameterHeading(title: String, trailing: (@Composable () -> Unit)?) {
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(5.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, fontSize = 12.adaptiveSp, lineHeight = 17.adaptiveSp, fontWeight = FontWeight.SemiBold)
        trailing?.invoke()
    }
}

@Composable
private fun ChoiceLegend() {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_choice_bluetooth), null, Modifier.size(13.dp), tint = MaterialTheme.colorScheme.primary)
            Text(stringResource(R.string.home_actual_legend), fontSize = 10.adaptiveSp, lineHeight = 15.adaptiveSp, color = MaterialTheme.colorScheme.primary)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            ChoiceTargetMarker(MaterialTheme.colorScheme.primary)
            Text(stringResource(R.string.home_target_legend), fontSize = 10.adaptiveSp, lineHeight = 15.adaptiveSp, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SubmitTarget(state: HomeState, onSubmit: () -> Unit, shown: Boolean, modifier: Modifier = Modifier) {
    val enabled = state.canSubmit && shown
    val savedTargetMatches = state.savedTargetMatches
    val savedDescription = stringResource(R.string.home_saved_unchanged)
    val actionDescription = stringResource(
        if (state.capabilities.isEmpty() && state.submission == null) R.string.home_prepare else R.string.home_submit,
    )
    val submittingDescription = stringResource(R.string.home_submitting)
    val completedDescription = stringResource(if (state.currentSubmission?.status == SubmissionFeedback.Status.SAVED)
        R.string.home_completed_saved else R.string.home_completed_applied)
    FilledIconButton(
        onClick = onSubmit,
        enabled = enabled,
        modifier = modifier.size(LocalNavigationActionSize.current).testTag("apply").semantics {
            contentDescription = actionDescription
            if (state.submitting) stateDescription = submittingDescription
            else if (savedTargetMatches) stateDescription = savedDescription
            else if (state.completedTargetMatches) stateDescription = completedDescription
        },
        colors = submitButtonColors(enabled),
        shape = MaterialShapes.Cookie9Sided.toShape(),
    ) {
        SubmitFeedback(state)
    }
}

/**
 * Saving usually leaves nothing to submit, so the button disables while the receipt is still drawing.
 * Resolving both palettes into one animated role keeps that handover from flashing.
 */
@Composable
private fun submitButtonColors(enabled: Boolean): IconButtonColors {
    val base = IconButtonDefaults.filledIconButtonColors()
    val live by animateFloatAsState(
        if (enabled) 1f else 0f,
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "submit-enabled",
    )
    val container = lerp(base.disabledContainerColor, base.containerColor, live)
    val content = lerp(base.disabledContentColor, base.contentColor, live)
    return base.copy(
        containerColor = container, contentColor = content,
        disabledContainerColor = container, disabledContentColor = content,
    )
}
