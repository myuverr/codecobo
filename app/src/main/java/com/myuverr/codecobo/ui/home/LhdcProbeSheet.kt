// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.myuverr.codecobo.R
import com.myuverr.codecobo.controller.LhdcProbeOutcome
import com.myuverr.codecobo.controller.LhdcProbePhase
import com.myuverr.codecobo.controller.LhdcProbeViewModel
import com.myuverr.codecobo.controller.ProbeReadiness
import com.myuverr.codecobo.controller.ProbeReportOutcome
import com.myuverr.codecobo.controller.ProbeRestoreOutcome
import com.myuverr.codecobo.platform.CodecNames
import com.myuverr.codecobo.presentation.AudioText
import com.myuverr.codecobo.presentation.lhdcBitrateKbps
import com.myuverr.codecobo.ui.theme.LocalAppTypeScale
import java.text.NumberFormat

@Composable
internal fun LhdcProbeIntro(enabled: Boolean, onOpen: () -> Unit, onDismissIntro: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton(
            onClick = onOpen, enabled = enabled, modifier = Modifier.weight(1f).testTag("probe-intro"),
            contentPadding = PaddingValues(horizontal = 0.dp),
        ) {
            Text(stringResource(R.string.probe_intro), Modifier.fillMaxWidth())
        }
        IconButton(onClick = onDismissIntro, enabled = enabled) {
            Icon(painterResource(R.drawable.ic_probe_dismiss), stringResource(R.string.probe_dismiss_intro))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LhdcProbeSheet(
    readiness: ProbeReadiness,
    running: LhdcProbeViewModel.Running?,
    authorizing: Boolean,
    readingBack: Boolean,
    clearing: Boolean,
    updated: Boolean,
    status: LhdcFilterStatus,
    hasReport: Boolean,
    error: String?,
    outcome: LhdcProbeOutcome?,
    canDismiss: () -> Boolean,
    onStart: () -> Unit,
    onClear: () -> Unit,
    onNearby: () -> Unit,
    onAccess: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    onUpdated: () -> Unit,
) {
    val locked = authorizing || running != null || readingBack || updated || clearing
    val closing = updated && canDismiss()
    val canHide = rememberUpdatedState(canDismiss)
    val finish = rememberUpdatedState(onUpdated)
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        confirmValueChange = { it != SheetValue.Hidden || canHide.value() },
    )
    LaunchedEffect(closing) {
        if (closing) {
            if (sheetState.isVisible) sheetState.hide()
            finish.value()
        }
    }
    ModalBottomSheet(
        sheetState = sheetState,
        onDismissRequest = { if (canDismiss() && !updated) onDismiss() },
        sheetGesturesEnabled = !locked,
        dragHandle = if (locked) null else { { BottomSheetDefaults.DragHandle() } },
        properties = ModalBottomSheetProperties(
            shouldDismissOnBackPress = !locked,
            shouldDismissOnClickOutside = !locked,
        ),
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = LocalAppTypeScale.current.gutter)
                .padding(top = if (locked) 24.dp else 0.dp, bottom = 24.dp)
                .testTag("lhdc-probe-sheet"),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.probe_filter_lhdc), Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleLarge)
            if (running != null || authorizing || readingBack || updated) {
                ProbeActivity(running, authorizing, onCancel)
            } else {
                ProbeOptions(
                    status, hasReport, readiness, clearing, error, outcome,
                    onStart = { if (sheetState.targetValue == SheetValue.Expanded) onStart() },
                    onClear = { if (sheetState.targetValue == SheetValue.Expanded) onClear() },
                    onNearby, onAccess,
                )
            }
        }
    }
}

@Composable
private fun ColumnScope.ProbeActivity(running: LhdcProbeViewModel.Running?, authorizing: Boolean, onCancel: () -> Unit) {
    val phase = running?.phase
    if (phase is LhdcProbePhase.Scanning && !running.stopping) {
        ProbeTargetReadout(phase)
        ProbeProgress(phase.covered, phase.planned)
    } else {
        val stage = when {
            phase == LhdcProbePhase.Restoring -> R.string.probe_restoring
            running?.stopping == true -> R.string.probe_stopping
            phase == LhdcProbePhase.Preparing -> R.string.probe_preparing
            authorizing -> R.string.probe_authorizing
            else -> R.string.probe_finishing
        }
        Text(stringResource(stage), style = MaterialTheme.typography.titleSmall)
        LinearProgressIndicator(Modifier.fillMaxWidth(), strokeCap = StrokeCap.Round)
    }
    if (running?.canCancel == true) {
        TextButton(onCancel, Modifier.align(Alignment.End)) { Text(stringResource(R.string.notice_cancel)) }
    }
}

@Composable
private fun ProbeTargetReadout(phase: LhdcProbePhase.Scanning) {
    val (group, version, level) = phase.target
    val audio = AudioText(LocalResources.current)
    val bitrate = lhdcBitrateKbps(version, level)
    val typography = MaterialTheme.typography
    val supporting = MaterialTheme.colorScheme.onSurfaceVariant

    Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.semantics(mergeDescendants = true) {}) {
        Text(stringResource(R.string.probe_testing_target, checkNotNull(CodecNames.lhdcName(group.id))),
            style = typography.titleSmall, color = supporting)
        AudioReadout(
            value = bitrate?.toString() ?: audio.adaptiveLabel(),
            unit = bitrate?.let { stringResource(R.string.audio_bitrate_unit) },
            valueStyle = typography.headlineSmallEmphasized,
            unitStyle = typography.bodyMedium,
        )
        val details = buildList {
            add(audio.rate(group.sampleRate).replace(' ', '\u00a0'))
            add(audio.bitsLabel(group.bitsPerSample).replace(' ', '\u00a0'))
            if (phase.showChannel) add(audio.channelLabel(group.channelMode))
        }
        Text(details.joinToString(stringResource(R.string.audio_field_separator)),
            style = typography.bodyMedium, color = supporting)
    }
}

