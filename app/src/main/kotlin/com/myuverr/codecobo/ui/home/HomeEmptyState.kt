// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.myuverr.codecobo.R
import com.myuverr.codecobo.ui.components.LocalFloatingNavigationClearance
import com.myuverr.codecobo.ui.theme.LocalAppTypeScale
import com.myuverr.codecobo.ui.theme.LocalPageSurface

@Composable
internal fun OfflineHome(
    state: HomeState,
    modifier: Modifier,
    onOpenBluetooth: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val connection = state.connection
    when {
        connection == null || (connection.bluetoothPermission && state.busy) -> LoadingHome(modifier)
        !connection.bluetoothPermission -> HomeEmptyState(
            title = stringResource(R.string.home_permission_title),
            description = stringResource(R.string.home_permission_hint),
            actionLabel = stringResource(R.string.home_permissions),
            onAction = onOpenSettings,
            modifier = modifier,
        )
        else -> HomeEmptyState(
            title = stringResource(R.string.home_disconnected),
            actionLabel = stringResource(R.string.home_bluetooth),
            onAction = onOpenBluetooth,
            modifier = modifier,
        )
    }
}

@Composable
private fun LoadingHome(modifier: Modifier) {
    val type = LocalAppTypeScale.current
    Box(
        modifier.fillMaxWidth().testTag("offline-viewport")
            .padding(bottom = LocalFloatingNavigationClearance.current),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.widthIn(max = type.offlineMaxWidth)
                .verticalScroll(rememberScrollState()).padding(type.gutter),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(type.gutter),
        ) {
            CircularProgressIndicator()
            Text(
                stringResource(R.string.home_loading_title),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun HomeEmptyState(
    title: String,
    actionLabel: String,
    onAction: () -> Unit,
    modifier: Modifier,
    description: String? = null,
) {
    val type = LocalAppTypeScale.current
    // Barely-there brand tint: the artwork should read before the backdrop does.
    val backdrop = lerp(LocalPageSurface.current.value, MaterialTheme.colorScheme.primary, .12f)
    BoxWithConstraints(
        modifier.fillMaxWidth().testTag("offline-viewport")
            .padding(bottom = LocalFloatingNavigationClearance.current),
        contentAlignment = Alignment.TopCenter,
    ) {
        val midpoint = maxHeight / 2
        // Square backdrop spanning two thirds of the column.
        val backdropSize = (minOf(maxWidth, type.offlineMaxWidth) - type.gutter * 2) * 2f / 3f
        Column(
            Modifier.widthIn(max = type.offlineMaxWidth).fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = type.gutter).padding(bottom = type.gutter),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(type.gutter),
        ) {
            // The artwork closes the upper half; the title and action start the lower half.
            Box(Modifier.heightIn(min = midpoint), contentAlignment = Alignment.BottomCenter) {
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
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    title,
                    Modifier.semantics { heading() },
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                )
                if (description != null) {
                    Text(
                        description,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
            Button(onAction, Modifier.heightIn(min = 48.dp)) {
                Text(actionLabel, Modifier.weight(1f, fill = false), textAlign = TextAlign.Center)
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Icon(painterResource(R.drawable.ic_home_external), null, Modifier.size(ButtonDefaults.IconSize))
            }
        }
    }
}
