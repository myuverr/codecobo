// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.CodecState
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test

class DiagnosticFieldsTest {
    @Test fun `producers choose field types independently of names or spelling`() {
        val id = RestoreTrace.id()
        val facts = diagnosticFields {
            number("unregistered_number", 12)
            flag("unregistered_flag", false)
            reference("unregistered_reference", id)
            reference("invalid_reference", "-".repeat(36))
            flag("nearby", null)
            number("connected", 2)
            code("association", "001")
            code("status", "unknown")
            code("status", "ignored_duplicate")
            number("seq", 12)
        }
        val decoded = DiagnosticFields.decode(facts.encode())
        assertEquals(facts.values(), decoded)
        assertEquals(12L, decoded["unregistered_number"])
        assertEquals(false, decoded["unregistered_flag"])
        assertEquals(DiagnosticReference(id), decoded["unregistered_reference"])
        assertNull(decoded["invalid_reference"])
        assertTrue(decoded.containsKey("nearby"))
        assertNull(decoded["nearby"])
        assertEquals(2L, decoded["connected"])
        assertEquals("001", decoded["association"])
        assertEquals("unknown", decoded["status"])
        assertFalse(decoded.containsKey("seq"))
        assertEquals(mapOf("connected" to false, "association" to 8L),
            DiagnosticFields.decode(diagnosticFields { flag("connected", false); number("association", 8) }.encode()))
    }

    @Test fun `truncation retains a complete ordered prefix and marks loss`() {
        val value = "a".repeat(240)
        val fields = diagnosticFields {
            repeat(8) { code("field_$it", value) }
            flag("late_field", true)
        }.encode()
        val decoded = DiagnosticFields.decode(fields)
        assertTrue(fields.length <= 1536)
        assertEquals(List(6) { "field_$it" } + "fields_truncated", decoded.keys.toList())
        assertEquals(List(6) { value } + true, decoded.values.toList())
    }

    @Test fun `observation excludes system names and failures exclude raw exception messages`() {
        val privateValue = "Custom Headset 00:11:22:33:44:55\nsecond line"
        val id = RestoreTrace.id()
        val actual = CodecState(CodecId.Legacy(0), 2, 1, 2, systemName = privateValue)
        val fields = diagnosticFields {
            actual(actual)
            code("unexpected_address", "CC-DD-22-33-44-55")
            code("unexpected_id", id)
            code("unsafe_punctuation", "quoted=\"value\"\\trailing")
            failure(IllegalStateException(privateValue))
        }.encode()
        val decoded = DiagnosticFields.decode(fields)
        assertEquals(0L, decoded["actual_codec_id"])
        assertEquals("java.lang.IllegalStateException", decoded["exception"])
        for (key in listOf("unexpected_address", "unexpected_id", "unsafe_punctuation")) {
            assertTrue(decoded.containsKey(key))
            assertNull(decoded[key])
        }
        for (forbidden in listOf("Headset", "44:55", "CC-DD", id, "trailing", "\n")) {
            assertFalse(fields.contains(forbidden))
        }
        assertFalse(decoded.containsKey("actual_ldac"))
        assertFalse(decoded.containsKey("actual_lhdc"))
    }

    @Test fun `device identity uses full normalized address and installation secret`() {
        val firstKey = SecretKeySpec(ByteArray(32) { 1 }, "HmacSHA256")
        val first = DiagnosticDevices(firstKey)
        val key = first.key("AA:BB:22:33:44:55")
        assertNotNull(key)
        assertEquals(key, DiagnosticDevices(firstKey).key("aa:bb:22:33:44:55"))
        assertNotEquals(key, first.key("CC:DD:22:33:44:55"))
        assertNotEquals(key, DiagnosticDevices(SecretKeySpec(ByteArray(32) { 2 }, "HmacSHA256")).key("AA:BB:22:33:44:55"))
        assertNull(first.key("Not an address"))
        assertNull(first.key("02:00:00:00:00:00"))
    }
}
