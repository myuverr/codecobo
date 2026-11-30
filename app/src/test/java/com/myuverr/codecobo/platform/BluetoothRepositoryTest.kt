// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothRepositoryTest {
    @Test
    fun aReportIsCurrentForItsOwnConnectionAndOnlyNewerThanAPrecedingWrite() {
        // The same session report stays usable however long ago the stack sent it.
        assertTrue(isCurrentCodecReport(reportGeneration = 2, currentGeneration = 2, receivedAt = 1, notBefore = 0))
        // A write makes earlier reports not new.
        assertFalse(isCurrentCodecReport(reportGeneration = 2, currentGeneration = 2, receivedAt = 1, notBefore = 1))
        assertTrue(isCurrentCodecReport(reportGeneration = 2, currentGeneration = 2, receivedAt = 2, notBefore = 1))
        // A report from a superseded connection is never current.
        assertFalse(isCurrentCodecReport(reportGeneration = 1, currentGeneration = 2, receivedAt = 5, notBefore = 0))
    }
}
