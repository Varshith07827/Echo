package com.echo.audio.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests OpusHead extraction from MediaCodec's csd-0.
 *
 * This exists because of a bug found only by running on a real device. Android
 * wraps the Identification Header in its own `AOPUSHDR` container, and passing
 * the wrapper straight to a browser's `AudioDecoder` produces a stream that
 * negotiates, configures, and *then* fails on the first packet with an opaque
 * "Decoding error". Nothing upstream catches it: the mock server hand-builds a
 * correct header, so every test passed while real Opus was silently unusable.
 *
 * The primary case below is the exact 83-byte buffer captured from the emulator.
 */
class OpusCodecConfigTest {

    /**
     * Verbatim csd-0 from `c2.android.opus.encoder`, 48 kHz stereo:
     *
     * ```
     * AOPUSHDR  19  OpusHead v1, 2ch, pre-skip 312, 48000 Hz, gain 0, family 0
     * AOPUSDLY   8  pre-skip in nanoseconds
     * AOPUSPRL   8  pre-roll in nanoseconds
     * ```
     */
    private val androidCsd0 = byteArrayOf(
        65, 79, 80, 85, 83, 72, 68, 82, // "AOPUSHDR"
        19, 0, 0, 0, 0, 0, 0, 0, // int64 LE length = 19
        79, 112, 117, 115, 72, 101, 97, 100, // "OpusHead"
        1, // version
        2, // channel count
        56, 1, // pre-skip = 312, little-endian
        -128, -69, 0, 0, // sample rate = 48000, little-endian
        0, 0, // output gain
        0, // channel mapping family
        65, 79, 80, 85, 83, 68, 76, 89, // "AOPUSDLY"
        8, 0, 0, 0, 0, 0, 0, 0,
        -96, 46, 99, 0, 0, 0, 0, 0,
        65, 79, 80, 85, 83, 80, 82, 76, // "AOPUSPRL"
        8, 0, 0, 0, 0, 0, 0, 0,
        0, -76, -60, 4, 0, 0, 0, 0,
    )

    private fun ByteArray.asciiPrefix(length: Int) = String(copyOfRange(0, length), Charsets.US_ASCII)

    @Test
    fun `extracts the bare header from Android's wrapper`() {
        val head = OpusCodecConfig.extractOpusHead(androidCsd0)

        assertTrue("no header extracted", head != null)
        requireNotNull(head)

        // Exactly the 19 bytes RFC 7845 defines for mapping family 0 — not the
        // 83-byte wrapper, which is what caused the original failure.
        assertTrue("expected 19 bytes, got ${head.size}", head.size == 19)
        assertTrue(head.asciiPrefix(8) == "OpusHead")
        assertTrue("version", head[8].toInt() == 1)
        assertTrue("channels", head[9].toInt() == 2)

        // Pre-skip 312, little-endian.
        val preSkip = (head[10].toInt() and 0xFF) or ((head[11].toInt() and 0xFF) shl 8)
        assertTrue("pre-skip was $preSkip", preSkip == 312)

        // Sample rate 48000, little-endian.
        val rate = (head[12].toInt() and 0xFF) or
            ((head[13].toInt() and 0xFF) shl 8) or
            ((head[14].toInt() and 0xFF) shl 16) or
            ((head[15].toInt() and 0xFF) shl 24)
        assertTrue("sample rate was $rate", rate == 48_000)

        assertTrue("channel mapping family", head[18].toInt() == 0)
    }

    @Test
    fun `passes through a header that is already bare`() {
        // Not every encoder need wrap it, and a future Android might not.
        val bare = androidCsd0.copyOfRange(16, 35)
        assertArrayEquals(bare, OpusCodecConfig.extractOpusHead(bare))
    }

    @Test
    fun `finds the header inside an unfamiliar wrapper`() {
        // A vendor with a different container should still work rather than
        // silently costing every listener their pre-skip.
        val odd = byteArrayOf(1, 2, 3, 4, 5) + androidCsd0.copyOfRange(16, 35)
        val head = OpusCodecConfig.extractOpusHead(odd)

        requireNotNull(head)
        assertTrue(head.asciiPrefix(8) == "OpusHead")
    }

    @Test
    fun `returns null rather than garbage when there is no header`() {
        // Null is handled: `hello` omits opusHead and the client decodes without
        // pre-skip. Returning arbitrary bytes would instead configure a decoder
        // that fails on every packet.
        assertNull(OpusCodecConfig.extractOpusHead(ByteArray(0)))
        assertNull(OpusCodecConfig.extractOpusHead(byteArrayOf(1, 2, 3)))
        assertNull(OpusCodecConfig.extractOpusHead(ByteArray(64) { 0 }))
    }

    @Test
    fun `a wrapper with a nonsense length does not read out of bounds`() {
        // The length field comes from the platform, but a bad one must not throw
        // on the audio path.
        val lying = androidCsd0.copyOf()
        lying[8] = -1
        lying[9] = -1
        lying[10] = -1
        lying[11] = 127

        // Falls through to the magic search, which still finds the real header.
        val head = OpusCodecConfig.extractOpusHead(lying)
        requireNotNull(head)
        assertTrue(head.asciiPrefix(8) == "OpusHead")
    }

    @Test
    fun `a truncated wrapper is refused rather than half-read`() {
        val truncated = androidCsd0.copyOfRange(0, 20)
        assertNull(OpusCodecConfig.extractOpusHead(truncated))
    }
}
