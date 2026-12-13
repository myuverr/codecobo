// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import android.bluetooth.BluetoothCodecConfig.SAMPLE_RATE_192000
import android.bluetooth.BluetoothCodecConfig.SAMPLE_RATE_48000
import androidx.lifecycle.SavedStateHandle
import com.myuverr.codecobo.controller.ScreenState
import com.myuverr.codecobo.controller.SubmissionFeedback
import com.myuverr.codecobo.core.CodecCapability
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecSpecific
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.DeviceProfile
import com.myuverr.codecobo.core.LdacQuality
import com.myuverr.codecobo.core.LhdcCodec
import com.myuverr.codecobo.core.LhdcProbe
import com.myuverr.codecobo.core.LhdcProbeEntry
import com.myuverr.codecobo.core.LhdcProbeReport
import com.myuverr.codecobo.core.LhdcProbeStatus
import com.myuverr.codecobo.core.LhdcQuality
import com.myuverr.codecobo.core.LhdcReportRevision
import com.myuverr.codecobo.core.SubmissionIntent
import com.myuverr.codecobo.core.SubmissionIntent.ProfileUpdate.DISABLE_RESTORE
import com.myuverr.codecobo.core.SubmissionIntent.ProfileUpdate.SAVE_TARGET
import com.myuverr.codecobo.core.aac44State
import com.myuverr.codecobo.core.aac48Request
import com.myuverr.codecobo.core.aacCapabilities
import com.myuverr.codecobo.platform.BluetoothRepository.DeviceInfo
import com.myuverr.codecobo.platform.BluetoothRepository.Snapshot
import com.myuverr.codecobo.platform.ProfileFacts
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeViewModelTest {
    private val first = "A1:B2:C3:D4:E5:F6"
    private val second = "A1:B2:C3:D4:E5:F7"
    private val noProfiles = ProfileFacts(emptyList(), paused = false)
    private val enabled = DeviceProfile(first, "Headphones", "AAC", aac48Request, true, 1)
    private val profiles = ProfileFacts(listOf(enabled), paused = false)
    private val actual = Snapshot(aac44State, aacCapabilities)
    private val limited = Snapshot(aac44State, listOf(CodecCapability(CodecId.Legacy(1), 1, 1, 2)))

    @Test
    fun probeKeepsTheLastHomeOutputAndDraftAcrossControllerRecreationUntilReadback() {
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(), true, noProfiles)
        viewModel.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        viewModel.setRestore(true)

        val temporary = Snapshot(aac44State.copy(sampleRate = 8), limited.capabilities)
        val probing = screen(snapshot = temporary).copy(busy = true, probeInProgress = true)
        viewModel.updateSources(probing, true, noProfiles)
        assertEquals(aac44State, viewModel.state.actual)
        assertNull(viewModel.submission())
        assertTrue(viewModel.state.restorePending)

        viewModel.attachController()
        viewModel.updateSources(probing.copy(devices = emptyList(), snapshot = null), false, noProfiles)
        assertEquals(aac44State, viewModel.state.actual)
        assertTrue(viewModel.state.busy)

        viewModel.updateSources(screen(), true, noProfiles)
        assertEquals(HomeSubmission.Submit(aac48Request, SubmissionIntent(true, SAVE_TARGET)), viewModel.submission())
    }

    @Test
    fun connectedDeviceSelectionDoesNotWaitForProfileFacts() {
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(connected = listOf(first, second)), true, null)

        assertTrue(viewModel.state.hasConnectedDevices)
        assertTrue(viewModel.selectDevice(second))
        val selected = screen(address = second, connected = listOf(first, second))
        viewModel.updateSources(selected, true, null)
        assertFalse(viewModel.state.canShowEditor)
        assertNull(viewModel.submission())

        viewModel.updateSources(selected, true, noProfiles)
        assertTrue(viewModel.state.canShowEditor)
        viewModel.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        assertEquals(HomeSubmission.Submit(aac48Request, SubmissionIntent(true)), viewModel.submission())
    }

    @Test
    fun connectedDeviceCanOpenTheEditorWithoutASavedTarget() {
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(connected = listOf(first, second)), true, profiles)

        assertEquals(EditSavedResult.OpenHome(deviceToSelect = second), viewModel.editSaved(second))
        viewModel.updateSources(screen(address = second, connected = listOf(first, second)), true, profiles)
        assertTrue(viewModel.state.canShowEditor)
        assertEquals(aac44State.sampleRate, viewModel.state.parameters.sampleRate.selected)
        assertNull(viewModel.submission())
    }

    @Test
    fun restoredEditsWaitForDevicesAndProfilesAndUseCurrentCapabilities() {
        val handle = SavedStateHandle()
        val original = HomeViewModel(handle)
        original.updateSources(screen(), true, profiles)
        original.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        original.setRestore(false)

        val restored = HomeViewModel(handle.restored())
        restored.updateSources(screen(address = null), false, null)
        assertNull(restored.submission())
        restored.updateSources(screen(snapshot = limited), true, null)
        assertFalse(restored.state.canSubmit)
        restored.updateSources(screen(snapshot = limited), true, profiles)
        assertNull(restored.state.parameters.sampleRate.selected)
        assertEquals(aac48Request.sampleRate, restored.state.editor.sampleRate)
        assertNull(restored.state.request)
        assertFalse(restored.state.restoreEnabled)
        assertTrue(restored.state.restorePending)

        restored.updateSources(screen(), true, profiles)
        assertEquals(HomeSubmission.Submit(aac48Request, SubmissionIntent(true, DISABLE_RESTORE)), restored.submission())
        assertNull(restored.state.currentSubmission)
    }

    @Test
    fun unsupportedExplicitRateCannotAuthorizeSavingTheLiveRate() {
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(), true, profiles)
        viewModel.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        viewModel.updateSources(screen(snapshot = limited), true, profiles)

        assertNull(viewModel.state.request)
        assertTrue(viewModel.state.targetUnavailable)
        assertFalse(viewModel.state.canSubmit)
        assertNull(viewModel.submission())

        viewModel.select(ParameterValues::sampleRate, aac44State.sampleRate)
        val corrected = aac48Request.copy(sampleRate = aac44State.sampleRate)
        assertEquals(HomeSubmission.Submit(corrected, SubmissionIntent(false, SAVE_TARGET)), viewModel.submission())
    }

    @Test
    fun authoritativeDeviceChangeDiscardsDraftInsteadOfReapplyingItToAnotherDevice() {
        val handle = SavedStateHandle()
        val original = HomeViewModel(handle)
        original.updateSources(screen(), true, noProfiles)
        original.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        original.setRestore(true)

        val restored = HomeViewModel(handle.restored())
        restored.updateSources(screen(second), true, noProfiles)
        assertEquals(aac44State.sampleRate, restored.state.parameters.sampleRate.selected)
        assertFalse(restored.state.restoreEnabled)
        restored.updateSources(screen(), true, noProfiles)
        assertEquals(aac44State.sampleRate, restored.state.parameters.sampleRate.selected)
    }

    @Test
    fun libraryTargetWaitsForCapabilitiesAndKeepsTheExactSavedRequestUntilValid() {
        val handle = SavedStateHandle()
        val original = HomeViewModel(handle)
        original.updateSources(screen(snapshot = null), true, profiles)
        assertEquals(EditSavedResult.OpenHome(deviceToSelect = null), original.editSaved(first))

        val restored = HomeViewModel(handle.restored())
        restored.updateSources(screen(address = null), false, profiles)
        restored.updateSources(screen(snapshot = limited), true, noProfiles)
        assertTrue(restored.state.savedDraftUnavailable)
        assertNull(restored.submission())
        restored.updateSources(screen(), true, noProfiles)
        assertFalse(restored.state.savedDraftUnavailable)
        assertEquals(aac48Request, (restored.submission() as HomeSubmission.Submit).request)
    }

    @Test
    fun editingASavedProfileForAnotherDeviceOnlyEnablesSubmitAfterThatDeviceIsRead() {
        val viewModel = HomeViewModel(SavedStateHandle())
        val otherProfile = DeviceProfile(second, "Other headphones", "AAC", aac48Request, false, 2)
        val facts = ProfileFacts(listOf(otherProfile), paused = false)
        viewModel.updateSources(screen(connected = listOf(first, second)), true, facts)

        assertEquals(EditSavedResult.OpenHome(deviceToSelect = second), viewModel.editSaved(second))
        assertTrue(viewModel.state.changingDevice)
        assertNull(viewModel.submission())

        viewModel.updateSources(screen(second, connected = listOf(first, second)), true, facts)
        assertFalse(viewModel.state.changingDevice)
        assertEquals(aac48Request, (viewModel.submission() as HomeSubmission.Submit).request)
    }

    @Test
    fun replacingTheActivityControllerKeepsEditsButUsesTheNewRevisionAndNoOldFeedback() {
        val viewModel = HomeViewModel(SavedStateHandle())
        val receipt = SubmissionFeedback(1, first, aac48Request, SubmissionIntent(true), SubmissionFeedback.Status.APPLIED)
        viewModel.updateSources(screen(revision = 4, feedback = receipt), true, profiles)
        viewModel.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        assertEquals(receipt, viewModel.state.currentSubmission)

        viewModel.attachController()
        viewModel.updateSources(screen(snapshot = null, revision = 0), false, profiles)
        viewModel.updateSources(screen(revision = 0), true, profiles)
        assertEquals(aac48Request.sampleRate, viewModel.state.parameters.sampleRate.selected)
        assertNull(viewModel.state.currentSubmission)
        viewModel.updateSources(screen(revision = 1), true, profiles)
        assertEquals(aac44State.sampleRate, viewModel.state.parameters.sampleRate.selected)
    }

    @Test
    fun interruptedSubmissionIsNotRestoredAsAnUnsubmittedDraft() {
        val handle = SavedStateHandle()
        val original = HomeViewModel(handle)
        original.updateSources(screen(), true, noProfiles)
        original.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        original.setRestore(true)
        val running = SubmissionFeedback(1, first, aac48Request, SubmissionIntent(true, SAVE_TARGET), SubmissionFeedback.Status.RUNNING)
        original.updateSources(screen(feedback = running), true, noProfiles)
        assertTrue(original.state.submitting)
        assertNull(original.submission())

        val restored = HomeViewModel(handle.restored())
        restored.updateSources(screen(), true, noProfiles)
        assertEquals(aac44State.sampleRate, restored.state.parameters.sampleRate.selected)
        assertFalse(restored.state.restoreEnabled)
        assertNull(restored.state.currentSubmission)
    }

    @Test
    fun sameVersionDraftKeepsAnUnknownExtendedIdAfterRecreation() {
        val id = CodecId.Extended(0x7A_1234_5678L)
        val snapshot = Snapshot(aac44State, aacCapabilities + CodecCapability(id, 2, 1, 2))
        val handle = SavedStateHandle()
        val original = HomeViewModel(handle)
        original.updateSources(screen(snapshot = snapshot), true, noProfiles)
        original.selectCodec(id)

        val restored = HomeViewModel(handle.restored())
        restored.updateSources(screen(snapshot = snapshot), true, noProfiles)
        assertEquals(CodecRequest(id, 2, 1, 2), (restored.submission() as HomeSubmission.Submit).request)
    }

    @Test
    fun disablingRestoreDoesNotApplyOrSaveAudioWhenTheLiveOutputDrifts() {
        val id = CodecId.Legacy(4)
        val stored = CodecRequest(id, 2, 1, 2, ldacPolicy = LdacQuality.QUALITY)
        val rows = listOf(CodecCapability(id, 2 or 8, 1, 2))
        val live = CodecState(id, 2, 1, 2, CodecSpecific(one = 1003))
        val saved = DeviceProfile(first, "Headphones", "LDAC", stored, true, 1)
        val facts = ProfileFacts(listOf(saved), false)
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(snapshot = Snapshot(live, rows)), true, facts)
        viewModel.setRestore(false)
        viewModel.updateSources(screen(snapshot = Snapshot(live.copy(sampleRate = 8), rows)), true, facts)

        assertEquals(HomeSubmission.DisableRestore(first), viewModel.submission())
    }

    @Test
    fun reenablingRestoreFromHomeSavesTheCurrentTargetInsteadOfTheOldProfile() {
        val id = CodecId.Legacy(4)
        val stored = CodecRequest(id, 2, 1, 2, ldacPolicy = LdacQuality.QUALITY)
        val rows = listOf(CodecCapability(id, 2 or 8, 1, 2))
        val live = CodecState(id, 8, 1, 2, CodecSpecific(one = 1003))
        val saved = DeviceProfile(first, "Headphones", "LDAC", stored, false, 1)
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(snapshot = Snapshot(live, rows)), true, ProfileFacts(listOf(saved), false))
        viewModel.setRestore(true)

        assertEquals(HomeSubmission.Submit(CodecRequest(id, 8, 1, 2, ldacPolicy = LdacQuality.ADAPTIVE),
            SubmissionIntent(false, SAVE_TARGET)),
            viewModel.submission())
    }

    @Test
    fun uneditedTargetFollowsSystemOutputAndDoesNotSubmitAnOutdatedConfiguration() {
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(), true, noProfiles)
        val drifted = Snapshot(aac44State.copy(sampleRate = aac48Request.sampleRate), aacCapabilities)
        viewModel.updateSources(screen(snapshot = drifted), true, noProfiles)

        assertEquals(aac48Request, viewModel.state.request)
        assertNull(viewModel.submission())
    }

    @Test
    fun systemDriftDoesNotOfferToSaveButChoosingTheSameLiveValueDoes() {
        val viewModel = HomeViewModel(SavedStateHandle())
        val matched = Snapshot(aac44State.copy(sampleRate = aac48Request.sampleRate), aacCapabilities)
        viewModel.updateSources(screen(snapshot = matched), true, profiles)
        viewModel.updateSources(screen(), true, profiles)

        assertEquals(aac44State.sampleRate, viewModel.state.request?.sampleRate)
        assertNull(viewModel.state.submission)
        assertFalse(viewModel.state.canSubmit)
        assertNull(viewModel.submission())

        viewModel.select(ParameterValues::sampleRate, aac44State.sampleRate)
        val request = aac48Request.copy(sampleRate = aac44State.sampleRate)
        assertTrue(viewModel.state.canSubmit)
        assertEquals(HomeSubmission.Submit(request, SubmissionIntent(false, SAVE_TARGET)), viewModel.submission())
    }

    @Test
    fun enablingRestoreWithoutAProfileSavesTheLatestObservedConfiguration() {
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(), true, noProfiles)
        viewModel.setRestore(true)
        val latest = Snapshot(aac44State.copy(sampleRate = aac48Request.sampleRate), aacCapabilities)
        viewModel.updateSources(screen(snapshot = latest), true, noProfiles)

        assertEquals(HomeSubmission.Submit(aac48Request, SubmissionIntent(false, SAVE_TARGET)), viewModel.submission())
    }

    @Test
    fun knownLdacSelectionFollowsReadbackWithoutCreatingAudioIntent() {
        val id = CodecId.Legacy(4)
        val live = CodecState(id, 2, 1, 2, CodecSpecific(one = 1001))
        val rows = listOf(CodecCapability(id, 2 or 8, 1 or 2, 1 or 2))
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(snapshot = Snapshot(live, rows)), true, noProfiles)

        val parameters = viewModel.state.parameters
        assertEquals(2, parameters.sampleRate.selected)
        assertEquals(1, parameters.bitsPerSample.selected)
        assertEquals(2, parameters.channelMode.selected)
        assertEquals(LdacQuality.BALANCED, viewModel.state.parameters.ldacPolicy.selected)
        assertEquals(LdacQuality.BALANCED, viewModel.state.parameters.ldacPolicy.observed)
        assertEquals(1, parameters.bitsPerSample.observed)
        assertFalse(viewModel.state.canSubmit)

        viewModel.select(ParameterValues::bitsPerSample, 2)
        assertEquals(2, viewModel.state.parameters.bitsPerSample.selected)
        assertEquals(1, viewModel.state.parameters.bitsPerSample.observed)
        assertEquals(LdacQuality.BALANCED, viewModel.state.parameters.ldacPolicy.selected)
        assertEquals(CodecRequest(id, 2, 2, 2, ldacPolicy = LdacQuality.BALANCED), viewModel.state.request)

        val unknown = live.copy(specific = CodecSpecific())
        viewModel.updateSources(screen(snapshot = Snapshot(unknown, rows)), true, noProfiles)
        assertNull(viewModel.state.parameters.ldacPolicy.selected)
    }

    @Test
    fun lhdcSelectionFollowsReadbackOnConnectAndAfterDraftReset() {
        val id = CodecId.Extended(0x4C35053AFF)
        val live = CodecState(id, 2, 1, 2, CodecSpecific(one = 0x4000))
        val rows = listOf(CodecCapability(id, 2 or 8, 1, 2))
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(snapshot = Snapshot(live, rows)), true, noProfiles)

        assertEquals(0, viewModel.state.parameters.lhdcLevel.selected)
        assertEquals(0, viewModel.state.parameters.lhdcLevel.observed)
        assertEquals(LhdcQuality(LhdcCodec.V5, 0), viewModel.state.request?.lhdcQuality)
        assertNull(viewModel.submission())

        viewModel.select(ParameterValues::lhdcLevel, 9)
        assertEquals(9, viewModel.state.parameters.lhdcLevel.selected)
        assertEquals(0, viewModel.state.parameters.lhdcLevel.observed)
        assertEquals(LhdcQuality(LhdcCodec.V5, 9), viewModel.state.request?.lhdcQuality)

        val submission = viewModel.submission() as HomeSubmission.Submit
        val receipt = SubmissionFeedback(1, first, submission.request, submission.intent, SubmissionFeedback.Status.APPLIED)
        val applied = live.copy(specific = CodecSpecific(one = 0x4009))
        viewModel.updateSources(screen(snapshot = Snapshot(applied, rows), revision = 2, feedback = receipt), true, noProfiles)

        assertTrue(viewModel.state.completedTargetMatches)
        assertEquals(9, viewModel.state.parameters.lhdcLevel.selected)
        assertEquals(9, viewModel.state.parameters.lhdcLevel.observed)
        assertNull(viewModel.state.editor.lhdcLevel)
        assertEquals(LhdcQuality(LhdcCodec.V5, 9), viewModel.state.request?.lhdcQuality)
        assertNull(viewModel.submission())
    }

    @Test
    fun lhdcSelectionDoesNotInventABitrateForAnUnknownObservationOrAnotherCodec() {
        val id = CodecId.Legacy(19)
        val other = CodecId.Legacy(18)
        val live = CodecState(id, 2, 1, 2, systemName = "LHDC V5")
        val rows = listOf(
            CodecCapability(id, 2, 1, 2, systemName = "LHDC V5"),
            CodecCapability(other, 2, 1, 2, systemName = "LHDC"),
        )
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(snapshot = Snapshot(live, rows)), true, noProfiles)
        assertNull(viewModel.state.parameters.lhdcLevel.selected)
        assertNull(viewModel.state.request?.lhdcQuality)

        val observed = live.copy(specific = CodecSpecific(one = 0x8006))
        viewModel.updateSources(screen(snapshot = Snapshot(observed, rows)), true, noProfiles)
        viewModel.selectCodec(other)
        assertTrue(viewModel.state.parameters.lhdcLevel.options.isEmpty())
        assertNull(viewModel.state.parameters.lhdcLevel.selected)
        assertEquals(id, viewModel.state.observedCodecId)
        assertNull(viewModel.state.parameters.sampleRate.observed)
        assertEquals(CodecRequest(other, 2, 1, 2), viewModel.state.request)
    }

    @Test
    fun switchingFromAacSelectsTheFirstAvailableLdacOrLhdcValueWithoutEditingIt() {
        val ldac = CodecId.Legacy(4)
        val v5 = CodecId.Extended(0x4C35053AFF)
        val rows = aacCapabilities + listOf(CodecCapability(ldac, 2, 1, 2), CodecCapability(v5, 2, 1, 2))
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(snapshot = Snapshot(aac44State, rows)), true, noProfiles)

        val editor = viewModel.state.editor
        viewModel.selectCodec(ldac)
        assertEquals(editor.copy(codecId = ldac), viewModel.state.editor)
        assertEquals(LdacQuality.QUALITY, viewModel.state.parameters.ldacPolicy.selected)
        assertEquals(HomeSubmission.Submit(CodecRequest(ldac, 2, 1, 2, ldacPolicy = LdacQuality.QUALITY),
            SubmissionIntent(true)), viewModel.submission())

        viewModel.selectCodec(v5)
        assertEquals(editor.copy(codecId = v5), viewModel.state.editor)
        assertEquals(0, viewModel.state.parameters.lhdcLevel.selected)
        assertEquals(HomeSubmission.Submit(CodecRequest(v5, 2, 1, 2, lhdcQuality = LhdcQuality(LhdcCodec.V5, 0)),
            SubmissionIntent(true)), viewModel.submission())
    }

    @Test
    fun anLhdcLevelDraftSurvivesCodecsThatCannotCarryIt() {
        val v34 = CodecId.Extended(0x4C33053AFF)
        val v5 = CodecId.Extended(0x4C35053AFF)
        val rows = aacCapabilities + listOf(CodecCapability(v34, 2, 1, 2), CodecCapability(v5, 2, 1, 2))
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(
            screen(snapshot = Snapshot(CodecState(v5, 2, 1, 2, CodecSpecific(one = 0x8009)), rows)),
            true, noProfiles,
        )

        viewModel.select(ParameterValues::lhdcLevel, 6)
        viewModel.selectCodec(v34)
        assertEquals(6, viewModel.state.parameters.lhdcLevel.selected)
        assertEquals(LhdcQuality(LhdcCodec.V34, 6), viewModel.state.request?.lhdcQuality)

        viewModel.selectCodec(aac48Request.id)
        assertEquals(aac48Request, viewModel.state.request)
        assertEquals(6, viewModel.state.editor.lhdcLevel)

        viewModel.selectCodec(v5)
        assertEquals(6, viewModel.state.parameters.lhdcLevel.selected)
        assertEquals(9, viewModel.state.parameters.lhdcLevel.observed)
        assertEquals(
            HomeSubmission.Submit(
                CodecRequest(v5, 2, 1, 2, lhdcQuality = LhdcQuality(LhdcCodec.V5, 6)), SubmissionIntent(true),
                explicitLhdcEdit = true,
            ),
            viewModel.submission(),
        )
    }

    @Test
    fun actualCodecChangesDoNotTurnAProprietaryEditIntoASaveForTheNewCodec() {
        val id = CodecId.Extended(0x4C35053AFF)
        val live = CodecState(id, 2, 1, 2, CodecSpecific(one = 0x4009))
        val rows = aacCapabilities + CodecCapability(id, 2, 1, 2)
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(snapshot = Snapshot(live, rows)), true, profiles)
        viewModel.select(ParameterValues::lhdcLevel, 6)

        viewModel.updateSources(screen(snapshot = Snapshot(aac44State, rows)), true, profiles)
        assertEquals(aac48Request.copy(sampleRate = 1), viewModel.state.request)
        assertNull(viewModel.submission())
        assertEquals(6, viewModel.state.editor.lhdcLevel)

        viewModel.updateSources(screen(snapshot = Snapshot(live, rows)), true, profiles)
        assertEquals(LhdcQuality(LhdcCodec.V5, 6), viewModel.state.request?.lhdcQuality)
        assertTrue(viewModel.state.canSubmit)
    }

    @Test
    fun switchingLhdcVersionsInheritsTheLevelNumberAndRebuildsTheRequestForTheTarget() {
        val v34 = CodecId.Extended(0x4C33053AFF)
        val v5 = CodecId.Extended(0x4C35053AFF)
        val live = CodecState(v34, 2, 1, 2, CodecSpecific(one = 0x8005))
        val rows = listOf(CodecCapability(v34, 2, 1, 2), CodecCapability(v5, 2, 1, 2))
        val quality = LhdcQuality(LhdcCodec.V5, 5)
        val saved = DeviceProfile(first, "Headphones", "LHDC V5",
            CodecRequest(v5, 2, 1, 2, lhdcQuality = quality.copy(tag = 0x4000)), true, 1)
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(snapshot = Snapshot(live, rows)), true, ProfileFacts(listOf(saved), false))

        viewModel.selectCodec(v5)

        assertEquals(5, viewModel.state.parameters.lhdcLevel.selected)
        assertEquals(quality, viewModel.state.request?.lhdcQuality)
        assertEquals(SubmissionIntent(true), viewModel.state.submission)
        assertNull(viewModel.state.editor.lhdcLevel)
        assertNull(viewModel.state.parameters.lhdcLevel.observed)

        viewModel.updateSources(screen(snapshot = Snapshot(
            live.copy(id = v5, specific = CodecSpecific(one = 0x4008)), rows,
        ), revision = 2), true, noProfiles)
        viewModel.selectCodec(v34)
        assertEquals(0, viewModel.state.parameters.lhdcLevel.selected)
        assertEquals(LhdcQuality(LhdcCodec.V34, 0), viewModel.state.request?.lhdcQuality)
        assertNull(viewModel.state.editor.lhdcLevel)
    }

    @Test
    fun unavailableLhdcLevelIsRetainedAndCanBeCorrectedOnTheOtherVersion() {
        val v34 = CodecId.Extended(0x4C33053AFF)
        val v5 = CodecId.Extended(0x4C35053AFF)
        val live = CodecState(v5, 2, 1, 2, CodecSpecific(one = 0x4006))
        val rows = listOf(CodecCapability(v34, 2, 1, 2), CodecCapability(v5, 2, 1, 2))
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(snapshot = Snapshot(live, rows)), true, noProfiles)

        viewModel.select(ParameterValues::lhdcLevel, 8)
        viewModel.selectCodec(v34)
        assertNull(viewModel.state.parameters.lhdcLevel.selected)
        assertEquals(8, viewModel.state.editor.lhdcLevel)
        assertNull(viewModel.state.request)
        assertNull(viewModel.submission())

        viewModel.selectCodec(v5)
        assertEquals(8, viewModel.state.parameters.lhdcLevel.selected)
        viewModel.selectCodec(v34)
        viewModel.select(ParameterValues::lhdcLevel, 7)
        assertEquals(LhdcQuality(LhdcCodec.V34, 7), viewModel.state.request?.lhdcQuality)
        assertTrue(viewModel.state.canSubmit)
    }

    @Test
    fun retained192KhzDraftIsNotAnUnprobedV34CandidateUntilTheDeviceSupportsIt() {
        val v34 = CodecId.Extended(0x4C33053AFF)
        val v5 = CodecId.Extended(0x4C35053AFF)
        val live = CodecState(v5, SAMPLE_RATE_48000, 1, 2, CodecSpecific(one = 0x4006))
        val oldV34 = CodecCapability(v34, SAMPLE_RATE_48000, 1, 2)
        val v5Capability = oldV34.copy(id = v5, sampleRateMask = SAMPLE_RATE_48000 or SAMPLE_RATE_192000)
        val rows = listOf(oldV34, v5Capability)
        val report = LhdcProbeReport(LhdcReportRevision(first, 1), needsRetest = false,
            entries = LhdcProbe.plan(rows).map {
                val status = if (it.level == 6) LhdcProbeStatus.CONFIRMED else LhdcProbeStatus.NOT_ACHIEVED
                LhdcProbeEntry(it, status, covered = true)
            })
        val screen = screen(snapshot = Snapshot(live, rows)).copy(probeReport = report)
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen, true, noProfiles)

        viewModel.select(ParameterValues::sampleRate, SAMPLE_RATE_192000)
        assertEquals(LhdcFilterStatus.FILTERED, viewModel.state.parameters.lhdcFilterStatus)
        viewModel.selectCodec(v34)

        val unavailable = viewModel.state.parameters
        assertEquals(SAMPLE_RATE_192000, unavailable.sampleRate.target)
        assertNull(unavailable.sampleRate.selected)
        assertTrue(unavailable.sampleRate.unavailable)
        assertEquals(LhdcFilterStatus.FILTERED, unavailable.lhdcFilterStatus)
        assertEquals(LhdcCodec.V34.levels, unavailable.lhdcLevel.options)
        assertNull(viewModel.submission())

        viewModel.select(ParameterValues::sampleRate, SAMPLE_RATE_48000)
        val corrected = viewModel.state.parameters
        assertEquals(LhdcFilterStatus.FILTERED, corrected.lhdcFilterStatus)
        assertEquals(listOf(6), corrected.lhdcLevel.options)
        assertEquals(report.revision, (viewModel.submission() as HomeSubmission.Submit).probeSource)

        val newV34 = oldV34.copy(sampleRateMask = SAMPLE_RATE_48000 or SAMPLE_RATE_192000)
        viewModel.updateSources(screen.copy(snapshot = Snapshot(live, listOf(newV34, v5Capability))), true, noProfiles)
        viewModel.select(ParameterValues::sampleRate, SAMPLE_RATE_192000)

        assertEquals(report, viewModel.state.probeReport)
        assertEquals(LhdcFilterStatus.UNFILTERED, viewModel.state.parameters.lhdcFilterStatus)
        assertEquals(LhdcCodec.V34.levels, viewModel.state.parameters.lhdcLevel.options)
        val submission = viewModel.submission() as HomeSubmission.Submit
        assertEquals(SAMPLE_RATE_192000, submission.request.sampleRate)
        assertNull(submission.probeSource)
    }

    @Test
    fun aSingleBitDepthChoiceCanCorrectAnUnavailableDraft() {
        val v34 = CodecId.Extended(0x4C33053AFF)
        val v5 = CodecId.Extended(0x4C35053AFF)
        val live = CodecState(v5, 2, 1, 2)
        val rows = listOf(CodecCapability(v34, 2, 1, 2), CodecCapability(v5, 2, 1 or 2, 2))
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(snapshot = Snapshot(live, rows)), true, noProfiles)

        viewModel.select(ParameterValues::bitsPerSample, 2)
        viewModel.selectCodec(v34)
        assertEquals(listOf(1), viewModel.state.parameters.bitsPerSample.options)
        assertNull(viewModel.state.parameters.bitsPerSample.selected)
        assertNull(viewModel.state.request)
        assertTrue(viewModel.state.parameters.bitsPerSample.unavailable)

        viewModel.select(ParameterValues::bitsPerSample, 1)
        assertEquals(CodecRequest(v34, 2, 1, 2, lhdcQuality = LhdcQuality(LhdcCodec.V34, 0)), viewModel.state.request)
        assertFalse(viewModel.state.parameters.bitsPerSample.unavailable)
    }

    @Test
    fun lastReportedValuesCanSeedSelectionsButAreNotMarkedAsCurrentOutput() {
        val id = CodecId.Extended(0x4C35053AFF)
        val lastReported = CodecState(id, 2, 1, 2, CodecSpecific(one = 0x8006))
        val rows = listOf(CodecCapability(id, 2, 1, 2))
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(snapshot = Snapshot(lastReported, rows, lastKnown = true)), true, noProfiles)

        assertEquals(2, viewModel.state.parameters.sampleRate.selected)
        assertEquals(6, viewModel.state.parameters.lhdcLevel.selected)
        assertNull(viewModel.state.parameters.lhdcLevel.observed)
        assertNull(viewModel.state.observedCodecId)
        assertNull(viewModel.state.parameters.sampleRate.observed)
        assertEquals(LhdcQuality(LhdcCodec.V5, 6), viewModel.state.request?.lhdcQuality)
        assertNull(viewModel.submission())
    }

    @Test
    fun capturedQualityKeepsTheSaveReceiptOnlyWhileActualStillMatches() {
        val id = CodecId.Legacy(4)
        val request = CodecRequest(id, 2, 1, 2)
        val receipt = SubmissionFeedback(1, first, request, SubmissionIntent(false, SAVE_TARGET), SubmissionFeedback.Status.SAVED)
        val snapshot = Snapshot(CodecState(id, 2, 1, 2, CodecSpecific(one = 1002)),
            listOf(CodecCapability(id, 2, 1, 2)))
        val saved = DeviceProfile(first, "Headphones", "", request.copy(ldacPolicy = LdacQuality.CONNECTION), true, 1)
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(snapshot = snapshot, feedback = receipt), true, ProfileFacts(listOf(saved), false))

        assertEquals(receipt, viewModel.state.currentSubmission)
        assertTrue(viewModel.state.completedTargetMatches)
        assertNull(viewModel.submission())

        val drifted = Snapshot(snapshot.actual.copy(specific = CodecSpecific(one = 1003)), snapshot.capabilities)
        viewModel.updateSources(screen(snapshot = drifted, feedback = receipt), true, ProfileFacts(listOf(saved), false))

        assertFalse(viewModel.state.savedTargetMatches)
        assertFalse(viewModel.state.completedTargetMatches)
        assertFalse(viewModel.state.showCompletedPackage)
        assertEquals(LdacQuality.ADAPTIVE, viewModel.state.request?.ldacPolicy)
        assertNull(viewModel.submission())
    }

    private fun <T : Any> HomeViewModel.select(field: (ParameterValues) -> ParameterValue<T>, value: T) =
        selectParameter(parameterEdit(field, value))

    private fun SavedStateHandle.restored(): SavedStateHandle = SavedStateHandle(keys().associateWith { key ->
        val bytes = ByteArrayOutputStream()
        ObjectOutputStream(bytes).use { it.writeObject(get<Any>(key)) }
        ObjectInputStream(ByteArrayInputStream(bytes.toByteArray())).use { it.readObject() }
    })

    private fun screen(
        address: String? = first,
        snapshot: Snapshot? = actual,
        revision: Long = 1,
        feedback: SubmissionFeedback? = null,
        connected: List<String> = listOfNotNull(address),
    ): ScreenState {
        val submitting = feedback?.status == SubmissionFeedback.Status.RUNNING
        return ScreenState(
            connected.map { DeviceInfo(it, "Headphones", it == address) }, address,
            snapshot.takeIf { address != null }, submitting, true, ScreenState.AccessMode.SYSTEM,
            false, 0, ScreenState.OperationFailure.NONE, "", revision, submitting, feedback,
        )
    }
}
