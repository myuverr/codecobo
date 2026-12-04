// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform

import com.myuverr.codecobo.core.CodecId
import com.myuverr.codecobo.core.LhdcCodec
import com.myuverr.codecobo.core.LhdcProbeEntry
import com.myuverr.codecobo.core.LhdcProbeGroup
import com.myuverr.codecobo.core.LhdcProbeScan
import com.myuverr.codecobo.core.LhdcProbeStatus
import com.myuverr.codecobo.core.LhdcProbeTarget
import com.myuverr.codecobo.core.LhdcReportRevision
import com.myuverr.codecobo.core.ProbePublication as Publication
import org.junit.Assert.*
import org.junit.Test

class LhdcProbeReportStoreTest {
    private val address = "AA:BB:CC:DD:EE:01"
    private val otherAddress = "AA:BB:CC:DD:EE:02"
    private val group = LhdcProbeGroup(CodecId.Legacy(11), 2, 2, 2)
    private val otherType = group.copy(id = CodecId.Extended(11))
    private val otherRate = group.copy(sampleRate = 8)

    @Test fun firstPartialReportPreservesCoverageAndCodecIdentity() {
        val store = MemoryDao()
        val confirmed = entry(group, 0, LhdcProbeStatus.CONFIRMED, covered = true)
        val missing = entry(otherType, 9, LhdcProbeStatus.UNCONFIRMED, covered = false)
        val silent = entry(otherRate, 7, LhdcProbeStatus.UNCONFIRMED, covered = true)
        val notAchieved = entry(otherRate, 0, LhdcProbeStatus.NOT_ACHIEVED, covered = true)
        assertNull(store.find(otherAddress))
        assertEquals(Publication.PUBLISHED, store.publish(address, 10,
            scan(confirmed, missing, silent, notAchieved)) { true })
        val report = store.find(address)!!
        assertEquals(LhdcReportRevision(address, 10), report.revision)
        assertEquals(setOf(confirmed, missing, silent, notAchieved), report.entries.toSet())
    }

    @Test fun oldReportRemainsUntilEligibleReplacementPassesPublicationPoint() {
        val store = MemoryDao()
        val original = entry(group, 0, LhdcProbeStatus.CONFIRMED, covered = true)
        val uncovered = entry(group, 9, LhdcProbeStatus.UNCONFIRMED, covered = false)
        val replacement = entry(otherRate, 9, LhdcProbeStatus.UNCONFIRMED, covered = true)
        assertEquals(Publication.PUBLISHED, store.publish(address, 10, scan(original)) { true })
        assertEquals(Publication.PUBLISHED, store.publish(otherAddress, 20, scan(original)) { true })
        val previous = store.find(address)!!
        assertEquals(Publication.SKIPPED, store.publish(address, 30, scan(original, uncovered)) {
            error("Incomplete coverage must not enter publication for an existing device")
        })
        assertEquals(Publication.NOT_CURRENT, store.publish(address, 30, scan(replacement)) {
            assertEquals(previous, store.find(address))
            false
        })
        assertEquals(previous, store.find(address))
        assertEquals(Publication.PUBLISHED, store.publish(address, 30, scan(replacement)) { true })
        assertEquals(address, store.find(address)?.revision?.address)
        assertEquals(otherAddress, store.find(otherAddress)?.revision?.address)
        assertEquals(LhdcReportRevision(address, 30), store.find(address)!!.revision)
        assertEquals(listOf(replacement), store.find(address)!!.entries)
        assertEquals(listOf(original), store.find(otherAddress)!!.entries)
    }

    @Test fun markingAndClearingAreDeviceScopedAndReplacementResetsTheMark() {
        val store = MemoryDao()
        val scan = scan(entry(group, 0, LhdcProbeStatus.CONFIRMED, covered = true))
        fun publish(device: String, time: Long) = store.publish(device, time, scan) { true }
        assertEquals(Publication.PUBLISHED, publish(address, 10))
        assertEquals(Publication.PUBLISHED, publish(otherAddress, 10))

        assertFalse(store.markNeedsRetest(LhdcReportRevision(address, 9)))
        assertTrue(store.markNeedsRetest(store.find(address)!!.revision))
        assertTrue(store.find(address)!!.needsRetest)
        assertFalse(store.find(otherAddress)!!.needsRetest)
        assertEquals(Publication.SKIPPED, store.publish(address, 11,
            scan.copy(entries = scan.entries.map { it.copy(covered = false) })) { true })
        assertTrue(store.find(address)!!.needsRetest)

        assertEquals(Publication.PUBLISHED, publish(address, 20))
        assertFalse(store.find(address)!!.needsRetest)
        assertFalse(store.markNeedsRetest(LhdcReportRevision(address, 10)))
        assertTrue(store.markNeedsRetest(LhdcReportRevision(address, 20)))
        store.clear(address)
        assertNull(store.find(address))
        assertEquals(scan.entries, store.find(otherAddress)!!.entries)
    }

    private fun scan(vararg entries: LhdcProbeEntry) = LhdcProbeScan(entries.toList(),
        hasPostWriteObservation = true, hasWrite = true)

    private fun entry(group: LhdcProbeGroup, level: Int, status: LhdcProbeStatus, covered: Boolean) =
        LhdcProbeEntry(LhdcProbeTarget(group, LhdcCodec.V34, level), status, covered)

    private class MemoryDao : LhdcProbeReportStore() {
        private val devices = mutableMapOf<String, LhdcProbeReportDevice>()
        private val entries = mutableListOf<StoredLhdcProbeEntry>()

        override fun device(address: String) = devices[address]
        override fun entries(address: String) = entries.filter { it.address == address }
        override fun clear(address: String) {
            devices.remove(address)
            entries.removeAll { it.address == address }
        }
        override fun flagNeedsRetest(address: String, completedAtMillis: Long): Int {
            val device = devices[address]?.takeIf { it.completedAtMillis == completedAtMillis } ?: return 0
            devices[address] = device.copy(needsRetest = true)
            return 1
        }

        override fun insert(device: LhdcProbeReportDevice) {
            devices[device.address] = device
        }
        override fun insert(entries: List<StoredLhdcProbeEntry>) {
            this.entries.addAll(entries)
        }
    }
}
