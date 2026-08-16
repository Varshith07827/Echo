package com.echo.audio.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Tests the binary framing against the byte layout in
 * `shared/protocol/PROTOCOL.md` §3.
 *
 * These assert on raw bytes rather than round-tripping through a Kotlin
 * decoder, because the actual decoder is the TypeScript client. A round-trip
 * test would pass happily even if both ends agreed on the wrong layout; only
 * pinning the exact bytes catches a divergence from the spec.
 */
class AudioPacketTest {

    private fun byteAt(frame: ByteArray, index: Int): Int = frame[index].toInt() and 0xFF

    @Test
    fun `header carries magic, version and payload type`() {
        val frame = AudioPacket.encode(
            payload = ByteArray(4),
            payloadLength = 4,
            sequence = 0,
            timestampMs = 0,
        )

        // Magic is big-endian 0xECC0.
        assertEquals(0xEC, byteAt(frame, 0))
        assertEquals(0xC0, byteAt(frame, 1))
        assertEquals(AudioPacket.VERSION, byteAt(frame, 2))
        assertEquals(AudioPacket.PayloadType.PCM_S16LE, byteAt(frame, 3))
    }

    @Test
    fun `sequence and timestamp are big-endian uint32`() {
        val frame = AudioPacket.encode(
            payload = ByteArray(0),
            payloadLength = 0,
            sequence = 0x01020304,
            timestampMs = 0x0A0B0C0D,
        )

        assertEquals(0x01, byteAt(frame, 4))
        assertEquals(0x02, byteAt(frame, 5))
        assertEquals(0x03, byteAt(frame, 6))
        assertEquals(0x04, byteAt(frame, 7))

        assertEquals(0x0A, byteAt(frame, 8))
        assertEquals(0x0B, byteAt(frame, 9))
        assertEquals(0x0C, byteAt(frame, 10))
        assertEquals(0x0D, byteAt(frame, 11))
    }

    @Test
    fun `sequence values past Int MAX_VALUE stay well-formed`() {
        // Sequence is a Kotlin Int but a uint32 on the wire. Once a stream runs
        // long enough to wrap into negative Int territory the bytes must still
        // be the correct unsigned big-endian representation.
        val frame = AudioPacket.encode(
            payload = ByteArray(0),
            payloadLength = 0,
            sequence = -1, // 0xFFFFFFFF unsigned
            timestampMs = 0,
        )

        assertEquals(0xFF, byteAt(frame, 4))
        assertEquals(0xFF, byteAt(frame, 5))
        assertEquals(0xFF, byteAt(frame, 6))
        assertEquals(0xFF, byteAt(frame, 7))
    }

    @Test
    fun `payload follows the header verbatim`() {
        val payload = byteArrayOf(1, 2, 3, 4, 5, 6)
        val frame = AudioPacket.encode(payload, payload.size, sequence = 7, timestampMs = 9)

        assertEquals(AudioPacket.HEADER_BYTES + payload.size, frame.size)
        assertArrayEquals(payload, frame.copyOfRange(AudioPacket.HEADER_BYTES, frame.size))
    }

    @Test
    fun `only payloadLength bytes are copied from an oversized buffer`() {
        // The capture path reuses a fixed scratch buffer, so a short read must
        // send only the valid prefix rather than trailing stale samples.
        val scratch = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val frame = AudioPacket.encode(scratch, payloadLength = 4, sequence = 0, timestampMs = 0)

        assertEquals(AudioPacket.HEADER_BYTES + 4, frame.size)
        assertArrayEquals(
            byteArrayOf(1, 2, 3, 4),
            frame.copyOfRange(AudioPacket.HEADER_BYTES, frame.size),
        )
    }

    @Test
    fun `each call returns an independent buffer`() {
        // Frames are fanned out to multiple clients that may hold them for as
        // long as their queue allows; sharing a buffer would corrupt a slow
        // client's audio when the next packet was encoded.
        val payload = byteArrayOf(9, 9)
        val first = AudioPacket.encode(payload, payload.size, 1, 1)
        val second = AudioPacket.encode(payload, payload.size, 2, 2)

        assert(first !== second)
        assertEquals(1, byteAt(first, 7))
        assertEquals(2, byteAt(second, 7))
    }
}
