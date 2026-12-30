// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import com.myuverr.codecobo.core.SubmissionIntent.ProfileUpdate.DISABLE_RESTORE
import com.myuverr.codecobo.core.SubmissionIntent.ProfileUpdate.SAVE_TARGET
import com.myuverr.codecobo.core.SubmissionIntent.TargetIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SubmissionIntentTest {
    private val saved = DeviceProfile("AA:BB:CC:DD:EE:FF", "Device", "AAC", aac48Request, true, 1)

    @Test
    fun differencesWithoutEditsDoNotAuthorizeApplyingOrSaving() {
        assertNull(choose(aac48Request, aac44State, saved, audioEdit = false, restoreEdit = null))
        assertNull(choose(
            aac48Request.copy(sampleRate = 1), aac44State, saved, audioEdit = false, restoreEdit = null,
        ))
    }

    @Test
    fun appliesWithRestoreOffAndStoresOnlyChangedTargetsWithRestoreOn() {
        assertNull(choose(aac48Request, aac48State, null, audioEdit = true, restoreEdit = null))
        val apply = SubmissionIntent(true)
        assertEquals(apply, choose(aac48Request, aac44State, null, audioEdit = true, restoreEdit = null))
        assertEquals(apply, choose(aac48Request, aac44State, saved, audioEdit = true, restoreEdit = null))

        val older = saved.copy(request = aac48Request.copy(sampleRate = 1))
        assertEquals(SubmissionIntent(true, SAVE_TARGET),
            choose(aac48Request, aac44State, older, audioEdit = true, restoreEdit = null))
    }

    @Test
    fun disablingRestoreDoesNotReplaceTheSavedTargetEvenWhenApplying() {
        assertEquals(SubmissionIntent(false, DISABLE_RESTORE),
            choose(null, null, saved, audioEdit = false, restoreEdit = false))
        assertEquals(SubmissionIntent(true, DISABLE_RESTORE),
            choose(aac48Request, aac44State, saved, audioEdit = true, restoreEdit = false))
    }

    @Test
    fun enablingRestoreSavesEvenWhenTheConfigurationAlreadyMatches() {
        assertNull(choose(aac48Request, aac48State, saved, audioEdit = true, restoreEdit = null))
        for (profile in listOf(null, saved.copy(enabled = false))) {
            assertEquals(SubmissionIntent(false, SAVE_TARGET),
                choose(aac48Request, aac48State, profile, audioEdit = false, restoreEdit = true))
        }
    }

    @Test
    fun anExplicitSelectionCanSaveMoreSpecificRequirementsWithoutWritingAudio() {
        val generic = saved.copy(request = CodecRequest(CodecId.Legacy(1), 2))
        assertEquals(SubmissionIntent(false, SAVE_TARGET),
            choose(aac48Request, aac48State, generic, audioEdit = true, restoreEdit = null))
    }

    @Test
    fun implicitLdacQualityIsComparedToTheProfileOnlyWhenThereIsConsentToSave() {
        val target = CodecRequest(CodecId.Legacy(4), 2)
        val actual = CodecState(target.id, 2, 1, 2, CodecSpecific(one = LdacQuality.ADAPTIVE.code))
        val profile = saved.copy(request = target.copy(ldacPolicy = LdacQuality.QUALITY))

        assertNull(choose(target, actual, profile, audioEdit = false, restoreEdit = null))
        assertEquals(SubmissionIntent(false, SAVE_TARGET),
            choose(target, actual, profile, audioEdit = true, restoreEdit = null))
        assertNull(choose(target, actual, profile.copy(request = target.copy(ldacPolicy = LdacQuality.ADAPTIVE)),
            audioEdit = true, restoreEdit = null))
    }

    @Test
    fun missingTargetCannotAuthorizeSavingAudio() {
        assertNull(choose(null, aac48State, null, audioEdit = false, restoreEdit = true))
    }

    @Test
    fun unknownOutputDoesNotMakeAValidAudioEditAnUnchangedTarget() {
        assertEquals(SubmissionIntent(true, SAVE_TARGET),
            choose(aac48Request, null, null, audioEdit = true, restoreEdit = true))
        assertEquals(SubmissionIntent(true),
            choose(aac48Request, null, saved, audioEdit = true, restoreEdit = null))
    }

    @Test
    fun restoreOnlyWithUnknownOutputCanVerifyAndSaveButCannotWriteAudio() {
        assertEquals(SubmissionIntent(false, SAVE_TARGET),
            choose(aac48Request, null, null, audioEdit = false, restoreEdit = true))
        assertNull(choose(aac48Request, null, saved, audioEdit = false, restoreEdit = null))
    }

    // These targets are identified by their id, so no capability supplies an LHDC bitrate codec.
    private fun choose(
        target: CodecRequest?,
        actual: CodecState?,
        saved: DeviceProfile?,
        audioEdit: Boolean,
        restoreEdit: Boolean?,
    ) = SubmissionIntent.choose(target, actual, saved,
        if (audioEdit) TargetIntent.CHANGE_OUTPUT else TargetIntent.FOLLOW_OUTPUT, restoreEdit, targetLhdc = null)
}
