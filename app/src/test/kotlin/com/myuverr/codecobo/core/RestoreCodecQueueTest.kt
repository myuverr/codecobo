// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RestoreCodecQueueTest {
    @Test fun `cancelling a blocked read allows a probe and the late read cannot revoke its lease`() {
        val arbiter = WriteArbiter()
        val queue = RestoreCodecQueue<String>()
        queue.enqueue("read")
        val inFlight = checkNotNull(queue.take())
        val batch = inFlight.batch
        val version = arbiter.probeVersion()
        val lease = checkNotNull(batch.acquire(arbiter, version))

        queue.cancel()
        assertFalse(batch.admitSetter(lease))
        assertNull(batch.acquire(arbiter, version))

        checkNotNull(arbiter.probe()).use { probe ->
            batch.release(lease)
            queue.finish(inFlight)
            assertTrue(probe.current())
        }
    }

    @Test fun `revoked setter retains exclusion only until the system call returns`() {
        val arbiter = WriteArbiter()
        val queue = RestoreCodecQueue<String>()
        queue.enqueue("setter")
        val batch = checkNotNull(queue.take()).batch
        val lease = checkNotNull(batch.acquire(arbiter, arbiter.probeVersion()))
        assertTrue(batch.admitSetter(lease))

        queue.cancel()
        assertFalse(lease.current())
        assertNull(arbiter.probe())
        lease.finishAutomaticSetter()
        checkNotNull(arbiter.probe()).close()
    }

    @Test fun `stopping a batch discards its queue without releasing an in-flight call`() {
        val queue = RestoreCodecQueue<String>()
        val first = queue.enqueue("blocked call")
        queue.enqueue("discarded on pause")
        val inFlight = checkNotNull(queue.take())
        assertEquals(2, queue.pending)

        assertEquals(listOf("discarded on pause"), queue.cancel())
        assertTrue(first.cancelled)
        assertEquals(0, queue.pending)
        val resumed = queue.enqueue("new request after resume")
        assertNotSame(first, resumed)
        assertEquals(1, queue.pending)
        assertNull(queue.take())

        // A watchdog can expire the waiting batch as well, without affecting a later batch.
        queue.cancel()
        val latest = queue.enqueue("request after timeout")
        assertTrue(resumed.cancelled)
        queue.finish(inFlight)
        assertEquals(1, queue.pending)
        val next = checkNotNull(queue.take())
        assertEquals(latest, next.batch)
        assertEquals("request after timeout", next.request)
        queue.finish(next)
        assertNull(queue.batch)
        assertEquals(0, queue.pending)
    }
}