@Composable
private fun ProbeProgress(covered: Int, planned: Int) {
    val locale = LocalConfiguration.current.locales[0]
    val percent = remember(locale) { NumberFormat.getPercentInstance(locale) }
    val progress = covered.toFloat() / planned
    val label = percent.format((covered * 100 / planned) / 100.0)
    val style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum")
    val measure = rememberTextMeasurer().measure(percent.format(1), style, maxLines = 1)
    val labelWidth = with(LocalDensity.current) { measure.size.width.toDp() }
    val indicator: @Composable (Modifier) -> Unit = { modifier ->
        LinearProgressIndicator(progress = { progress }, modifier = modifier.testTag("probe-progress"),
            strokeCap = StrokeCap.Round)
    }
    val percentage: @Composable () -> Unit = {
        Text(label, Modifier.width(labelWidth).clearAndSetSemantics {}, style = style, textAlign = TextAlign.End)
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= labelWidth * 4) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                indicator(Modifier.weight(1f))
                percentage()
            }
        } else {
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                percentage()
                indicator(Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun ProbeOptions(
    status: LhdcFilterStatus,
    hasReport: Boolean,
    readiness: ProbeReadiness,
    clearing: Boolean,
    error: String?,
    outcome: LhdcProbeOutcome?,
    onStart: () -> Unit,
    onClear: () -> Unit,
    onNearby: () -> Unit,
    onAccess: () -> Unit,
) {
    val ready = readiness == ProbeReadiness.READY || readiness == ProbeReadiness.ASSOCIATION_REQUIRED
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (hasReport) ProbeSummary(status)
        else Text(stringResource(R.string.probe_explain), style = MaterialTheme.typography.bodyMedium)

        val hint = when {
            ready || clearing -> R.string.probe_sound_hint
            readiness == ProbeReadiness.NEARBY -> R.string.home_permission_hint
            readiness == ProbeReadiness.ACCESS || error != null || outcome != null -> null
            else -> R.string.probe_start_unavailable
        }
        hint?.let {
            Text(stringResource(it), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    val notice = error ?: outcome?.let {
        val message = it.probeRestoreWarning() ?: when (it.report) {
            ProbeReportOutcome.PUBLISHED, ProbeReportOutcome.CANCELLED -> null
            else -> if (status == LhdcFilterStatus.UNFILTERED) R.string.probe_not_updated else R.string.probe_kept_result
        }
        message?.let { id -> stringResource(id) }
    }
    notice?.let {
        Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
    }
    ProbeActions(
        primary = {
            when {
                ready || clearing -> Button(onStart, enabled = !clearing, modifier = Modifier.testTag("start-lhdc-probe")) {
                    Text(stringResource(if (hasReport) R.string.probe_retest else R.string.probe_start))
                }
                readiness == ProbeReadiness.NEARBY -> TextButton(onNearby) { Text(stringResource(R.string.home_permissions)) }
                readiness == ProbeReadiness.ACCESS -> TextButton(onAccess) { Text(stringResource(R.string.settings_access)) }
            }
        },
        secondary = {
            if (hasReport) {
                TextButton(onClear, enabled = !clearing && readiness != ProbeReadiness.WAITING,
                    modifier = Modifier.testTag("clear-lhdc-probe")) {
                    Text(stringResource(R.string.probe_clear))
                }
            }
        },
    )
}

@Composable
private fun ProbeSummary(status: LhdcFilterStatus) {
    val (title, body) = when (status) {
        LhdcFilterStatus.UNFILTERED -> R.string.probe_saved_title to R.string.probe_saved_body
        LhdcFilterStatus.FILTERED -> R.string.probe_filtered_title to null
        LhdcFilterStatus.NEEDS_RETEST -> R.string.probe_retest_title to R.string.probe_retest_body
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(painterResource(status.iconRes), null, Modifier.size(20.dp), tint = status.tone().content)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleSmall)
            body?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

@Composable
private fun ProbeActions(primary: @Composable () -> Unit, secondary: @Composable () -> Unit) {
    Layout(content = { Box { primary() }; Box { secondary() } }, modifier = Modifier.fillMaxWidth()) { items, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val first = items[0].measure(loose)
        val second = items[1].measure(loose)
        val gap = 8.dp.roundToPx()
        val width = constraints.maxWidth
        val wrap = first.width > 0 && second.width > 0 && first.width + gap + second.width > width
        val height = if (wrap) first.height + gap + second.height else maxOf(first.height, second.height)
        layout(width, height) {
            first.placeRelative(width - first.width, if (wrap) 0 else (height - first.height) / 2)
            second.placeRelative(0, if (wrap) first.height + gap else (height - second.height) / 2)
        }
    }
}

internal fun LhdcProbeOutcome.probeRestoreWarning(): Int? = when (restore) {
    ProbeRestoreOutcome.VERIFIED, ProbeRestoreOutcome.NO_WRITE -> null
    ProbeRestoreOutcome.UNVERIFIED ->
        if (report == ProbeReportOutcome.PUBLISHED) R.string.probe_updated_restore_unverified
        else R.string.probe_not_updated_restore_unverified
}
