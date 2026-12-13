// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core

import java.io.ByteArrayOutputStream

/**
 * Vendor control protocol used by the OPPO/OnePlus companion app to switch earbud features.
 *
 * A frame is a link-layer envelope around one packet:
 * `0xAA | varint(packet.size + 2) | control | reserved | packet`,
 * and a packet is `command (little endian, 2) | sequence (1) | payload length (little endian, 2) | payload`.
 *
 * A frame larger than the negotiated MTU is split into a first (`control = 1`), middle (`control = 2`)
 * and last (`control = 3`) frame, each carrying one extra sequence byte before its payload.
 */
internal object OppProtocol {
    const val CMD_SET_SWITCH_FEATURE = 1027
    const val CMD_GET_SWITCH_FEATURE = 269
    const val FEATURE_HIGH_TONE_QUALITY = 24

    internal const val SYNC = 0xAA
    internal const val CONTROL_SINGLE = 0
    internal const val CONTROL_FIRST = 1
    internal const val CONTROL_MIDDLE = 2
    internal const val CONTROL_LAST = 3
    private const val HEADER = 5
    private const val MAX_VARINT_SHIFT = 21

    data class Packet(val command: Int, val sequence: Int, val payload: ByteArray) {
        /** Responses set the top command bit; matching ignores it. */
        val key: Int get() = key(command, sequence)

        override fun equals(other: Any?): Boolean = other is Packet &&
            command == other.command && sequence == other.sequence && payload.contentEquals(other.payload)

        override fun hashCode(): Int = (31 * (31 * command + sequence)) + payload.contentHashCode()
    }

    fun key(command: Int, sequence: Int): Int = (sequence shl 16) or (command and 0x7FFF)

    fun setSwitchFeaturePayload(feature: Int, enabled: Boolean): ByteArray =
        byteArrayOf(feature.toByte(), if (enabled) 1 else 0)

    /** The vendor app queries one feature at a time; the leading byte is the feature count. */
    fun getSwitchFeaturePayload(feature: Int): ByteArray = byteArrayOf(1, feature.toByte())

    fun packet(command: Int, sequence: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(HEADER + payload.size)
        out[0] = (command and 0xFF).toByte()
        out[1] = ((command shr 8) and 0xFF).toByte()
        out[2] = (sequence and 0xFF).toByte()
        out[3] = (payload.size and 0xFF).toByte()
        out[4] = ((payload.size shr 8) and 0xFF).toByte()
        payload.copyInto(out, HEADER)
        return out
    }

    fun parsePacket(bytes: ByteArray): Packet? {
        if (bytes.size < HEADER) return null
        val command = (bytes[0].toInt() and 0xFF) or ((bytes[1].toInt() and 0xFF) shl 8)
        val sequence = bytes[2].toInt() and 0xFF
        val length = (bytes[3].toInt() and 0xFF) or ((bytes[4].toInt() and 0xFF) shl 8)
        val end = minOf(bytes.size, HEADER + length)
        return Packet(command, sequence, bytes.copyOfRange(HEADER, end))
    }

    /** A single frame, which is all a command of this size needs. */
    fun frame(command: Int, sequence: Int, payload: ByteArray): ByteArray {
        val packet = packet(command, sequence, payload)
        val header = ByteArrayOutputStream(4)
        header.write(SYNC)
        header.write(encodeVarint(packet.size + 2))
        header.write(CONTROL_SINGLE)
        header.write(0)
        return header.toByteArray() + packet
    }

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    /** Returns the decoded value and its encoded length, or null while the encoding is incomplete. */
    internal fun decodeVarint(bytes: ByteArray, start: Int): Pair<Int, Int>? {
        var value = 0
        var shift = 0
        var index = start
        while (index < bytes.size && shift <= MAX_VARINT_SHIFT) {
            val group = bytes[index].toInt() and 0xFF
            value = value or ((group and 0x7F) shl shift)
            index++
            if (group and 0x80 == 0) return value to (index - start)
            shift += 7
        }
        return null
    }

    private fun encodeVarint(value: Int): ByteArray {
        val out = ByteArrayOutputStream(4)
        var remaining = value
        while (true) {
            val group = remaining and 0x7F
            remaining = remaining ushr 7
            out.write(if (remaining != 0) group or 0x80 else group)
            if (remaining == 0) return out.toByteArray()
        }
    }
}

/** Rebuilds packets from notification data that may hold several, partial or sliced frames. */
internal class OppLinkReassembler {
    private val buffered = ByteArrayOutputStream()
    private val sliced = ByteArrayOutputStream()

    fun feed(data: ByteArray): List<OppProtocol.Packet> {
        val packets = mutableListOf<OppProtocol.Packet>()
        buffered.write(data)
        while (true) {
            val bytes = buffered.toByteArray()
            if (bytes.isEmpty()) break
            // A lost byte cannot be recovered; drop the remainder instead of misreading every later frame.
            if (bytes[0].toInt() and 0xFF != OppProtocol.SYNC) {
                buffered.reset()
                break
            }
            val declared = OppProtocol.decodeVarint(bytes, 1) ?: break
            val total = 1 + declared.second + declared.first
            // A frame never exceeds the largest slice the vendor app sends; anything larger is a lost byte.
            if (declared.first > MAX_DECLARED) {
                buffered.reset()
                break
            }
            if (bytes.size < total) break
            decode(bytes.copyOfRange(0, total), declared.second, packets)
            buffered.reset()
            buffered.write(bytes, total, bytes.size - total)
        }
        return packets
    }

    private fun decode(frame: ByteArray, varintLength: Int, packets: MutableList<OppProtocol.Packet>) {
        val controlIndex = 1 + varintLength
        if (controlIndex >= frame.size) return
        val control = frame[controlIndex].toInt() and 3
        val dataStart = controlIndex + if (control == OppProtocol.CONTROL_SINGLE) 2 else 3
        if (dataStart > frame.size) return
        val chunk = frame.copyOfRange(dataStart, frame.size)
        when (control) {
            OppProtocol.CONTROL_SINGLE -> OppProtocol.parsePacket(chunk)?.let(packets::add)
            OppProtocol.CONTROL_FIRST -> {
                sliced.reset()
                sliced.write(chunk)
            }
            OppProtocol.CONTROL_MIDDLE -> sliced.write(chunk)
            OppProtocol.CONTROL_LAST -> {
                sliced.write(chunk)
                val payload = sliced.toByteArray()
                sliced.reset()
                OppProtocol.parsePacket(payload)?.let(packets::add)
            }
        }
    }

    private companion object {
        /** The vendor app caps one slice at 660 bytes, so a larger declared size means a lost byte. */
        const val MAX_DECLARED = 1024
    }
}
