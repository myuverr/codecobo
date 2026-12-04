// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.controller

import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.SubmissionIntent

/** UI receipt for an explicit submission. */
data class SubmissionFeedback(
    val id: Long,
    val address: String,
    val request: CodecRequest,
    val intent: SubmissionIntent,
    val status: Status,
) {
    enum class Status { RUNNING, SAVED, APPLIED, NOT_ACHIEVED, FINISHED }

    fun completed(verified: Boolean, profileUpdated: Boolean, notAchieved: Boolean) = copy(status = when {
        notAchieved -> Status.NOT_ACHIEVED
        verified && intent.saves && profileUpdated -> Status.SAVED
        verified && intent.applies && !intent.saves &&
            (intent.profile == SubmissionIntent.ProfileUpdate.NONE || profileUpdated) -> Status.APPLIED
        else -> Status.FINISHED
    })
}
