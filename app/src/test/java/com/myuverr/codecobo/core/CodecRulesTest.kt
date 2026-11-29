// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import org.junit.Assert.assertFalse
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
    fun explicitlySelectedFieldsMustMatchReadback() {
        assertTrue(CodecRules.matches(aac48Request, aac48State))
        assertFalse(CodecRules.matches(aac48Request, CodecState(CodecId.Legacy(1), 2, 2, 2)))
        assertFalse(CodecRules.matches(aac48Request, CodecState(CodecId.Legacy(1), 2, 1, 1)))
    }

    @Test
    fun ldacRepresentationsMatchWithoutAliasingOtherIdsOrDomains() {
        val signExtended = CodecId.Extended(0xffffffffaa012dffuL.toLong())
        val sony = CodecId.Extended(0x00aa012dffL)
        val target = CodecRequest(signExtended, 2, 1, 2, LdacQuality.BALANCED)
        val observed = CodecState(sony, 2, 1, 2, CodecSpecific(one = 1001))
        assertTrue(CodecRules.valid(target, listOf(CodecCapability(sony, 2, 1, 2))))
        assertTrue(CodecRules.matches(target, observed))
        assertFalse(CodecRules.matches(target, observed.copy(specific = CodecSpecific(one = 1000))))
        assertFalse(CodecRules.valid(aac48Request.copy(ldacQuality = LdacQuality.BALANCED), aacCapabilities))

        val sbc = CodecRequest(CodecId.Legacy(0), 2)
        assertTrue(CodecRules.matches(sbc, CodecState(sbc.id, 2, 1, 2)))
        assertFalse(CodecRules.matches(sbc, CodecState(CodecId.Extended(0), 2, 1, 2)))
        assertFalse(CodecRules.sane(sbc.copy(id = CodecId.Legacy(1_000_000))))
    }

    @Test
    fun cannotMixParametersFromDifferentRowsEvenForTheSameCodec() {
        val id = CodecId.Extended(0x7A_1234_5678L)
        val rows = listOf(CodecCapability(id, 1, 1, 2), CodecCapability(id, 8, 2, 2))
        assertTrue(CodecRules.valid(CodecRequest(id, 8, 2, 2), rows))
        assertFalse(CodecRules.valid(CodecRequest(id, 8, 1, 2), rows))
    }
}
