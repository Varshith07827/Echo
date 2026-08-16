package com.echo.audio.net

import com.echo.audio.protocol.PayloadCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests per-codec fan-out.
 *
 * The behaviour under test is what lets one capture session serve a PCM
 * listener and an Opus listener at the same time: a client must receive only
 * frames in the format it negotiated, because it configured its decoder once
 * from `hello` and cannot reinterpret a format mid-stream.
 */
class ClientRegistryTest {

    private fun ClientSession.drainCount(): Int {
        var count = 0
        while (outboundFrames.tryReceive().getOrNull() != null) count++
        return count
    }

    private fun ClientRegistry.add(address: String, codec: PayloadCodec): ClientSession =
        register(address, codec) { }

    @Test
    fun `audio reaches only the clients using that codec`() {
        val registry = ClientRegistry()
        val pcmClient = registry.add("192.168.1.10", PayloadCodec.PCM_S16LE)
        val opusClient = registry.add("192.168.1.11", PayloadCodec.OPUS)

        registry.broadcastAudio(PayloadCodec.PCM_S16LE, byteArrayOf(1))

        assertEquals(1, pcmClient.drainCount())
        assertEquals(0, opusClient.drainCount())

        registry.broadcastAudio(PayloadCodec.OPUS, byteArrayOf(2))

        assertEquals(0, pcmClient.drainCount())
        assertEquals(1, opusClient.drainCount())
    }

    @Test
    fun `hasClientsFor reflects who is actually listening`() {
        val registry = ClientRegistry()
        assertFalse(registry.hasClientsFor(PayloadCodec.PCM_S16LE))
        assertFalse(registry.hasClientsFor(PayloadCodec.OPUS))

        val opusClient = registry.add("192.168.1.11", PayloadCodec.OPUS)

        // This is what stops the engine building PCM frames nobody wants.
        assertFalse(registry.hasClientsFor(PayloadCodec.PCM_S16LE))
        assertTrue(registry.hasClientsFor(PayloadCodec.OPUS))

        registry.unregister(opusClient)
        assertFalse(registry.hasClientsFor(PayloadCodec.OPUS))
    }

    @Test
    fun `control messages go to every client regardless of codec`() {
        val registry = ClientRegistry()
        val pcmClient = registry.add("192.168.1.10", PayloadCodec.PCM_S16LE)
        val opusClient = registry.add("192.168.1.11", PayloadCodec.OPUS)

        registry.broadcastControl("""{"type":"stats"}""")

        assertEquals(1, pcmClient.drainCount())
        assertEquals(1, opusClient.drainCount())
    }

    @Test
    fun `the published snapshot reports each client's codec`() {
        val registry = ClientRegistry()
        registry.add("192.168.1.10", PayloadCodec.PCM_S16LE)
        registry.add("192.168.1.11", PayloadCodec.OPUS)

        val clients = registry.clients.value
        assertEquals(2, clients.size)
        assertEquals(PayloadCodec.PCM_S16LE, clients[0].codec)
        assertEquals(PayloadCodec.OPUS, clients[1].codec)
    }

    @Test
    fun `the prelude runs before the session can receive broadcasts`() {
        // Ordering guarantee behind `hello` always arriving first.
        val registry = ClientRegistry()
        var queuedDuringPrelude = -1

        val session = registry.register("192.168.1.10", PayloadCodec.OPUS) { newSession ->
            newSession.enqueueControl("""{"type":"hello"}""")
            queuedDuringPrelude = registry.clientCount
        }

        assertEquals(0, queuedDuringPrelude)
        assertEquals(1, registry.clientCount)
        assertEquals(1, session.drainCount())
    }
}
