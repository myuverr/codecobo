// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import android.bluetooth.BluetoothCodecConfig.SAMPLE_RATE_192000
import android.bluetooth.BluetoothCodecConfig.SAMPLE_RATE_48000
import androidx.lifecycle.SavedStateHandle
import com.myuverr.codecobo.R
import com.myuverr.codecobo.controller.DeviceListStatus
import com.myuverr.codecobo.controller.HomeAssociation
import com.myuverr.codecobo.controller.ScreenState
import com.myuverr.codecobo.controller.SubmissionFeedback
import com.myuverr.codecobo.core.ApplyEngine
import com.myuverr.codecobo.core.CodecCapability
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecSpecific
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.DeviceProfile
import com.myuverr.codecobo.core.FakeDevice
import com.myuverr.codecobo.core.LdacQuality
import com.myuverr.codecobo.core.LhdcCodec
import com.myuverr.codecobo.core.LhdcProbe
import com.myuverr.codecobo.core.LhdcProbeEntry
import com.myuverr.codecobo.core.LhdcProbeReport
import com.myuverr.codecobo.core.LhdcProbeStatus
import com.myuverr.codecobo.core.LhdcQuality
import com.myuverr.codecobo.core.LhdcReportRevision
import com.myuverr.codecobo.core.ManualSubmission
import com.myuverr.codecobo.core.SubmissionIntent
import com.myuverr.codecobo.core.SubmissionIntent.ProfileUpdate.DISABLE_RESTORE
import com.myuverr.codecobo.core.SubmissionIntent.ProfileUpdate.SAVE_TARGET
import com.myuverr.codecobo.core.aac44State
import com.myuverr.codecobo.core.aac48Request
import com.myuverr.codecobo.core.aac48State
import com.myuverr.codecobo.core.aacCapabilities
import com.myuverr.codecobo.platform.BluetoothRepository.DeviceInfo
import com.myuverr.codecobo.platform.BluetoothRepository.Snapshot
import com.myuverr.codecobo.platform.ProfileFacts
import com.myuverr.codecobo.platform.ProfileObservation
import com.myuverr.codecobo.platform.ProfileObservations
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
    fun restoredConsentAcceptsOnlyItsOwnRequestCodeAndIsConsumedOnce() {
        val handle = SavedStateHandle()
        val launched = HomeViewModel.LaunchedConsent(1001, first, "latest-decision-at-launch", affectsHome = true)
        HomeViewModel(handle).launchedConsent = launched

        val restoredHandle = handle.restored()
        val restored = HomeViewModel(restoredHandle)
        restored.attachController()
        assertNull(restored.takeConsent(1002))
        assertEquals(launched, restored.takeConsent(1001))
        assertNull(restored.takeConsent(1001))
        assertNull(HomeViewModel(restoredHandle.restored()).launchedConsent)
    }

    @Test
    fun probeKeepsTheLastHomeOutputAndDraftAcrossControllerRecreationUntilReadback() {
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(), true, noProfiles)
        viewModel.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        viewModel.setRestore(true)

        val temporary = Snapshot(aac44State.copy(sampleRate = 8), limited.capabilities)
        val probing = screen(snapshot = temporary).copy(busy = true, probeInProgress = true)
        viewModel.updateSources(probing, true, noProfiles)
        assertEquals(aac44State, viewModel.state.snapshot?.actual)
        assertNull(viewModel.submission())
        assertTrue(viewModel.state.restorePending)

        viewModel.attachController()
        viewModel.updateSources(probing.copy(devices = emptyList(), snapshot = null), false, noProfiles)
        assertEquals(aac44State, viewModel.state.snapshot?.actual)
        assertTrue(viewModel.state.busy)

        viewModel.updateSources(screen(), true, noProfiles)
        assertEquals(HomeSubmission.Submit(first, aac48Request, SubmissionIntent(true, SAVE_TARGET)), viewModel.submission())
    }

    @Test
    fun connectedDeviceSelectionDoesNotWaitForProfileFacts() {
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(address = null, connected = listOf(first, second)), ProfileObservation.Unread)

        assertTrue(viewModel.state.hasConnectedDevices)
        assertNull(viewModel.state.notices.device)
        assertFalse(viewModel.state.showsSubmit)
        assertTrue(viewModel.selectDevice(second))
        val selected = screen(address = second, connected = listOf(first, second))
        viewModel.updateSources(selected, true, null)
        assertEquals(second, viewModel.state.editor.deviceAddress)
        assertEquals(aac44State, viewModel.state.currentOutput)
    }

    @Test
    fun aListReadFailureOffersRetryWithoutDiscardingTheSelectedDeviceDraft() {
        val viewModel = HomeViewModel(SavedStateHandle())
        val observation = ProfileObservation.Ready(noProfiles)
        viewModel.updateSources(screen(), observation)
        viewModel.select(ParameterValues::sampleRate, aac48Request.sampleRate)

        val unavailable = screen(snapshot = null, connected = emptyList())
        viewModel.updateSources(unavailable.copy(deviceListStatus = DeviceListStatus.WAITING_FOR_BLUETOOTH), observation)
        assertTrue(viewModel.state.notices.device?.reading == true)

        viewModel.updateSources(unavailable.copy(deviceListStatus = DeviceListStatus.PROXY_TIMED_OUT), observation)
        assertEquals(HomeRecovery.BLUETOOTH_SETTINGS, viewModel.state.notices.device?.action)
        assertFalse(viewModel.state.notices.device?.reading == true)

        viewModel.updateSources(unavailable.copy(deviceListStatus = DeviceListStatus.FAILED), observation)
        assertEquals(HomeRecovery.RETRY_BLUETOOTH, viewModel.state.notices.device?.action)
        assertFalse(viewModel.state.notices.device?.reading == true)
        assertNull(viewModel.submission())

        viewModel.updateSources(screen(), observation)
        assertEquals(aac48Request, (viewModel.submission() as HomeSubmission.Submit).request)

        viewModel.updateSources(screen(address = null), observation)
        assertEquals(HomeRecovery.BLUETOOTH_SETTINGS, viewModel.state.notices.device?.action)
        assertFalse(viewModel.state.showsSubmit)
    }

    @Test
    fun theShownAudioOnlyActionCannotTurnIntoASaveWhenProfilesArrive() {
        val viewModel = HomeViewModel(SavedStateHandle())
        val associated = screen().copy(homeAssociation = HomeAssociation.ASSOCIATED)
        viewModel.updateSources(associated, ProfileObservation.Failed)
        viewModel.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        val shown = viewModel.state
        val apply = HomeSubmission.Submit(first, aac48Request, SubmissionIntent(true, scope = SubmissionIntent.Scope.AUDIO_ONLY))
        assertEquals(apply, shown.submitCommand)
        viewModel.updateSources(associated, ProfileObservation.Reading)
        assertEquals(apply, viewModel.state.submitCommand)

        val older = ProfileFacts(listOf(enabled.copy(request = aac48Request.copy(sampleRate = aac44State.sampleRate))), false)
        viewModel.updateSources(associated, ProfileObservation.Ready(older))
        assertEquals(HomeSubmission.Submit(first, aac48Request, SubmissionIntent(true, SAVE_TARGET)), viewModel.state.submitCommand)
        assertNull(viewModel.submission(shown))
        assertEquals(viewModel.state.submitCommand, viewModel.submission(viewModel.state))
    }

    @Test
    fun audioOnlyReceiptIsNotReportedAsSavedWhenAnExistingProfileMatches() {
        val home = HomeViewModel(SavedStateHandle())
        val associated = screen().copy(homeAssociation = HomeAssociation.ASSOCIATED)
        home.updateSources(associated, ProfileObservation.Failed)
        assertEquals(SubmitFace.APPLY_ONLY, home.state.submitPresentation.face)
        home.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        val running = home.acceptSubmission()
        home.updateSources(associated.copy(savePending = true, submissionFeedback = running), ProfileObservation.Ready(profiles))

        val applied = running.completed(verified = true, profileUpdated = false, notAchieved = false)
        home.updateSources(associated.copy(snapshot = Snapshot(aac48State, aacCapabilities), submissionFeedback = applied),
            ProfileObservation.Ready(profiles))
        val appliedFace = home.state.submitPresentation
        assertEquals(SubmitFace.APPLIED, appliedFace.face)
        assertEquals(R.string.home_completed_applied, appliedFace.status)
        assertNull(appliedFace.savedReceipt)
    }

    @Test
    fun aRestoredExplicitEnableCanSaveWithoutKnowingTheOldProfile() {
        val handle = SavedStateHandle()
        val original = HomeViewModel(handle)
        original.updateSources(screen(), true, noProfiles)
        original.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        original.setRestore(true)

        val restored = HomeViewModel(handle.restored())
        restored.updateSources(screen().copy(homeAssociation = HomeAssociation.ASSOCIATED), ProfileObservation.Failed)
        val submit = restored.submission() as HomeSubmission.Submit
        assertEquals(aac48Request, submit.request)
        assertEquals(SubmissionIntent(true, SAVE_TARGET), submit.intent)
    }

    @Test
    fun pausedAssociationCanBeResumedWithoutHidingOptionsOrRequiringAnAudioEdit() {
        val viewModel = HomeViewModel(SavedStateHandle())
        val paused = screen().copy(homeAssociation = HomeAssociation.PAUSED, shizukuRequested = true)
        viewModel.updateSources(paused, ProfileObservation.Failed)

        assertEquals(HomeRecovery.DEVICE_ACCESS, viewModel.state.notices.device?.action)
        assertEquals(HomeRecovery.RETRY_READS, viewModel.state.notices.profiles?.action)
        viewModel.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        assertEquals(aac48Request, viewModel.state.request)
        assertNull(viewModel.submission())

        viewModel.updateSources(paused.copy(shizukuReady = true), true, noProfiles)
        assertEquals(HomeRecovery.ASSOCIATE, viewModel.state.notices.device?.action)

        val associated = paused.copy(homeAssociation = HomeAssociation.ASSOCIATED, shizukuReady = true)
        viewModel.updateSources(associated, true, noProfiles)
        assertNull(viewModel.state.notices.device)

        viewModel.updateSources(associated.copy(snapshot = Snapshot(aac44State, emptyList())), true, profiles)
        assertEquals(aac44State, viewModel.state.snapshot?.actual)
        assertEquals(HomeRecovery.RETRY_READS, viewModel.state.notices.device?.action)
        assertTrue(viewModel.state.canEditRestore)
    }

    @Test
    fun failedReadsShareOneRetryBeforeAndAfterAnAudioReadout() {
        val readout = Snapshot(aac44State, emptyList())
        for (snapshot in listOf(readout, null)) {
            val home = HomeViewModel(SavedStateHandle())
            val profilesRead = ProfileObservations()
            val queued = ArrayDeque<() -> Unit>()
            val requests = mutableListOf<String>()
            var storeAvailable = false
            var connection = screen(snapshot = snapshot).copy(homeAssociation = HomeAssociation.ASSOCIATED)
            fun render() = home.updateSources(connection, profilesRead.state.value)
            fun readProfiles() {
                profilesRead.request({ queued.addLast(it); true }) {
                    check(storeAvailable) { "Configuration store unavailable" }
                    profilesRead.publish(profiles)
                }
                render()
            }
            fun retry(address: String) = home.retryReads(address, { address ->
                requests += address
                connection = connection.copy(readingAudioOptions = true)
                render()
            }, {
                requests += "profiles"
                readProfiles()
            })

            readProfiles()
            assertTrue(runCatching { queued.removeFirst().invoke() }.isFailure)
            render()
            fun click(notice: HomeNotice?) {
                assertEquals(HomeRecovery.RETRY_READS, notice?.action)
                retry(checkNotNull(home.state.selectedAddress))
            }

            assertNull(home.state.notices.profiles?.action)
            retry(second) // A stale address must dispatch neither owner.
            click(home.state.notices.device)
            retry(first) // The previous button may still be visible during a source update.
            assertEquals(listOf(first, "profiles"), requests)

            if (snapshot == null) {
                storeAvailable = true
                queued.removeFirst().invoke()
                render()
                home.setRestore(false)
                assertEquals(HomeSubmission.DisableRestore(first), home.submission())

                connection = connection.copy(readingAudioOptions = false)
                render()
                click(home.state.notices.device)
                assertEquals(listOf(first, "profiles", first), requests)
            } else {
                assertTrue(runCatching { queued.removeFirst().invoke() }.isFailure)
                render()
                assertNull(home.state.notices.device?.action)
                storeAvailable = true
                click(home.state.notices.profiles)
                connection = connection.copy(snapshot = actual, readingAudioOptions = false)
                render()
                assertTrue(home.state.canEditDraft)
                assertEquals(listOf(first, "profiles", "profiles"), requests)
                queued.removeFirst().invoke()
                render()
                assertTrue(home.state.canEditRestore)
            }
        }
    }

    @Test
    fun connectedDeviceCanOpenTheEditorWithoutASavedTarget() {
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(connected = listOf(first, second)), true, profiles)

        assertEquals(EditSavedResult.OpenHome(deviceToSelect = second), viewModel.editSaved(second))
        viewModel.updateSources(screen(address = second, connected = listOf(first, second)), true, profiles)
        assertTrue(viewModel.state.canEditDraft)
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
        assertEquals(HomeSubmission.Submit(first, aac48Request, SubmissionIntent(true, DISABLE_RESTORE)), restored.submission())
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
        assertEquals(HomeSubmission.Submit(first, corrected, SubmissionIntent(false, SAVE_TARGET)), viewModel.submission())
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
    fun unknownDepthCapabilityDoesNotSilentlyDropAnExplicitDepthFromTheRequest() {
        val viewModel = HomeViewModel(SavedStateHandle())
        val rows = aacCapabilities.map { it.copy(bitsPerSampleMask = 3) }
        viewModel.updateSources(screen(snapshot = Snapshot(aac44State, rows)), true, noProfiles)
        viewModel.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        viewModel.select(ParameterValues::bitsPerSample, 2)
        assertEquals(aac48Request.copy(bitsPerSample = 2), (viewModel.submission() as HomeSubmission.Submit).request)

        val missingDepth = rows.map { it.copy(bitsPerSampleMask = 0) }
        viewModel.updateSources(screen(snapshot = Snapshot(aac44State, missingDepth)), true, noProfiles)
        assertEquals(2, viewModel.state.editor.bitsPerSample)
        assertNull(viewModel.submission())
        viewModel.updateSources(screen(snapshot = Snapshot(aac44State, rows)), true, noProfiles)
        assertEquals(aac48Request.copy(bitsPerSample = 2), (viewModel.submission() as HomeSubmission.Submit).request)
    }

    @Test
    fun explicitlyDiscardingUnavailableDepthAndChannelAllowsTheRetainedRateToBeSubmitted() {
        val viewModel = HomeViewModel(SavedStateHandle())
        val rows = aacCapabilities.map { it.copy(bitsPerSampleMask = 3, channelModeMask = 3) }
        viewModel.updateSources(screen(snapshot = Snapshot(aac44State, rows), connected = listOf(first)), true, profiles)
        viewModel.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        viewModel.select(ParameterValues::bitsPerSample, 2)
        viewModel.select(ParameterValues::channelMode, 1)

        val missingAudio = rows.map { it.copy(bitsPerSampleMask = 0, channelModeMask = 0) }
        viewModel.updateSources(screen(snapshot = Snapshot(aac44State, missingAudio), connected = listOf(first)), true, noProfiles)
        assertTrue(viewModel.state.parameters.bitsPerSample.canDiscard)
        assertTrue(viewModel.state.parameters.channelMode.canDiscard)
        assertNull(viewModel.submission())

        viewModel.selectParameter(discardParameter(ParameterValues::bitsPerSample))
        assertNull(viewModel.submission())
        viewModel.selectParameter(discardParameter(ParameterValues::channelMode))
        assertEquals(aac48Request.copy(bitsPerSample = 0, channelMode = 0),
            (viewModel.submission() as HomeSubmission.Submit).request)
    }

    @Test
    fun discardingTheLastImplicitEditLetsAChangedCodecProvideTheNextParameters() {
        val viewModel = HomeViewModel(SavedStateHandle())
        val rows = aacCapabilities.map { it.copy(bitsPerSampleMask = 3) }
        viewModel.updateSources(screen(snapshot = Snapshot(aac44State, rows)), true, noProfiles)
        viewModel.select(ParameterValues::bitsPerSample, 2)

        val other = CodecId.Legacy(0)
        val actual = aac44State.copy(id = other)
        viewModel.updateSources(screen(snapshot = Snapshot(actual, listOf(CodecCapability(other, 3, 0, 2)))), true, noProfiles)
        viewModel.selectParameter(discardParameter(ParameterValues::bitsPerSample))
        assertNull(viewModel.state.editor.implicitParameterCodec)
        viewModel.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        assertEquals(aac48Request.copy(id = other, bitsPerSample = 0),
            (viewModel.submission() as HomeSubmission.Submit).request)
    }

    @Test
    fun libraryTargetWaitsForCapabilitiesAndKeepsTheExactSavedRequestUntilValid() {
        val id = CodecId.Extended(0x7A_1234_5678L)
        val quality = LhdcQuality(LhdcCodec.V5, 6)
        val request = CodecRequest(id, 8, 1, 2, lhdcQuality = quality.copy(tag = 0x4000))
        val facts = ProfileFacts(listOf(enabled.copy(request = request)), paused = false)
        val handle = SavedStateHandle()
        val original = HomeViewModel(handle)
        original.updateSources(screen(snapshot = null), true, facts)
        assertEquals(EditSavedResult.OpenHome(deviceToSelect = null), original.editSaved(first))

        val restored = HomeViewModel(handle.restored())
        restored.updateSources(screen(address = null), false, facts)
        restored.updateSources(screen(snapshot = limited), true, noProfiles)
        assertEquals(request, restored.state.draft.pendingSaved?.request)
        assertTrue(restored.state.savedDraftUnavailable)
        assertNull(restored.submission())
        val rows = aacCapabilities + CodecCapability(id, 8, 1, 2, "LHDC V5")
        val available = screen(snapshot = Snapshot(aac44State, rows, lastKnown = true))
            .copy(homeAssociation = HomeAssociation.ASSOCIATED)
        restored.updateSources(available, ProfileObservation.Failed)
        val submit = restored.submission() as HomeSubmission.Submit
        assertEquals(request.copy(lhdcQuality = quality), submit.request)
        assertEquals(SubmissionIntent(true, scope = SubmissionIntent.Scope.AUDIO_ONLY), submit.intent)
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
        val running = original.acceptSubmission()
        original.updateSources(screen(feedback = running), true, noProfiles)
        assertNull(original.submission())

        val restored = HomeViewModel(handle.restored())
        restored.updateSources(screen(), true, noProfiles)
        assertEquals(aac44State.sampleRate, restored.state.parameters.sampleRate.selected)
        assertFalse(restored.state.restoreEnabled)
        assertNull(restored.state.currentSubmission)
    }

    @Test
    fun anInterruptedAudioOnlyApplyDoesNotDiscardAnIndependentRestoreEdit() {
        val handle = SavedStateHandle()
        val associated = screen().copy(homeAssociation = HomeAssociation.ASSOCIATED)
        val original = HomeViewModel(handle)
        original.updateSources(associated, true, profiles)
        original.setRestore(false)
        original.select(ParameterValues::sampleRate, aac48Request.sampleRate)

        val applyingHandle = handle.restored()
        val applying = HomeViewModel(applyingHandle)
        applying.updateSources(associated, ProfileObservation.Failed)
        val running = applying.acceptSubmission()
        assertTrue(running.intent.audioOnly)
        applying.updateSources(associated.copy(savePending = true, submissionFeedback = running), ProfileObservation.Failed)

        val restored = HomeViewModel(applyingHandle.restored())
        restored.updateSources(associated, true, profiles)
        assertEquals(HomeSubmission.DisableRestore(first), restored.submission())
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
    fun noAudioTargetOrEnabledPreferenceOffersNoRestoreEdit() {
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(snapshot = null), true, noProfiles)
        viewModel.setRestore(true)

        assertFalse(viewModel.state.restorePending)
        assertFalse(viewModel.state.showsRestorePreference)
        assertFalse(viewModel.state.showsSubmit)
        assertNull(viewModel.submission())
    }

    @Test
    fun restoreOnlyEditorCanRevertAndKeepsSubmitUntilTheControllerFinishes() {
        val viewModel = HomeViewModel(SavedStateHandle())
        val selected = screen(snapshot = null)
        viewModel.updateSources(selected, true, profiles)
        assertTrue(viewModel.state.showsRestorePreference)
        assertTrue(viewModel.state.showsSubmit)
        assertNull(viewModel.submission())

        viewModel.setRestore(false)
        assertEquals(HomeSubmission.DisableRestore(first), viewModel.submission())
        viewModel.updateSources(selected.copy(busy = true), true, profiles)
        assertTrue(viewModel.state.showsSubmit)
        assertNull(viewModel.submission())

        viewModel.updateSources(selected, true, profiles)
        viewModel.setRestore(true)
        assertTrue(viewModel.state.showsSubmit)
        assertNull(viewModel.submission())
        viewModel.setRestore(false)

        val pending = selected.copy(busy = true, restorePreferencePendingAddress = first)
        val disabled = ProfileObservation.Ready(ProfileFacts(listOf(enabled.copy(enabled = false)), paused = false))
        viewModel.updateSources(pending, disabled)
        assertEquals(SubmitFace.SAVING, viewModel.state.submitPresentation.face)
        assertTrue(viewModel.state.showsSubmit)
        assertNull(viewModel.submission())

        viewModel.updateSources(selected, disabled)
        assertFalse(viewModel.state.showsSubmit)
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

        assertEquals(HomeSubmission.Submit(first, CodecRequest(id, 8, 1, 2, ldacPolicy = LdacQuality.ADAPTIVE),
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
    fun aLiveValueReselectionKeepsTheTargetSaveOnlyAfterReadbackIsLost() {
        val viewModel = HomeViewModel(SavedStateHandle())
        val matched = Snapshot(aac44State.copy(sampleRate = aac48Request.sampleRate), aacCapabilities)
        viewModel.updateSources(screen(snapshot = matched), true, profiles)
        viewModel.updateSources(screen(), true, profiles)

        assertEquals(aac44State.sampleRate, viewModel.state.request?.sampleRate)
        assertNull(viewModel.state.submission)
        assertFalse(viewModel.state.canSubmit)
        assertNull(viewModel.submission())

        viewModel.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        assertEquals(SubmissionIntent(true), viewModel.state.submission)
        viewModel.select(ParameterValues::sampleRate, aac44State.sampleRate)
        val request = aac48Request.copy(sampleRate = aac44State.sampleRate)
        assertTrue(viewModel.state.canSubmit)
        assertEquals(HomeSubmission.Submit(first, request, SubmissionIntent(false, SAVE_TARGET)), viewModel.submission())

        val lastReport = Snapshot(aac44State, aacCapabilities, lastKnown = true)
        viewModel.updateSources(screen(snapshot = lastReport), true, profiles)
        assertEquals(HomeSubmission.Submit(first, request, SubmissionIntent(false, SAVE_TARGET)), viewModel.submission())
    }

    @Test
    fun enablingRestoreWithoutAProfileSavesTheLatestObservedConfiguration() {
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(), true, noProfiles)
        viewModel.setRestore(true)
        val latest = Snapshot(aac44State.copy(sampleRate = aac48Request.sampleRate), aacCapabilities)
        viewModel.updateSources(screen(snapshot = latest), true, noProfiles)

        assertEquals(HomeSubmission.Submit(first, aac48Request, SubmissionIntent(false, SAVE_TARGET)), viewModel.submission())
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
    fun partialLdacReadbackRetainsExplicitRateAndQualityUntilTheRetrySucceeds() {
        val id = CodecId.Legacy(4)
        val rows = listOf(CodecCapability(id, 2 or 8, 1 or 2, 2))
        val initial = CodecState(id, 2, 1, 2)
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(snapshot = Snapshot(initial, rows)), true, noProfiles)
        viewModel.select(ParameterValues::sampleRate, 8)
        viewModel.select(ParameterValues::ldacPolicy, LdacQuality.BALANCED)
        val editor = viewModel.state.editor
        val running = viewModel.acceptSubmission()
        viewModel.updateSources(screen(snapshot = Snapshot(initial, rows), feedback = running), true, noProfiles)

        val partial = initial.copy(sampleRate = 8)
        val device = FakeDevice(initial).apply {
            capabilities = rows
            afterDispatch = { actual = partial }
        }
        val submission = ManualSubmission(device.clock.engine)
        val failedApplication = submission.execute(device, running.request, running.intent) { true }
        assertEquals(ApplyEngine.Status.DIFFERENT, failedApplication.outcome.status)
        val failed = running.completed(verified = false, profileUpdated = false, notAchieved = true)
        val readback = partial.copy(bitsPerSample = 2)
        device.actual = readback
        viewModel.updateSources(screen(snapshot = Snapshot(readback, rows), feedback = failed), true, noProfiles)
        assertEquals(readback, viewModel.state.snapshot?.actual)
        assertEquals(editor, viewModel.state.editor)
        val retry = viewModel.submission() as HomeSubmission.Submit
        assertEquals(running.request.copy(bitsPerSample = 2), retry.request)
        assertEquals(SubmissionIntent(true), retry.intent)

        val retryRunning = viewModel.acceptSubmission(id = 2)
        viewModel.updateSources(screen(snapshot = Snapshot(readback, rows), feedback = retryRunning), true, noProfiles)
        val applied = readback.copy(specific = CodecSpecific(one = 1001))
        device.afterDispatch = { device.actual = applied }
        val successfulApplication = submission.execute(device, retry.request, retry.intent) { true }
        assertEquals(ApplyEngine.Status.VERIFIED, successfulApplication.outcome.status)
        val succeeded = retryRunning.completed(verified = true, profileUpdated = false, notAchieved = false)
        viewModel.updateSources(screen(snapshot = Snapshot(applied, rows), feedback = succeeded), true, noProfiles)
        assertEquals(HomeEditor(deviceAddress = first), viewModel.state.editor)
        assertEquals(applied, viewModel.state.snapshot?.actual)
        assertEquals(SubmitFace.APPLIED, viewModel.state.submitPresentation.face)
        assertNull(viewModel.submission())
    }

    @Test
    fun verifiedOutputWithFailedProfileCommitCanBeSavedWithoutWritingAgain() {
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(), true, noProfiles)
        viewModel.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        viewModel.setRestore(true)
        val editor = viewModel.state.editor
        val running = viewModel.acceptSubmission()
        assertEquals(SubmissionIntent(true, SAVE_TARGET), running.intent)
        viewModel.updateSources(screen(feedback = running), true, noProfiles)

        val applied = Snapshot(aac48State, aacCapabilities)
        val notSaved = running.completed(verified = true, profileUpdated = false, notAchieved = false)
        viewModel.updateSources(screen(snapshot = applied, feedback = notSaved), true, noProfiles)
        assertEquals(editor, viewModel.state.editor)
        val shown = viewModel.state
        val retry = HomeSubmission.Submit(first, running.request, SubmissionIntent(false, SAVE_TARGET))
        assertEquals(retry, viewModel.submission(shown))
        viewModel.updateSources(screen(), true, noProfiles)
        assertNull(viewModel.submission(shown)) // Never turn this save-only click into an audio write.
        viewModel.updateSources(screen(snapshot = applied), true, noProfiles)
        assertEquals(retry, viewModel.submission(shown))

        val retryRunning = viewModel.acceptSubmission(id = 2)
        viewModel.updateSources(screen(snapshot = applied, feedback = retryRunning), true, noProfiles)
        val saved = retryRunning.completed(verified = true, profileUpdated = true, notAchieved = false)
        viewModel.updateSources(screen(snapshot = applied, feedback = saved), true, profiles)
        assertEquals(HomeEditor(deviceAddress = first), viewModel.state.editor)
        assertFalse(viewModel.state.restorePending)
        assertNull(viewModel.submission())
    }

    @Test
    fun deletingTheProfileAndLosingFinalReadbackDoNotClearTheEditor() {
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(), true, profiles)
        viewModel.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        val editor = viewModel.state.editor
        val running = viewModel.acceptSubmission()
        viewModel.updateSources(screen(feedback = running), true, profiles)
        val failure = running.completed(verified = false, profileUpdated = false, notAchieved = false)
        viewModel.updateSources(screen(snapshot = null, feedback = failure), true, profiles)
        assertNull(viewModel.state.snapshot?.actual)
        assertEquals(editor, viewModel.state.editor)
        viewModel.updateSources(screen(feedback = failure), true, noProfiles)
        assertEquals(editor, viewModel.state.editor)
        assertEquals(running.request, (viewModel.submission() as HomeSubmission.Submit).request)
    }

    @Test
    fun leavingAndReturningToTheSameDeviceDoesNotTransferReceiptOwnership() {
        val viewModel = HomeViewModel(SavedStateHandle())
        val connected = listOf(first, second)
        viewModel.updateSources(screen(connected = connected), true, noProfiles)
        viewModel.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        val running = viewModel.acceptSubmission()
        viewModel.updateSources(screen(feedback = running, connected = connected), true, noProfiles)
        viewModel.updateSources(screen(address = second, connected = connected), true, noProfiles)
        viewModel.updateSources(screen(connected = connected), true, noProfiles)
        viewModel.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        val newEditor = viewModel.state.editor
        val stale = running.completed(verified = true, profileUpdated = false, notAchieved = false)
        viewModel.updateSources(screen(feedback = stale, connected = connected), true, noProfiles)
        assertSame(newEditor, viewModel.state.editor)
        assertEquals(aac48Request, (viewModel.submission() as HomeSubmission.Submit).request)
    }

    @Test
    fun aSynchronousCompletionConsumesOnlyTheAcceptedEditorAndIgnoresOlderReceipts() {
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(), true, noProfiles)
        viewModel.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        val applied = Snapshot(aac48State, aacCapabilities)
        val editor = viewModel.state.editor
        val receipt = viewModel.acceptSubmission(id = 2).copy(status = SubmissionFeedback.Status.APPLIED)
        viewModel.updateSources(screen(snapshot = applied, feedback = receipt.copy(id = 1)), true, noProfiles)
        assertSame(editor, viewModel.state.editor)
        viewModel.updateSources(screen(snapshot = applied, feedback = receipt), true, noProfiles)
        assertEquals(HomeEditor(deviceAddress = first), viewModel.state.editor)
    }

    @Test
    fun editingBackToTheSameValuesDoesNotGiveAnOlderReceiptOwnership() {
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(), true, noProfiles)
        viewModel.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        val original = viewModel.state.editor
        val running = viewModel.acceptSubmission()

        viewModel.select(ParameterValues::sampleRate, aac44State.sampleRate)
        viewModel.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        val edited = viewModel.state.editor
        assertEquals(original, edited)
        assertNotSame(original, edited)
        val applied = Snapshot(aac48State, aacCapabilities)
        val receipt = running.copy(status = SubmissionFeedback.Status.APPLIED)
        viewModel.updateSources(screen(snapshot = applied, feedback = receipt), true, noProfiles)
        assertSame(edited, viewModel.state.editor)
    }

    @Test
    fun controllerReplacementRevokesReceiptOwnershipEvenIfTheSameEditorIsRetained() {
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(), true, noProfiles)
        viewModel.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        val editor = viewModel.state.editor
        val running = viewModel.acceptSubmission()

        // No running state was delivered by the old controller, so attaching preserves the exact editor.
        viewModel.attachController()
        viewModel.updateSources(screen(feedback = running), true, noProfiles)
        val completed = running.completed(verified = true, profileUpdated = false, notAchieved = false)
        viewModel.updateSources(screen(snapshot = Snapshot(aac48State, aacCapabilities), feedback = completed), true, noProfiles)
        assertSame(editor, viewModel.state.editor)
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

        val running = viewModel.acceptSubmission()
        viewModel.updateSources(screen(snapshot = Snapshot(live, rows), feedback = running), true, noProfiles)
        val receipt = running.completed(verified = true, profileUpdated = false, notAchieved = false)
        val applied = live.copy(specific = CodecSpecific(one = 0x4009))
        viewModel.updateSources(screen(snapshot = Snapshot(applied, rows), feedback = receipt), true, noProfiles)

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

        viewModel.selectCodec(ldac)
        assertFalse(viewModel.state.parameters.ldacPolicy.hasEdit)
        assertEquals(LdacQuality.QUALITY, viewModel.state.parameters.ldacPolicy.selected)
        assertEquals(HomeSubmission.Submit(first, CodecRequest(ldac, 2, 1, 2, ldacPolicy = LdacQuality.QUALITY),
            SubmissionIntent(true)), viewModel.submission())

        viewModel.selectCodec(v5)
        assertFalse(viewModel.state.parameters.lhdcLevel.hasEdit)
        assertEquals(0, viewModel.state.parameters.lhdcLevel.selected)
        assertEquals(HomeSubmission.Submit(first, CodecRequest(v5, 2, 1, 2, lhdcQuality = LhdcQuality(LhdcCodec.V5, 0)),
            SubmissionIntent(true)), viewModel.submission())
    }

    @Test
    fun temporaryLossOfLhdcIdentificationCannotSubmitARateOnlyRequestForTheSameCodec() {
        val id = CodecId.Legacy(19)
        val live = CodecState(id, 2, 1, 2, CodecSpecific(one = 0x4000), "LHDC V5")
        val row = CodecCapability(id, 2 or 8, 1, 2, live.systemName)
        val handle = SavedStateHandle()
        val original = HomeViewModel(handle)
        original.updateSources(screen(snapshot = Snapshot(live, listOf(row))), true, noProfiles)
        original.select(ParameterValues::sampleRate, 8)
        original.select(ParameterValues::lhdcLevel, 6)

        val viewModel = HomeViewModel(handle.restored())
        val unknown = Snapshot(live.copy(systemName = null), listOf(row.copy(systemName = null)))
        viewModel.updateSources(screen(snapshot = unknown), true, noProfiles)
        assertEquals(id, viewModel.state.editor.lhdcLevelCodec)
        assertEquals(6, viewModel.state.editor.lhdcLevel)
        assertNull(viewModel.submission())
        viewModel.selectCodec(id)
        assertNull(viewModel.submission())

        viewModel.updateSources(screen(snapshot = Snapshot(live, listOf(row))), true, noProfiles)
        assertEquals(LhdcQuality(LhdcCodec.V5, 6), viewModel.state.request?.lhdcQuality)

        viewModel.updateSources(screen(snapshot = unknown), true, noProfiles)
        assertTrue(viewModel.state.parameters.lhdcLevel.canDiscard)
        viewModel.selectParameter(discardParameter(ParameterValues::lhdcLevel))
        val submitted = viewModel.submission() as HomeSubmission.Submit
        assertEquals(8, submitted.request.sampleRate)
        assertNull(submitted.request.lhdcQuality)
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
            HomeSubmission.Submit(first,
                CodecRequest(v5, 2, 1, 2, lhdcQuality = LhdcQuality(LhdcCodec.V5, 6)), SubmissionIntent(true),
            ),
            viewModel.submission(),
        )
    }

    @Test
    fun implicitCodecDriftRequiresAnExplicitCodecChoiceBeforeSubmittingTheRetainedRate() {
        val other = CodecId.Legacy(0)
        val rows = aacCapabilities + CodecCapability(other, 3, 1, 2)
        val handle = SavedStateHandle()
        val original = HomeViewModel(handle)
        original.updateSources(screen(snapshot = Snapshot(aac44State, rows)), true, noProfiles)
        original.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        assertEquals(aac48Request, (original.submission() as HomeSubmission.Submit).request)

        val viewModel = HomeViewModel(handle.restored())
        val drifted = Snapshot(aac44State.copy(id = other), rows)
        viewModel.updateSources(screen(snapshot = drifted), true, noProfiles)
        assertEquals(drifted.actual, viewModel.state.snapshot?.actual)
        assertEquals(aac48Request.id, viewModel.state.editor.implicitParameterCodec)
        assertEquals(aac48Request.sampleRate, viewModel.state.editor.sampleRate)
        assertNull(viewModel.submission())

        viewModel.selectCodec(other)
        assertEquals(aac48Request.copy(id = other), (viewModel.submission() as HomeSubmission.Submit).request)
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
        assertNull(viewModel.state.request)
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
        assertEquals(report.revision, viewModel.state.parameters.submissionProbeSource)

        val newV34 = oldV34.copy(sampleRateMask = SAMPLE_RATE_48000 or SAMPLE_RATE_192000)
        viewModel.updateSources(screen.copy(snapshot = Snapshot(live, listOf(newV34, v5Capability))), true, noProfiles)
        viewModel.select(ParameterValues::sampleRate, SAMPLE_RATE_192000)

        assertEquals(report, viewModel.state.probeReport)
        assertEquals(LhdcFilterStatus.UNFILTERED, viewModel.state.parameters.lhdcFilterStatus)
        assertEquals(LhdcCodec.V34.levels, viewModel.state.parameters.lhdcLevel.options)
        val submission = viewModel.submission() as HomeSubmission.Submit
        assertEquals(SAMPLE_RATE_192000, submission.request.sampleRate)
        assertNull(viewModel.state.parameters.submissionProbeSource)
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
    fun consciouslyChoosingTheLastReportedValueAuthorizesApplyingTheTarget() {
        val viewModel = HomeViewModel(SavedStateHandle())
        val lastReport = Snapshot(aac48State, aacCapabilities, lastKnown = true)
        viewModel.updateSources(screen(snapshot = lastReport), true, noProfiles)
        assertNull(viewModel.submission())

        viewModel.select(ParameterValues::sampleRate, aac48Request.sampleRate)
        viewModel.updateSources(screen(snapshot = Snapshot(aac48State, aacCapabilities)), true, noProfiles)
        assertNull(viewModel.submission())
        viewModel.updateSources(screen(snapshot = lastReport), true, noProfiles)
        assertEquals(HomeSubmission.Submit(first, aac48Request, SubmissionIntent(true)), viewModel.submission())
    }

    @Test
    fun enablingRestoreFromTheLastReportDoesNotAuthorizeWritingBluetooth() {
        val viewModel = HomeViewModel(SavedStateHandle())
        viewModel.updateSources(screen(snapshot = Snapshot(aac48State, aacCapabilities, lastKnown = true)), true, noProfiles)
        viewModel.setRestore(true)

        assertEquals(HomeSubmission.Submit(first, aac48Request, SubmissionIntent(false, SAVE_TARGET)), viewModel.submission())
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

        assertEquals(receipt, viewModel.state.submitPresentation.savedReceipt)
        assertEquals(R.string.home_completed_saved, viewModel.state.submitPresentation.status)

        val drifted = Snapshot(snapshot.actual.copy(specific = CodecSpecific(one = 1003)), snapshot.capabilities)
        viewModel.updateSources(screen(snapshot = drifted, feedback = receipt), true, ProfileFacts(listOf(saved), false))

        assertNull(viewModel.state.submitPresentation.status)
        assertEquals(LdacQuality.ADAPTIVE, viewModel.state.request?.ldacPolicy)
        assertNull(viewModel.submission())
    }

    private fun HomeViewModel.updateSources(screen: ScreenState, devicesKnown: Boolean, facts: ProfileFacts?) =
        updateSources(screen.copy(deviceListStatus = if (devicesKnown) DeviceListStatus.READ else DeviceListStatus.UNREAD),
            facts?.let { ProfileObservation.Ready(it) } ?: ProfileObservation.Unread)

    private fun <T : Any> HomeViewModel.select(field: (ParameterValues) -> ParameterValue<T>, value: T) =
        selectParameter(parameterEdit(field, value))

    private fun SavedStateHandle.restored(): SavedStateHandle = SavedStateHandle(keys().associateWith { key ->
        val bytes = ByteArrayOutputStream()
        ObjectOutputStream(bytes).use { it.writeObject(get<Any>(key)) }
        ObjectInputStream(ByteArrayInputStream(bytes.toByteArray())).use { it.readObject() }
    })

    private fun HomeViewModel.acceptSubmission(id: Long = 1): SubmissionFeedback {
        val submission = submission() as HomeSubmission.Submit
        submissionAccepted(id, state.editor)
        return SubmissionFeedback(id, submission.address, submission.request, submission.intent, SubmissionFeedback.Status.RUNNING)
    }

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
            snapshot.takeIf { address != null }, submitting, true, false,
            false, 0, ScreenState.OperationFailure.NONE, "", revision, submitting, feedback,
            deviceListStatus = DeviceListStatus.READ,
        )
    }
}
