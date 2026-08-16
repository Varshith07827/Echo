package com.echo.audio.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Tests codec negotiation (PROTOCOL.md §3.3).
 *
 * The compatibility cases are the ones that matter: negotiation was added
 * without a protocol version bump, so it has to degrade correctly for a client
 * that has never heard of it and for a client that asks for something this
 * device cannot produce.
 */
class PayloadCodecTest {

    private val everything = setOf(PayloadCodec.PCM_S16LE, PayloadCodec.OPUS)
    private val pcmOnly = setOf(PayloadCodec.PCM_S16LE)

    @Test
    fun `wire values match the protocol spec`() {
        assertEquals(1, PayloadCodec.PCM_S16LE.wireValue)
        assertEquals(2, PayloadCodec.OPUS.wireValue)
        assertEquals("pcm", PayloadCodec.PCM_S16LE.token)
        assertEquals("opus", PayloadCodec.OPUS.token)
    }

    @Test
    fun `tokens parse case-insensitively and tolerate padding`() {
        assertEquals(PayloadCodec.OPUS, PayloadCodec.fromToken("opus"))
        assertEquals(PayloadCodec.OPUS, PayloadCodec.fromToken("OPUS"))
        assertEquals(PayloadCodec.OPUS, PayloadCodec.fromToken("  opus "))
        assertNull(PayloadCodec.fromToken("flac"))
        assertNull(PayloadCodec.fromToken(""))
    }

    @Test
    fun `the client's preference order wins`() {
        assertEquals(PayloadCodec.OPUS, PayloadCodec.negotiate("opus,pcm", everything))
        // Only the client knows whether its Opus decoder is any good, so a
        // client that prefers PCM must get PCM even when Opus is available.
        assertEquals(PayloadCodec.PCM_S16LE, PayloadCodec.negotiate("pcm,opus", everything))
    }

    @Test
    fun `a client predating negotiation gets PCM`() {
        // This is what makes the feature shippable without a version bump.
        assertEquals(PayloadCodec.PCM_S16LE, PayloadCodec.negotiate(null, everything))
        assertEquals(PayloadCodec.PCM_S16LE, PayloadCodec.negotiate("", everything))
        assertEquals(PayloadCodec.PCM_S16LE, PayloadCodec.negotiate("   ", everything))
    }

    @Test
    fun `Opus is not offered when the device cannot encode it`() {
        assertEquals(PayloadCodec.PCM_S16LE, PayloadCodec.negotiate("opus,pcm", pcmOnly))
        assertEquals(PayloadCodec.PCM_S16LE, PayloadCodec.negotiate("opus", pcmOnly))
    }

    @Test
    fun `unknown tokens are skipped rather than failing the connection`() {
        assertEquals(PayloadCodec.OPUS, PayloadCodec.negotiate("flac,opus,pcm", everything))
        assertEquals(PayloadCodec.PCM_S16LE, PayloadCodec.negotiate("aac,vorbis,pcm", everything))
    }

    @Test
    fun `a client asking only for unservable codecs still gets a stream`() {
        // Refusing the connection would be defensible but unhelpful: PCM is
        // universal, and `hello` tells the client what it is actually getting.
        assertEquals(PayloadCodec.PCM_S16LE, PayloadCodec.negotiate("flac", everything))
        assertEquals(PayloadCodec.PCM_S16LE, PayloadCodec.negotiate("opus", pcmOnly))
    }

    @Test
    fun `whitespace around tokens in a real query string is tolerated`() {
        assertEquals(PayloadCodec.OPUS, PayloadCodec.negotiate("opus, pcm", everything))
    }
}
