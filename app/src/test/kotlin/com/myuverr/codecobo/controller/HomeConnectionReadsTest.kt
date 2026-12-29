// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.controller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeConnectionReadsTest {
    @Test
    fun manualRetryJoinsTheActiveReadButANewerRefreshCanReplaceIt() {
        val reads = HomeConnectionReads({ error("No proxy wait") }, {}, {})
        val retry = checkNotNull(reads.start(retry = true))
        assertEquals(DeviceListStatus.READING, reads.listStatus(DeviceListStatus.FAILED))
        assertNull(reads.start(retry = true))

        val refresh = checkNotNull(reads.start(retry = false))
        assertFalse(reads.isCurrent(retry))
        assertFalse(reads.finish(retry))
        assertTrue(reads.inProgress)
        assertEquals(DeviceListStatus.READING, reads.listStatus(DeviceListStatus.FAILED))

        assertTrue(reads.finish(refresh))
        assertEquals(DeviceListStatus.FAILED, reads.listStatus(DeviceListStatus.FAILED))
        val nextRetry = checkNotNull(reads.start(retry = true))
        reads.invalidate()
        assertFalse(reads.finish(nextRetry))
        assertFalse(reads.inProgress)
    }
}
