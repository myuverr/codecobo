// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import android.app.NotificationManager
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.*
import org.junit.Test

class DiagnosticPlatformEvidenceTest {
    @Test fun `Shizuku permission and application authorization are distinct observations`() {
        val notRunning = ShizukuBridge.ServerObservation(false, null, null)
        val legacy = ShizukuBridge.ServerObservation(true, true, null)
        val old = ShizukuBridge.ServerObservation(true, false, 12)
        val modern = ShizukuBridge.ServerObservation(true, false, 13)
        val versionUnknown = ShizukuBridge.ServerObservation(true, false, null)
        for (unsupported in listOf(notRunning, legacy, old)) {
            assertEquals(false, unsupported.authorized { error("unsupported API must not query permission") })
        }
        assertNull(versionUnknown.authorized { error("unknown API must not query permission") })
        assertEquals(true, modern.authorized { true })
        assertEquals(false, modern.authorized { false })
        assertNull(modern.authorized { null })
    }

    @Test fun `a missing notification channel is not a blocked channel`() {
        assertTrue(StatusNotifications.SystemVisibility(true, null).allowsStatus)
        assertFalse(StatusNotifications.SystemVisibility(false, null).allowsStatus)
        assertFalse(StatusNotifications.SystemVisibility(true, NotificationManager.IMPORTANCE_NONE).allowsStatus)
        assertTrue(StatusNotifications.SystemVisibility(true, NotificationManager.IMPORTANCE_LOW).allowsStatus)
    }

    @Test(timeout = 5000)
    fun `a stalled process query expires without waiting for the Binder work to finish`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            assertThrows(IOException::class.java) {
                DiagnosticProcessEvidence.read { entered.countDown(); release.await() }
            }
            assertEquals(0L, entered.count)
            assertEquals("other evidence", DiagnosticProcessEvidence.read { "other evidence" })
        } finally {
            release.countDown()
        }
    }
}
