// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

/** The effects authorized by one submission, not the facts available when it runs. */
data class SubmissionIntent(
    val applies: Boolean,
    val profile: ProfileUpdate = ProfileUpdate.NONE,
    val scope: Scope = Scope.STANDARD,
) {
    // Audio-only is not authorization to associate or to use or update stored profile metadata.
    enum class Scope { STANDARD, AUDIO_ONLY }
    enum class ProfileUpdate { NONE, SAVE_TARGET, DISABLE_RESTORE }
    enum class TargetIntent { FOLLOW_OUTPUT, SAVE_SELECTED, CHANGE_OUTPUT }

    init {
        require(scope != Scope.AUDIO_ONLY || applies && profile == ProfileUpdate.NONE)
    }

    val audioOnly get() = scope == Scope.AUDIO_ONLY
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
