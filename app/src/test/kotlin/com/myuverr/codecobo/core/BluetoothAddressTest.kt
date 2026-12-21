// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class BluetoothAddressTest {
    @Test
    fun acceptsTheSameAddressSyntaxForStorageAndAssociationCommands() {
        for ((input, normalized) in listOf(
            "aB:cd:01:02:03:EF" to "AB:CD:01:02:03:EF",
            "00:00:00:00:00:00" to "00:00:00:00:00:00",
            "02:00:00:00:00:00" to "02:00:00:00:00:00",
        )) {
            assertEquals(normalized, normalizeBluetoothAddress(input))
        }
        for (input in listOf(null, "", " ab:cd:01:02:03:ef", "ab-cd-01-02-03-ef", "ab:cd:01:02:03:e", "ab:cd:01:02:03:gg")) {
            assertNull(normalizeBluetoothAddress(input))
        }

        assertEquals("AB:CD:01:02:03:EF",
            AssociationCommand.arguments(0, "com.example.app", "aB:cd:01:02:03:EF").last())
        assertThrows(IllegalArgumentException::class.java) {
            AssociationCommand.arguments(0, "com.example.app", "aB-cd-01-02-03-EF")
        }
    }
}
