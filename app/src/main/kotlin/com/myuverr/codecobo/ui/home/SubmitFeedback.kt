// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.myuverr.codecobo.R

/**
 * The faces' box. Icon Monks' floppy inks more of its artboard than the tab glyphs do and sits white on
 * a full primary circle, so it is drawn at 18dp to read the same size as their 24dp glyphs.
 */
private val FaceSize = 18.dp

/**
 * The loading indicator keeps its own margins inside its box, so this box is a little wider than the
 * faces and the spinning shape lands just under them.
 */
private val SavingSize = 22.dp

@Composable
internal fun SubmitFeedback(presentation: SubmitPresentation, modifier: Modifier = Modifier) {
    // Only a new verified save inks the package. Coming back to a receipt shows it finished.
    val receipt = presentation.savedReceipt
    val walk = remember { Animatable(1f) }
    var inked by remember { mutableStateOf(receipt) }
    LaunchedEffect(receipt) {
        if (receipt == null || receipt == inked) {
            walk.snapTo(1f)
            return@LaunchedEffect
        }
        inked = receipt
        walk.snapTo(0f)
        walk.animateTo(1f, tween(RevealMillis.toInt(), easing = LinearEasing))
    }
    val effects = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    AnimatedContent(
        targetState = presentation.face,
        modifier = modifier.size(SavingSize),
        transitionSpec = { fadeIn(effects) togetherWith fadeOut(effects) },
        contentAlignment = Alignment.Center,
        label = "submit-stage",
    ) { face ->
        when (face) {
            SubmitFace.SUBMIT -> Icon(painterResource(R.drawable.ic_action_save), null, Modifier.size(FaceSize).testTag("submit-save"))
            SubmitFace.APPLY_ONLY -> Icon(painterResource(R.drawable.ic_home_target), null, Modifier.size(FaceSize).testTag("submit-apply"))
            SubmitFace.SAVING -> HomeLoadingIndicator(Modifier.fillMaxSize().testTag("submit-loading"))
            SubmitFace.APPLIED -> Icon(painterResource(R.drawable.ic_choice_check), null, Modifier.size(FaceSize))
            SubmitFace.SAVED -> SavedPackage(walk.asState(), Modifier.size(FaceSize).testTag("submit-package"))
        }
    }
}
