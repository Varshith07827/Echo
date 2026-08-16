package com.echo.audio.protocol

/**
 * Binary framing for audio packets. See `shared/protocol/PROTOCOL.md` §3.
 *
 * ```
 * offset size field         notes
 *      0    2 magic         0xECC0, big-endian
 *      2    1 version
 *      3    1 payloadType
 *      4    4 sequence      big-endian u32
 *      8    4 timestampMs   big-endian u32
 *     12    N payload       PCM_S16LE, interleaved
 * ```
 */
object AudioPacket {

    const val MAGIC: Int = 0xECC0
    const val VERSION: Int = 1
    const val HEADER_BYTES: Int = 12

    /** Payload type identifiers. */
    object PayloadType {
        const val PCM_S16LE: Int = 0x01
        const val OPUS: Int = 0x02
    }

    /**
     * Writes a packet header followed by [payloadLength] bytes copied from
     * [payload] into a freshly allocated array.
     *
     * A fresh array per packet is deliberate. The returned buffer is handed to
     * an unbounded set of per-client coroutines that may hold it for as long as
     * their queue depth allows, so a shared/pooled buffer would be mutated out
     * from under a slow client. At 50 packets/second the allocation cost is
     * trivial next to the correctness it buys, and the arrays die in the young
     * generation.
     */
    fun encode(
        payload: ByteArray,
        payloadLength: Int,
        sequence: Int,
        timestampMs: Int,
        payloadType: Int = PayloadType.PCM_S16LE,
    ): ByteArray {
        val frame = ByteArray(HEADER_BYTES + payloadLength)

        frame[0] = ((MAGIC ushr 8) and 0xFF).toByte()
        frame[1] = (MAGIC and 0xFF).toByte()
        frame[2] = VERSION.toByte()
        frame[3] = payloadType.toByte()

        writeUInt32(frame, 4, sequence)
        writeUInt32(frame, 8, timestampMs)

        payload.copyInto(frame, HEADER_BYTES, 0, payloadLength)
        return frame
    }

    private fun writeUInt32(target: ByteArray, offset: Int, value: Int) {
        target[offset] = ((value ushr 24) and 0xFF).toByte()
        target[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        target[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        target[offset + 3] = (value and 0xFF).toByte()
    }
}
