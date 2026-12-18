// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.preferences

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import com.myuverr.codecobo.platform.AbsoluteVolumeControl.Notice

/** Scoped to a device in one open panel. Only its latest operation may speak for it. */
internal class VolumePreferenceFeedback(private var deliver: ((Notice?) -> Unit)?) : AutoCloseable {
    private var operation = 0L
    var notice by mutableStateOf<Notice?>(null)
        private set

    fun begin(): (Notice) -> Unit {
        val id = ++operation
        report(null)
        return { if (id == operation) report(it) }
    }

    private fun report(value: Notice?) {
        val receiver = deliver ?: return
        notice = value
        receiver(value)
    }

    override fun close() { deliver = null }
}

@Composable
internal fun rememberVolumePreferenceFeedback(
    device: Any,
    onNotice: (Notice?) -> Unit = {},
): VolumePreferenceFeedback {
    val deliver by rememberUpdatedState(onNotice)
    val feedback = remember(device) { VolumePreferenceFeedback { deliver(it) } }
    DisposableEffect(feedback) { onDispose(feedback::close) }
    return feedback
}
