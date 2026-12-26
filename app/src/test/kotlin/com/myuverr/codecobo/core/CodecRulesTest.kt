// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodecRulesTest {
    @Test
    fun acceptsSupportedExplicitParameters() {
        assertTrue(CodecRules.valid(aac48Request, aacCapabilities))
    }

    @Test
    fun rejectsInvalidOrUnsupportedCombinations() {
        val unsupported = listOf(
            CodecRequest(CodecId.Legacy(1), 0),
            CodecRequest(CodecId.Legacy(1), 3),
            CodecRequest(CodecId.Legacy(1), 4),
            CodecRequest(CodecId.Legacy(2), 2),
            CodecRequest(CodecId.Legacy(1), 2, 2, 2),
            CodecRequest(CodecId.Legacy(1), 2, 1, 1),
        )
        for (request in unsupported) {
            assertFalse(request.toString(), CodecRules.valid(request, aacCapabilities))
        }
    }

    @Test
    fun unspecifiedFieldsDoNotOverrideSystemNegotiation() {
        val target = CodecRequest(CodecId.Legacy(1), 2)
        assertTrue(CodecRules.matches(target, CodecState(CodecId.Legacy(1), 2, 2, 1)))
        assertFalse(CodecRules.matches(target, aac44State))
        assertFalse(CodecRules.matches(target, CodecState(CodecId.Legacy(4), 2, 2, 1)))
    }

    @Test
    fun correctionInheritsBothWildcardsOnlyFromOneSelectableRow() {
        val target = CodecRequest(aac48Request.id, 2)
        val actual = aac48State.copy(bitsPerSample = 2, channelMode = 1)
        val split = listOf(CodecCapability(target.id, 2, 2, 2), CodecCapability(target.id, 2, 1, 1))
        assertEquals(CodecRules.WriteChoice.Unsupported, CodecRules.selectWrite(target, actual, split, true))
        assertEquals(CodecRules.WriteChoice.Unknown, CodecRules.selectWrite(target, actual, emptyList(), true))
        assertEquals(CodecRules.WriteChoice.Unknown,
            CodecRules.selectWrite(target, actual.copy(bitsPerSample = 0), split, true))
        assertEquals(CodecRules.WriteChoice.Unknown, CodecRules.selectWrite(target, actual,
            listOf(CodecCapability(target.id, 2, 2, 0)), true))
        assertEquals(CodecRules.WriteChoice.Unsupported, CodecRules.selectWrite(target, actual,
            listOf(CodecCapability(target.id, 8, 2, 0)), true))
        val sameRow = split + CodecCapability(target.id, 2, 2, 1)
        assertEquals(CodecRules.WriteChoice.Selected(target.copy(bitsPerSample = 2, channelMode = 1), 2),
            CodecRules.selectWrite(target, actual, sameRow, true))
    }

    @Test
    fun explicitlySelectedFieldsMustMatchReadback() {
        assertTrue(CodecRules.matches(aac48Request, aac48State))
        assertFalse(CodecRules.matches(aac48Request, CodecState(CodecId.Legacy(1), 2, 2, 2)))
        assertFalse(CodecRules.matches(aac48Request, CodecState(CodecId.Legacy(1), 2, 1, 1)))
    }

    @Test
    fun defaultLdacDoesNotSatisfyAnExplicitAdaptiveRequest() {
        val unspecified = CodecRequest(CodecId.SONY_LDAC, 2)
        val adaptive = unspecified.copy(ldacPolicy = LdacQuality.ADAPTIVE)
        val defaultOutput = CodecState(CodecId.SONY_LDAC, 2, 1, 2)
        val adaptiveOutput = defaultOutput.copy(specific = CodecSpecific(one = LdacQuality.ADAPTIVE.code))

        assertTrue(CodecRules.matches(unspecified, defaultOutput))
        assertTrue(CodecRules.matches(unspecified, adaptiveOutput))
        assertFalse(CodecRules.matches(adaptive, defaultOutput))
        assertTrue(CodecRules.matches(adaptive, adaptiveOutput))
        assertEquals(LdacQuality.ADAPTIVE, adaptive.unmetLdacPolicy(defaultOutput.ldacPolicy))
    }

    @Test
    fun ldacRepresentationsMatchWithoutAliasingOtherIdsOrDomains() {
        val signExtended = CodecId.Extended(0xffffffffaa012dffuL.toLong())
        val sony = CodecId.Extended(0x00aa012dffL)
        val target = CodecRequest(signExtended, 2, 1, 2, ldacPolicy = LdacQuality.BALANCED)
        val observed = CodecState(sony, 2, 1, 2, CodecSpecific(one = 1001))
        assertTrue(CodecRules.valid(target, listOf(CodecCapability(sony, 2, 1, 2))))
        assertTrue(CodecRules.matches(target, observed))
        assertFalse(CodecRules.matches(target, observed.copy(specific = CodecSpecific(one = 1000))))
        assertFalse(CodecRules.valid(aac48Request.copy(ldacPolicy = LdacQuality.BALANCED), aacCapabilities))

        val sbc = CodecRequest(CodecId.Legacy(0), 2)
        assertTrue(CodecRules.matches(sbc, CodecState(sbc.id, 2, 1, 2)))
        assertFalse(CodecRules.matches(sbc, CodecState(CodecId.Extended(0), 2, 1, 2)))
        assertFalse(CodecRules.sane(sbc.copy(id = CodecId.Legacy(1_000_000))))
    }

    @Test
    fun confirmsTheLhdcLevelAndCapturesTheActualTag() {
        val id = CodecId.Extended(0x4C35053AFF)
        val target = CodecRequest(id, 2, 1, 2, lhdcQuality = LhdcQuality(LhdcCodec.V5, 6, 0x8000))
        val actual = CodecState(id, 2, 1, 2, CodecSpecific(one = 0x354A06))

        assertEquals(LhdcQuality(LhdcCodec.V5, 6, 0x4000), CodecRules.confirmedRequest(target, actual)?.lhdcQuality)
        assertNull(CodecRules.confirmedRequest(target, actual.copy(specific = CodecSpecific(one = 0x4009))))
        assertTrue(CodecRules.matches(target.copy(lhdcQuality = null), actual))
    }

    @Test
    fun aNameIdentifiedRequirementNeedsTheSameVersionInTheTargetCapability() {
        val id = CodecId.Legacy(19)
        val target = CodecRequest(id, 2, 1, 2, lhdcQuality = LhdcQuality(LhdcCodec.V5, 6))
        val row = CodecCapability(id, 2, 1, 2, systemName = "LHDC V5")
        assertTrue(CodecRules.valid(target, listOf(row)))
        assertFalse(CodecRules.valid(target, listOf(row.copy(systemName = "LHDC"))))
        assertFalse(CodecRules.valid(target, listOf(row.copy(systemName = "LHDC V3"))))
        val actual = CodecState(id, 2, 1, 2)
        assertEquals(CodecRules.WriteChoice.Unknown,
            CodecRules.selectWrite(target, actual, listOf(row.copy(systemName = null)), true))
        assertEquals(CodecRules.WriteChoice.Unsupported,
            CodecRules.selectWrite(target, actual, listOf(row.copy(systemName = "LHDC V3")), true))
    }

    @Test
    fun cannotMixParametersFromDifferentRowsEvenForTheSameCodec() {
        val id = CodecId.Extended(0x7A_1234_5678L)
        val rows = listOf(CodecCapability(id, 1, 1, 2), CodecCapability(id, 8, 2, 2))
        assertTrue(CodecRules.valid(CodecRequest(id, 8, 2, 2), rows))
        assertFalse(CodecRules.valid(CodecRequest(id, 8, 1, 2), rows))
    }
}
