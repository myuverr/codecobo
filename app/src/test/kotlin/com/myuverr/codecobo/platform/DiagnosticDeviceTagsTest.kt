// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class DiagnosticDeviceTagsTest {
    private val first = "AA:BB:CC:DD:EE:01"
    private val second = "AA:BB:CC:DD:EE:02"
    private fun key(seed: Byte) = DiagnosticDevices(SecretKeySpec(ByteArray(32) { seed }, "HmacSHA256"))

    @Test(timeout = 5000)
    fun `a cold export batch gets the same tags as journal capture under the same key`() = runBlocking {
        var opens = 0
        val tags = DiagnosticDeviceTags { opens++; key(7) }
        val expected = listOf(first, second).associateWith { checkNotNull(key(7).key(it)) }
        val resolved = tags.forExport(expected.keys, timeoutMillis = 1000)
        assertEquals(expected, resolved)
        assertEquals(expected, tags.forExport(expected.keys, timeoutMillis = 1000))
        assertEquals(1, opens)
        assertEquals(expected[first], tags.find(first))
        assertEquals(expected[second], tags.find(second))
        val archive = DiagnosticArchive(0, ZoneOffset.UTC, resolved::get)
        assertEquals("D1", archive.device(first))
        assertEquals("D1", archive.device(first.lowercase()))
        assertEquals("D2", archive.device(second))
    }

    @Test(timeout = 5000)
    fun `an export does not guess tags if the key is unavailable or has changed`() = runBlocking {
        val unavailable = DiagnosticDeviceTags { null }
        assertTrue(unavailable.forExport(setOf(first, second), timeoutMillis = 1000).isEmpty())
        val different = DiagnosticDeviceTags { key(8) }.forExport(setOf(first), timeoutMillis = 1000)
        assertEquals(key(8).key(first), different[first])
        assertNotEquals(key(7).key(first), different[first])
    }

    @Test(timeout = 5000)
    fun `a stalled identity worker does not hold the export or appends`() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val tags = DiagnosticDeviceTags {
            entered.countDown()
            release.await()
            key(7)
        }
        try {
            assertNull(tags.find(first))
            assertTrue(entered.await(2, SECONDS))
            val resolved = withTimeout(1000) { tags.forExport(setOf(first, second), timeoutMillis = 30) }
            assertTrue(resolved.isEmpty())
            assertNull(tags.find(second))
            val archive = DiagnosticArchive(0, ZoneOffset.UTC, resolved::get)
            assertEquals("D1", archive.device(first))
            assertEquals("D1", archive.device(first.lowercase()))
        } finally {
            release.countDown()
        }
    }
}
