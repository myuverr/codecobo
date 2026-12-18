// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import org.junit.Assert.assertEquals
import org.junit.Test

class RestoreTraceTest {
    @Test fun `export redacts MAC addresses and escapes characters that could break a log line`() {
        assertEquals(
            "first=**:**:**:**:EE:F0 second=**:**:**:**:AB:CD\\u000D\\u000A\\u0009\\u007F\\u00E9\\uD83D\\uDE00",
            RestoreTrace.safe("first=aa-bb-CC-dd-eE-f0 second=01:23:45:67:ab:cd\r\n\t\u007Fé😀"),
        )
        assertEquals("-", RestoreTrace.safe(null))
    }

    @Test fun `export bounds input before escaping and marks truncation`() {
        val prefix = "x".repeat(2047)
        assertEquals("$prefix\\u000A", RestoreTrace.safe("$prefix\n"))
        assertEquals("$prefix\\u000A [value truncated]", RestoreTrace.safe("$prefix\nnot exported"))
    }
}
