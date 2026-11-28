// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

/** Effects authorized by the submit action. */
enum class SubmissionIntent(val applies: Boolean, val saves: Boolean) {
    NONE(false, false),
    APPLY(true, false),
    SAVE(false, true),
    APPLY_AND_SAVE(true, true);

    companion object {
        fun choose(target: CodecRequest?, actual: CodecState?, saved: CodecRequest?, restore: Boolean,
            restoreChanged: Boolean): SubmissionIntent {
            if (target == null || actual == null) return NONE
            val apply = !CodecRules.matches(target, actual)
            val save = restoreChanged || (restore && CodecRules.needsSave(target, actual, saved))
            return when {
                apply && save -> APPLY_AND_SAVE
                apply -> APPLY
                save -> SAVE
                else -> NONE
            }
        }
    }
}
