// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.controller

import android.content.IntentSender
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.LhdcReportRevision
import com.myuverr.codecobo.core.SubmissionIntent
import com.myuverr.codecobo.core.WriteArbiter
import com.myuverr.codecobo.platform.DiagnosticOperation
import java.util.function.Consumer

internal sealed interface SaveAction {
    data object Prepare : SaveAction
    data class AuthorizeProbe(val onAuthorized: () -> Unit) : SaveAction
    data class Configure(
        val request: CodecRequest,
        val intent: SubmissionIntent,
        val explicitLhdcEdit: Boolean,
        val probeSource: LhdcReportRevision?,
    ) : SaveAction
    data class RestorePreference(val enabled: Boolean) : SaveAction
}

/** Captures the operation's address and, for audio work, its connection and write lease. */
internal class SaveTransaction(
    val id: Long,
    val address: String,
    val action: SaveAction,
    val connectionGeneration: Long?,
    val lease: WriteArbiter.Lease?,
    val diagnostic: DiagnosticOperation,
    private var pending: Consumer<IntentSender>?,
    private var notice: Consumer<String>?,
) {
    /** Audio work is bound to the connection it started on; a restore toggle is not. */
    val connectionBound get() = connectionGeneration != null
    val authorizingProbe get() = action is SaveAction.AuthorizeProbe

    var waitingSystem = false
    var writeStarted = false
    var timeout: Runnable? = null

    fun showPending(sender: IntentSender) {
        val callback = pending
        pending = null
        callback?.accept(sender)
    }

    fun takeNotice(): Consumer<String>? = notice.also { notice = null }

    fun clearCallbacks() {
        pending = null
        notice = null
    }
}
