// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.ui.home

import com.myuverr.codecobo.core.CodecCapability
import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecRequest
import com.myuverr.codecobo.core.CodecRules
import com.myuverr.codecobo.core.CodecSpecific
import com.myuverr.codecobo.core.CodecState
import com.myuverr.codecobo.core.LdacQuality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HomeEditorTest {
    private val unknownHigh = CodecId.Extended(0x7A_1234_5678L)
    private val unknownLow = CodecId.Extended(0x56_1234_5678L)
    private val ldac = CodecId.Legacy(4)
    private val rows = listOf(
        CodecCapability(unknownHigh, 2 or 8 or 32, 1 or 2, 1 or 2),
        CodecCapability(unknownLow, 2 or 8, 1, 1 or 2),
    )

    @Test
    fun explicitPreferencesBlockRequestsUntilSupportedAgain() {
        val actual = CodecState(unknownHigh, 8, 2, 2)
        val edited = HomeEditor(sampleRate = 32, bitsPerSample = 2, implicitParameterCodec = unknownHigh)
        assertEquals(CodecRequest(unknownHigh, 32, 2, 2), edited.request(actual, rows))

        val other = actual.copy(id = unknownLow, sampleRate = 2, bitsPerSample = 1, channelMode = 1)
        assertNull(edited.request(other, rows))
        assertEquals(CodecRequest(unknownHigh, 32, 2, 2), edited.request(actual, rows))
    }

    @Test
    fun switchingCodecCanChooseDefaultsForUnspecifiedParameters() {
        val actual = CodecState(unknownHigh, 32, 2, 2)
        assertEquals(CodecRequest(unknownLow, 2, 1, 2), HomeEditor(codecId = unknownLow).request(actual, rows))
    }

    @Test
    fun explicitCodecAndQualitySurviveChangesToLiveCodecWhileUneditedFieldsFollowWhenCompatible() {
        val rows = rows + CodecCapability(ldac, 2 or 8, 1 or 2, 1 or 2)
        val editor = HomeEditor(codecId = ldac, ldacPolicy = LdacQuality.ADAPTIVE)
        val actual = CodecState(unknownHigh, 8, 2, 1)

        assertEquals(CodecRequest(ldac, 8, 2, 1, ldacPolicy = LdacQuality.ADAPTIVE), editor.request(actual, rows))
        assertEquals(CodecRequest(ldac, 2, 1, 2, ldacPolicy = LdacQuality.ADAPTIVE),
            editor.request(actual.copy(sampleRate = 2, bitsPerSample = 1, channelMode = 2), rows))
    }

    @Test
    fun anEmptyOptionSetOmitsOnlyAnImplicitParameterAndKeepsTheExplicitDraft() {
        val capability = CodecCapability(unknownLow, 2, 0, 2)
        val actual = CodecState(unknownLow, 2, 1, 2)
        val editor = HomeEditor(bitsPerSample = 2, implicitParameterCodec = unknownLow)

        assertEquals(CodecRequest(unknownLow, 2, channelMode = 2), HomeEditor().request(actual, listOf(capability)))
        assertNull(editor.request(actual, listOf(capability)))
        assertEquals(2, editor.bitsPerSample)
        assertEquals(CodecRequest(unknownLow, 2, 2, 2), editor.request(actual, listOf(capability.copy(bitsPerSampleMask = 2))))
    }

    @Test
    fun anInvalidLiveConfigurationDoesNotInventADifferentTarget() {
        assertNull(HomeEditor().request(CodecState(ldac, 2, 1, 2), rows))
        assertNull(HomeEditor(sampleRate = 32, implicitParameterCodec = unknownLow)
            .request(CodecState(unknownLow, 4, 1, 2), rows))
    }

    @Test
    fun changingRateDoesNotTurnDefaultOrUnknownLdacQualityIntoATarget() {
        val capabilities = listOf(CodecCapability(ldac, 2 or 8, 1, 2))
        for (observed in listOf(0L, 1009L)) {
            val actual = CodecState(ldac, 2, 1, 2, CodecSpecific(one = observed))
            val editor = HomeEditor(sampleRate = 8, implicitParameterCodec = ldac)
            val request = checkNotNull(editor.request(actual, capabilities))
            assertEquals(CodecRequest(ldac, 8, 1, 2), request)
            assertEquals(request, CodecRules.confirmedRequest(request, actual.copy(sampleRate = 8)))
        }
    }

    private fun HomeEditor.request(actual: CodecState, capabilities: List<CodecCapability>): CodecRequest? =
        resolve(actual, capabilities).request()
}
