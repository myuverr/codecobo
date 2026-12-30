// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.myuverr.codecobo.R
import com.myuverr.codecobo.ui.components.PageNote
import com.myuverr.codecobo.ui.theme.LocalAppTypeScale
import com.myuverr.codecobo.ui.theme.LocalPageSurface

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun HomeEmptyState(state: HomeState, actions: HomeActions, viewportHeight: Dp) {
    val notices = state.notices
    val notice = notices.device
    val type = LocalAppTypeScale.current
    val audioRead = state.audioOptionsRead != null
    val profileNotice = notices.profiles
    val related = profileNotice.takeIf { audioRead }
    val compactStatus = notice?.reading == true || audioRead
    Box(Modifier.fillMaxWidth().testTag("offline-viewport"), contentAlignment = Alignment.TopCenter) {
        BoxWithConstraints(Modifier.widthIn(max = type.offlineMaxWidth).fillMaxWidth()) {
            val backdropSize = (maxWidth - type.gutter * 2).coerceAtLeast(0.dp) * 2f / 3f
            val progressHeight = if (state.hasConnectedDevices) viewportHeight / 2
                else (viewportHeight - type.gutter).coerceAtLeast(0.dp)
            Column(
                Modifier.fillMaxWidth().padding(horizontal = type.gutter).padding(bottom = type.gutter),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(type.gutter),
            ) {
                if (!compactStatus) {
                    // The artwork closes the upper half; the title and action start the lower half.
                    val backdrop = lerp(LocalPageSurface.current.value, MaterialTheme.colorScheme.primary, .12f)
                    Box(Modifier.heightIn(min = viewportHeight / 2), contentAlignment = Alignment.BottomCenter) {
                        Box(
                            Modifier.size(backdropSize).background(backdrop, MaterialShapes.Cookie4Sided.toShape()),
                            contentAlignment = Alignment.Center,
                        ) {
                            HeadphoneIllustration(
                                Modifier.padding(type.gutter).aspectRatio(HeadphoneArtworkAspectRatio),
                                centerInk = true,
                            )
                        }
                    }
                }
                if (notice != null) {
                    Column(
                        Modifier.fillMaxWidth().heightIn(min = if (compactStatus) progressHeight else 0.dp),
                        verticalArrangement = Arrangement.spacedBy(if (audioRead) 12.dp else type.gutter, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (notice.reading || related?.reading == true) HomeLoadingIndicator()
                        EmptyNoticeText(notice, related)
                        (notice.action ?: related?.action)?.let { HomeRecoveryAction(it, state, actions, prominent = true) }
                    }
                }
                if (!audioRead) HomeInlineNotice(profileNotice, state, actions)
            }
        }
    }
}

@Composable
private fun EmptyNoticeText(notice: HomeNotice, related: HomeNotice? = null) {
    Column(
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (notice.reading) {
            CenteredStatusText(stringResource(notice.title))
        } else {
            Text(stringResource(notice.title), Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center)
        }
        (related?.title ?: notice.description)?.let { CenteredStatusText(stringResource(it)) }
    }
}

@Composable
private fun CenteredStatusText(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
}

@Composable
internal fun HomeInlineNotice(notice: HomeNotice?, state: HomeState, actions: HomeActions) {
    if (notice == null) return
    Column(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (notice.reading) LinearProgressIndicator(Modifier.fillMaxWidth())
        Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
            PageNote(stringResource(notice.title))
            notice.description?.let { PageNote(stringResource(it)) }
        }
        notice.action?.let { HomeRecoveryAction(it, state, actions, prominent = false) }
    }
}

@Composable
internal fun HomeRecoveryAction(
    recovery: HomeRecovery,
    state: HomeState,
    actions: HomeActions,
    prominent: Boolean,
    modifier: Modifier = Modifier,
) {
    val address = state.selectedAddress
    val onClick: () -> Unit = when (recovery) {
        HomeRecovery.BLUETOOTH_SETTINGS -> actions.onOpenBluetooth
        HomeRecovery.NEARBY_ACCESS -> actions.onOpenSettings
        HomeRecovery.DEVICE_ACCESS -> actions.onOpenDeviceAccess
        HomeRecovery.ASSOCIATE, HomeRecovery.RETRY_ASSOCIATION -> { { actions.onAssociateDevice(checkNotNull(address)) } }
        HomeRecovery.RETRY_READS -> { { actions.onRetryReads(checkNotNull(address)) } }
        HomeRecovery.RETRY_BLUETOOTH -> actions.onRetryBluetooth
    }
    val enabled = when (recovery) {
        HomeRecovery.ASSOCIATE, HomeRecovery.RETRY_ASSOCIATION, HomeRecovery.RETRY_BLUETOOTH -> !state.busy
        else -> true
    }
    if (prominent) {
        Button(onClick, modifier.heightIn(min = 48.dp), enabled = enabled) {
            Text(stringResource(recovery.label), Modifier.weight(1f, fill = false), textAlign = TextAlign.Center)
            if (recovery == HomeRecovery.BLUETOOTH_SETTINGS) {
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Icon(painterResource(R.drawable.ic_home_external), null, Modifier.size(ButtonDefaults.IconSize))
            }
        }
    } else {
        TextButton(onClick, modifier, enabled = enabled) { Text(stringResource(recovery.label)) }
    }
}

/** Hold a frame when motion is disabled without announcing completion of an indeterminate read. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun HomeLoadingIndicator(modifier: Modifier = Modifier) {
    val spinning = (rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f) > 0f
    val color = MaterialTheme.colorScheme.primary
    if (spinning) {
        LoadingIndicator(modifier = modifier, color = color)
    } else {
        LoadingIndicator(
            progress = { 0f }, color = color, polygons = LoadingIndicatorDefaults.IndeterminateIndicatorPolygons,
            modifier = modifier.clearAndSetSemantics { progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate },
        )
    }
}
