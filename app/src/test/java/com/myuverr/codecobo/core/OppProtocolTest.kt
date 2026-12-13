// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import org.junit.Assert.*
import org.junit.Test

class OppProtocolTest {
    private fun sliced(control: Int, index: Int, chunk: ByteArray): ByteArray {
        val declared = chunk.size + 3
        val varint = if (declared > 127) byteArrayOf((declared and 0x7F or 0x80).toByte(), (declared shr 7).toByte())
        else byteArrayOf(declared.toByte())
        return byteArrayOf(0xAA.toByte()) + varint + byteArrayOf(control.toByte(), 0, index.toByte()) + chunk
    }

    @Test
    fun buildsTheVendorHiResFrame() {
        val frame = OppProtocol.frame(OppProtocol.CMD_SET_SWITCH_FEATURE, 7,
            OppProtocol.setSwitchFeaturePayload(OppProtocol.FEATURE_HIGH_TONE_QUALITY, true))
        assertEquals("AA09000003040702001801", OppProtocol.hex(frame))
        val off = OppProtocol.frame(OppProtocol.CMD_SET_SWITCH_FEATURE, 7,
            OppProtocol.setSwitchFeaturePayload(OppProtocol.FEATURE_HIGH_TONE_QUALITY, false))
        assertEquals("AA09000003040702001800", OppProtocol.hex(off))
    }

    @Test
    fun buildsTheVendorStateQueryFrame() {
        val frame = OppProtocol.frame(OppProtocol.CMD_GET_SWITCH_FEATURE, 0,
            OppProtocol.getSwitchFeaturePayload(OppProtocol.FEATURE_HIGH_TONE_QUALITY))
        assertEquals("AA0900000D010002000118", OppProtocol.hex(frame))
    }

    @Test
    fun readsBackItsOwnFrame() {
        val frame = OppProtocol.frame(OppProtocol.CMD_SET_SWITCH_FEATURE, 200, byteArrayOf(24, 1))
        val packets = OppLinkReassembler().feed(frame)
        assertEquals(1, packets.size)
        assertEquals(OppProtocol.CMD_SET_SWITCH_FEATURE, packets[0].command)
        assertEquals(200, packets[0].sequence)
        assertArrayEquals(byteArrayOf(24, 1), packets[0].payload)
    }

    @Test
    fun aResponseMatchesItsRequestDespiteTheTopCommandBit() {
        val request = OppProtocol.key(OppProtocol.CMD_SET_SWITCH_FEATURE, 9)
        val response = OppProtocol.parsePacket(byteArrayOf(0x03, 0x84.toByte(), 9, 2, 0, 24, 1))
        assertNotNull(response)
        assertEquals(request, response!!.key)
    }

    @Test
    fun rebuildsAPacketSplitAcrossFrames() {
        val packet = OppProtocol.packet(OppProtocol.CMD_SET_SWITCH_FEATURE, 3, ByteArray(40) { it.toByte() })
        val first = packet.copyOfRange(0, 15)
        val middle = packet.copyOfRange(15, 30)
        val last = packet.copyOfRange(30, packet.size)
        val reassembler = OppLinkReassembler()
        assertTrue(reassembler.feed(sliced(OppProtocol.CONTROL_FIRST, 0, first)).isEmpty())
        assertTrue(reassembler.feed(sliced(OppProtocol.CONTROL_MIDDLE, 1, middle)).isEmpty())
        val packets = reassembler.feed(sliced(OppProtocol.CONTROL_LAST, 2, last))
        assertEquals(1, packets.size)
        assertEquals(3, packets[0].sequence)
        assertArrayEquals(ByteArray(40) { it.toByte() }, packets[0].payload)
    }

    @Test
    fun waitsForAnIncompleteFrameAndKeepsFollowingFrames() {
        val frame = OppProtocol.frame(OppProtocol.CMD_SET_SWITCH_FEATURE, 1, byteArrayOf(24, 1))
        val reassembler = OppLinkReassembler()
        assertTrue(reassembler.feed(frame.copyOfRange(0, 5)).isEmpty())
        val packets = reassembler.feed(frame.copyOfRange(5, frame.size) + frame)
        assertEquals(2, packets.size)
        assertEquals(1, packets[0].sequence)
        assertEquals(1, packets[1].sequence)
    }

    @Test
    fun dropsDataThatLostItsSynchronisation() {
        val frame = OppProtocol.frame(OppProtocol.CMD_SET_SWITCH_FEATURE, 1, byteArrayOf(24, 1))
        val reassembler = OppLinkReassembler()
        assertTrue(reassembler.feed(byteArrayOf(0x11, 0x22, 0x33)).isEmpty())
        assertEquals(1, reassembler.feed(frame).size)
    }

    @Test
    fun rejectsAPacketShorterThanItsHeader() {
        assertNull(OppProtocol.parsePacket(byteArrayOf(0x03, 0x04, 0x00)))
    }
}
