package com.echo.audio.audio

import com.echo.audio.core.EchoLog

/**
 * Parsing for MediaCodec's Opus codec-specific data.
 *
 * Split out of [OpusEncoder] so it can be tested without a device or a codec.
 * It earns that: passing the wrong bytes here produces a stream that negotiates
 * successfully, configures successfully, and then fails on the first packet with
 * an unhelpful "Decoding error" — a failure mode that survived every test that
 * did not involve real Android hardware.
 */
object OpusCodecConfig {

    private const val TAG = "Opus"

    /** RFC 7845 Identification Header magic. */
    const val OPUS_HEAD_MAGIC = "OpusHead"

    /** Android's wrapper chunk tag. */
    const val ANDROID_HEADER_MAGIC = "AOPUSHDR"

    private const val TAG_BYTES = 8
    private const val LENGTH_BYTES = 8

    /**
     * Pulls the bare Identification Header out of a `csd-0` buffer.
     *
     * Android does not hand back a plain OpusHead. It wraps it in its own
     * container of `[8-byte ASCII tag][int64 little-endian length][payload]`
     * chunks — in practice three of them:
     *
     * ```
     * AOPUSHDR  19  OpusHead…      ← the only part a decoder wants
     * AOPUSDLY   8  pre-skip, in nanoseconds
     * AOPUSPRL   8  pre-roll, in nanoseconds
     * ```
     *
     * A browser's `AudioDecoder` accepts the whole 83-byte blob without
     * complaint from both `isConfigSupported` and `configure`, and only fails
     * once audio starts flowing. So this must be got right here; there is no
     * downstream check that will catch it.
     *
     * @return the inner OpusHead, or `null` if nothing recognisable is present.
     */
    fun extractOpusHead(csd: ByteArray): ByteArray? {
        // Some encoders may hand the header back directly. Accept that too.
        if (csd.startsWithAscii(OPUS_HEAD_MAGIC)) return csd

        if (csd.startsWithAscii(ANDROID_HEADER_MAGIC)) {
            val length = readInt64LittleEndian(csd, TAG_BYTES)
            val start = TAG_BYTES + LENGTH_BYTES
            // Written as a subtraction, not `start + length <= csd.size`: the
            // length comes off the wire, and a value near Int.MAX_VALUE makes
            // that addition overflow to a negative number, sailing past the
            // check and throwing inside copyOfRange. A unit test caught exactly
            // that.
            if (length > 0 && length <= csd.size - start) {
                val inner = csd.copyOfRange(start, start + length)
                // Only trust the declared length if what it points at really is
                // an OpusHead; a vendor with a different layout should fall
                // through to the search below rather than yield garbage.
                if (inner.startsWithAscii(OPUS_HEAD_MAGIC)) return inner
            }
        }

        // Last resort: find the magic wherever it happens to be. Cheap, and it
        // keeps a slightly different vendor wrapper working.
        val index = csd.indexOfAscii(OPUS_HEAD_MAGIC)
        if (index >= 0) return csd.copyOfRange(index, csd.size)

        EchoLog.w(TAG, "csd-0 contains no OpusHead (${csd.size} bytes); clients lose pre-skip")
        return null
    }

    private fun ByteArray.startsWithAscii(prefix: String): Boolean {
        if (size < prefix.length) return false
        for (i in prefix.indices) if (this[i] != prefix[i].code.toByte()) return false
        return true
    }

    private fun ByteArray.indexOfAscii(needle: String): Int {
        outer@ for (start in 0..size - needle.length) {
            for (i in needle.indices) {
                if (this[start + i] != needle[i].code.toByte()) continue@outer
            }
            return start
        }
        return -1
    }

    /** Only the low 32 bits are meaningful for a CSD length; the rest is zero. */
    private fun readInt64LittleEndian(bytes: ByteArray, offset: Int): Int {
        if (offset + 8 > bytes.size) return -1
        var value = 0L
        for (i in 0 until 8) {
            value = value or ((bytes[offset + i].toLong() and 0xFF) shl (8 * i))
        }
        return if (value in 0..Int.MAX_VALUE.toLong()) value.toInt() else -1
    }
}
