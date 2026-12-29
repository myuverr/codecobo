// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import com.myuverr.codecobo.controller.ScreenState
import com.myuverr.codecobo.core.*
import com.myuverr.codecobo.platform.BluetoothRepository.DeviceInfo
import com.myuverr.codecobo.platform.BluetoothRepository.Snapshot
import com.myuverr.codecobo.platform.ProfileFacts
import com.myuverr.codecobo.platform.ProfileObservation
import com.myuverr.codecobo.core.LhdcProbeStatus.*
import org.junit.Assert.*
import org.junit.Test

class HomeLhdcOptionsTest {
    private val id = CodecId.Extended(0x4C33053AFFL)
    private val otherId = CodecId.Extended(0x33053AFFL)
    private val rows = listOf(
        CodecCapability(id, 1 or 2, 1 or 2, 1 or 2),
        CodecCapability(otherId, 1 or 2, 1 or 2, 1 or 2),
    )
    private val group = LhdcProbeGroup(id, 2, 1, 2)
    private val actual = CodecState(id, 1, 1, 2, CodecSpecific(one = 0x8007))
    private val editor = HomeEditor(sampleRate = 2, lhdcLevel = 3, implicitParameterCodec = id, lhdcLevelCodec = id)
    private val levels = LhdcCodec.V34.levels

    @Test fun matchesTheWholeEditingTargetRatherThanActualOutput() {
        val report = report { if (it in listOf(3, 9)) CONFIRMED else NOT_ACHIEVED }
        val values = editor.resolve(actual, rows, probeReport = report)

        assertEquals(listOf(3, 9), values.lhdcLevel.options)
        assertEquals(7, values.lhdcLevel.observed)
        assertEquals(3, values.request()?.lhdcQuality?.level)
        assertEquals(editor, parameterEdit(ParameterValues::lhdcLevel, 7)(values, editor))
        assertEquals(9, parameterEdit(ParameterValues::lhdcLevel, 9)(values, editor)
            .resolve(actual, rows, probeReport = report).request()?.lhdcQuality?.level)

        for (other in listOf(editor.copy(codecId = otherId, implicitParameterCodec = null), editor.copy(sampleRate = 1),
            editor.copy(bitsPerSample = 2), editor.copy(channelMode = 1))) {
            assertEquals(levels, other.resolve(actual, rows, probeReport = report).lhdcLevel.options)
        }
    }

    @Test fun onlyCompleteAndConclusiveGroupEvidenceCanRemoveAllOptions() {
        val partial = report(covered = { it != 9 }) { if (it == 3) CONFIRMED else UNCONFIRMED }
        val uncertain = report { if (it == 9) UNCONFIRMED else NOT_ACHIEVED }
        val plannedButUnattempted = report(covered = { false }) { UNCONFIRMED }
        for (fallback in listOf(null, partial, uncertain, plannedButUnattempted)) {
            val values = editor.resolve(actual, rows, probeReport = fallback)
            assertEquals(levels, values.lhdcLevel.options)
            assertEquals(if (fallback == null) LhdcFilterStatus.UNFILTERED else LhdcFilterStatus.FILTERED,
                values.lhdcFilterStatus)
            assertNull(values.submissionProbeSource)
        }

        val unavailable = report { NOT_ACHIEVED }
        val values = editor.resolve(actual, rows, probeReport = unavailable)
        assertTrue(values.lhdcLevel.options.isEmpty())
        assertTrue(values.lhdcLevel.unavailable)
        assertNull(values.request())

        val ordinaryEdit = editor.copy(lhdcLevel = null).resolve(actual, rows, probeReport = unavailable)
        assertEquals(CodecRequest(id, 2, 1, 2), ordinaryEdit.request())
        assertEquals(7, ordinaryEdit.lhdcLevel.observed)
    }

    @Test fun onlyOptionsActuallyDerivedFromAReportCarryItsProvenance() {
        val confirmed = report { CONFIRMED }
        val marked = confirmed.copy(needsRetest = true)
        val values = editor.resolve(actual, rows, probeReport = marked)
        assertEquals(levels, values.lhdcLevel.options)
        assertEquals(LhdcFilterStatus.NEEDS_RETEST, values.lhdcFilterStatus)
        assertEquals(marked.revision, values.submissionProbeSource)

        val missingGroup = editor.copy(bitsPerSample = 2).resolve(actual, rows, probeReport = marked)
        assertNotNull(missingGroup.request())
        assertEquals(LhdcFilterStatus.NEEDS_RETEST, missingGroup.lhdcFilterStatus)
        assertNull(missingGroup.submissionProbeSource)

        val excluded = editor.resolve(actual, rows, probeReport = report { NOT_ACHIEVED })
        assertEquals(LhdcFilterStatus.FILTERED, excluded.lhdcFilterStatus)
        assertNull(excluded.submissionProbeSource)
    }

    @Test fun unavailableBitDepthOrChannelDoesNotHideTheRetestMark() {
        val marked = report { CONFIRMED }.copy(needsRetest = true)
        val restricted = rows.map { it.copy(bitsPerSampleMask = 1, channelModeMask = 2) }
        for (draft in listOf(editor.copy(bitsPerSample = 2), editor.copy(channelMode = 1))) {
            val values = draft.resolve(actual, restricted, probeReport = marked)
            assertTrue(values.bitsPerSample.unavailable || values.channelMode.unavailable)
            assertEquals(LhdcFilterStatus.NEEDS_RETEST, values.lhdcFilterStatus)
        }
    }

