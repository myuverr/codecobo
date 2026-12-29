// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

/**
 * Audio and profile effects of a single confirmed editor target.
 * [targetLhdc] carries the target capability's LHDC identity, which the request id alone cannot
 * supply for a codec that only the system name identifies.
 */
data class SubmissionIntent(val applies: Boolean, val profile: ProfileUpdate = ProfileUpdate.NONE) {
    enum class ProfileUpdate { NONE, SAVE_TARGET, DISABLE_RESTORE }
    enum class TargetIntent { FOLLOW_OUTPUT, SAVE_SELECTED, CHANGE_OUTPUT }

    val saves get() = profile == ProfileUpdate.SAVE_TARGET

    companion object {
        fun choose(
            target: CodecRequest?,
            actual: CodecState?,
            saved: DeviceProfile?,
            targetIntent: TargetIntent,
            restoreEdit: Boolean?,
            targetLhdc: LhdcCodec?,
        ): SubmissionIntent? {
            val savedEnabled = saved?.enabled == true
            val restoreChanged = restoreEdit != null && restoreEdit != savedEnabled
            val restoreOn = restoreEdit ?: savedEnabled
            // A restore-only edit still needs readback, but does not authorize changing audio.
            val apply = targetIntent == TargetIntent.CHANGE_OUTPUT && target != null && !CodecRules.matches(target, actual)
            val save = restoreOn && (targetIntent != TargetIntent.FOLLOW_OUTPUT || restoreChanged) && target != null &&
                (saved?.enabled != true || CodecRules.needsSave(target, actual, saved.request, targetLhdc))
            val profile = when {
                restoreEdit == false && savedEnabled -> ProfileUpdate.DISABLE_RESTORE
                save -> ProfileUpdate.SAVE_TARGET
                else -> ProfileUpdate.NONE
            }
            return SubmissionIntent(apply, profile).takeIf { apply || profile != ProfileUpdate.NONE }
        }
    }
}