    @Test fun individualChoicesDoNotMakeACombinationMixingCapabilityRowsValid() {
        val splitRows = listOf(CodecCapability(id, 1, 1, 2), CodecCapability(id, 2, 2, 2))
        val currentGroup = group.copy(sampleRate = 1)
        val outdated = report { if (it == 3) CONFIRMED else NOT_ACHIEVED }
        val current = outdated.copy(entries = outdated.entries.map {
            it.copy(target = it.target.copy(group = currentGroup))
        })
        for (saved in listOf(current, outdated)) {
            val values = editor.resolve(actual, splitRows, probeReport = saved)
            assertEquals(2, values.sampleRate.selected)
            assertEquals(1, values.bitsPerSample.selected)
            assertEquals(2, values.channelMode.selected)
            assertNull(values.request())
            assertEquals(LhdcFilterStatus.FILTERED, values.lhdcFilterStatus)
            assertEquals(levels, values.lhdcLevel.options)
            assertNull(values.submissionProbeSource)
        }
    }

    @Test fun anUnavailableQualityDoesNotHideAValidCombinationMissingFromTheReport() {
        val report = report { if (it == 3) CONFIRMED else NOT_ACHIEVED }
        val values = editor.copy(sampleRate = actual.sampleRate, lhdcLevel = 8)
            .resolve(actual, rows, probeReport = report)

        assertTrue(values.lhdcLevel.unavailable)
        assertNull(values.request())
        assertEquals(LhdcFilterStatus.UNFILTERED, values.lhdcFilterStatus)
    }

    @Test fun aFilteredOutExplicitQualityIsNotReplacedAndRecoversInItsOriginalGroup() {
        val report = report { if (it == 9) CONFIRMED else UNCONFIRMED }
        val values = editor.resolve(actual, rows, probeReport = report)
        assertEquals(listOf(9), values.lhdcLevel.options)
        assertNull(values.lhdcLevel.selected)
        assertNull(values.request())
        assertEquals(3, editor.copy(sampleRate = 1).resolve(actual, rows, probeReport = report)
            .request()?.lhdcQuality?.level)
        assertNull(editor.copy(lhdcLevel = null).resolve(actual, rows, probeReport = report).request()?.lhdcQuality)
    }

    @Test fun anAacTargetCanDiscoverTestingAndOnlyItsOwnDeviceReportRemovesTheIntro() {
        val device = DeviceInfo("AA:BB:CC:DD:EE:FF", "Headphones", true)
        val current = CodecState(CodecId.Legacy(1), 2, 1, 2)
        val aac = CodecCapability(CodecId.Legacy(1), 2, 1, 2)
        val screen = ScreenState(
            devices = listOf(device), selectedAddress = device.address, snapshot = Snapshot(current, rows + aac),
            busy = false, bluetoothPermission = true, shizukuRequested = false,
            shizukuReady = false, messageId = 0, operationFailure = ScreenState.OperationFailure.NONE,
            detail = "", editorRevision = 0, savePending = false, submissionFeedback = null,
        )
        val state = HomeState(screen, ProfileObservation.Ready(ProfileFacts(emptyList(), false)))
        assertEquals(current.id, state.selectedCodecId)
        assertTrue(state.showProbeIntro)
        assertTrue(state.canOpenProbe) // Association is not a requirement for opening the sheet.
        assertFalse(state.copy(screen = screen.copy(snapshot = Snapshot(current, listOf(aac)))).canOpenProbe)
        assertFalse(state.copy(screen = screen.copy(probeIntroDismissed = true)).showProbeIntro)
        val report = report { if (it == 3) CONFIRMED else NOT_ACHIEVED }
        val ownReport = state.copy(screen = screen.copy(probeReport = report))
        assertFalse(ownReport.showProbeIntro)
        assertTrue(ownReport.canOpenProbe)
        assertEquals(current.id, ownReport.selectedCodecId)
        val anotherReport = report.copy(revision = report.revision.copy(address = "11:22:33:44:55:66"))
        val lhdcDraft = HomeDraft(editor.copy(codecId = id))
        val editing = state.copy(draft = lhdcDraft, screen = screen.copy(probeReport = anotherReport))
        assertTrue(editing.showProbeIntro)
        assertEquals(levels, editing.parameters.lhdcLevel.options)
        assertEquals(listOf(3), ownReport.copy(draft = lhdcDraft).parameters.lhdcLevel.options)

        val sameNameDevice = device.copy(address = anotherReport.revision.address)
        val marked = report.copy(needsRetest = true)
        val multiDeviceScreen = screen.copy(devices = listOf(device, sameNameDevice), probeReport = marked)
        val editingA = state.copy(screen = multiDeviceScreen, draft = lhdcDraft)
        val editingB = editingA.copy(screen = multiDeviceScreen.copy(selectedAddress = sameNameDevice.address))
        assertEquals(LhdcFilterStatus.NEEDS_RETEST, editingA.parameters.lhdcFilterStatus)
        assertEquals(LhdcFilterStatus.UNFILTERED, editingB.parameters.lhdcFilterStatus)
        assertEquals(levels, editingB.parameters.lhdcLevel.options)
        assertNull(editingB.parameters.submissionProbeSource)
        val cleared = editingA.copy(screen = multiDeviceScreen.copy(probeReport = null))
        assertEquals(LhdcFilterStatus.UNFILTERED, cleared.parameters.lhdcFilterStatus)
        assertEquals(levels, cleared.parameters.lhdcLevel.options)
        assertEquals(editingA.editor, cleared.editor)
    }

    private fun report(covered: (Int) -> Boolean = { true }, status: (Int) -> LhdcProbeStatus): LhdcProbeReport {
        val entries = levels.map { LhdcProbeEntry(LhdcProbeTarget(group, LhdcCodec.V34, it), status(it), covered(it)) }
        return LhdcProbeReport(LhdcReportRevision("AA:BB:CC:DD:EE:FF", 0), needsRetest = false, entries)
    }
}
