package com.echo.audio.protocol

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests the JSON control channel against PROTOCOL.md §4.
 *
 * The forgiving-parse cases are the important ones: the protocol requires that
 * unknown and malformed messages be ignored rather than treated as errors, so
 * that a newer client can talk to an older server without either side crashing.
 */
class ControlMessageTest {

    @Test
    fun `hello advertises the stream format the client needs`() {
        val hello = JSONObject(
            ControlMessage.hello("Nothing Phone (3a)", PayloadCodec.PCM_S16LE),
        )

        assertEquals(ControlMessage.Type.HELLO, hello.getString("type"))
        assertEquals(AudioPacket.VERSION, hello.getInt("protocolVersion"))
        assertEquals("Nothing Phone (3a)", hello.getString("serverName"))
        assertEquals(AudioPacket.PayloadType.PCM_S16LE, hello.getInt("payloadType"))
        assertEquals("pcm", hello.getString("codec"))
        assertEquals(48_000, hello.getInt("sampleRate"))
        assertEquals(2, hello.getInt("channelCount"))
        assertEquals(16, hello.getInt("bitsPerSample"))
        // 48 kHz for 20 ms.
        assertEquals(960, hello.getInt("framesPerPacket"))
        assertEquals(20, hello.getInt("packetDurationMs"))
        assertEquals(1_536_000, hello.getInt("nominalBitrateBps"))
    }

    @Test
    fun `hello for a PCM client carries no opusHead`() {
        // Presence of the field is how the client decides whether to configure
        // a decoder with a description, so it must be absent, not empty.
        val hello = JSONObject(
            ControlMessage.hello("Phone", PayloadCodec.PCM_S16LE, opusHead = byteArrayOf(1, 2, 3)),
        )

        assertFalse(hello.has("opusHead"))
    }

    @Test
    fun `hello for an Opus client carries a base64 opusHead`() {
        val head = "OpusHead".toByteArray() + byteArrayOf(1, 2)
        val hello = JSONObject(ControlMessage.hello("Phone", PayloadCodec.OPUS, head))

        assertEquals(AudioPacket.PayloadType.OPUS, hello.getInt("payloadType"))
        assertEquals("opus", hello.getString("codec"))
        assertEquals(128_000, hello.getInt("nominalBitrateBps"))

        val decoded = java.util.Base64.getDecoder().decode(hello.getString("opusHead"))
        assertArrayEquals(head, decoded)
    }

    @Test
    fun `an Opus stream without a header still produces a valid hello`() {
        // Some encoders never surface an OpusHead. The client can still decode,
        // it simply cannot skip the priming samples — so this must not fail.
        val hello = JSONObject(ControlMessage.hello("Phone", PayloadCodec.OPUS, opusHead = null))

        assertEquals(AudioPacket.PayloadType.OPUS, hello.getInt("payloadType"))
        assertFalse(hello.has("opusHead"))
    }

    @Test
    fun `pong echoes the client clock verbatim`() {
        // The client uses this to compute RTT, so it must come back unchanged
        // rather than being re-stamped with server time.
        val pong = JSONObject(ControlMessage.pong(clientTimeMs = 1_739_712_345_678, serverTimeMs = 8_123))

        assertEquals(ControlMessage.Type.PONG, pong.getString("type"))
        assertEquals(1_739_712_345_678L, pong.getLong("clientTimeMs"))
        assertEquals(8_123L, pong.getLong("serverTimeMs"))
    }

    @Test
    fun `ping with piggybacked metrics is parsed`() {
        val parsed = ControlMessage.parse(
            """{"type":"ping","clientTimeMs":1700000000000,"reportedLatencyMs":46,"bufferMs":40}""",
        )

        assertTrue(parsed is ControlMessage.Inbound.Ping)
        val ping = parsed as ControlMessage.Inbound.Ping
        assertEquals(1_700_000_000_000L, ping.clientTimeMs)
        assertEquals(46, ping.reportedLatencyMs)
        assertEquals(40, ping.bufferMs)
    }

    @Test
    fun `first ping without metrics yields nulls rather than zeros`() {
        // Zero would be indistinguishable from a genuine 0 ms reading and would
        // make the phone display a latency it has not actually measured.
        val parsed = ControlMessage.parse("""{"type":"ping","clientTimeMs":1700000000000}""")

        val ping = parsed as ControlMessage.Inbound.Ping
        assertNull(ping.reportedLatencyMs)
        assertNull(ping.bufferMs)
    }

    @Test
    fun `clientInfo is parsed and blank fields become null`() {
        val parsed = ControlMessage.parse(
            """{"type":"clientInfo","name":"MacBook Air","userAgent":""}""",
        )

        val info = parsed as ControlMessage.Inbound.ClientInfo
        assertEquals("MacBook Air", info.name)
        assertNull(info.userAgent)
    }

    @Test
    fun `unknown message types are ignored, not rejected`() {
        // Deliberately a type that does not exist in any version of the
        // protocol. This assertion previously used "setQuality" as its example
        // and started failing the moment that shipped — which is the failure
        // working correctly, but it makes the point that the example must be
        // something we never intend to implement.
        assertEquals(
            ControlMessage.Inbound.Unknown,
            ControlMessage.parse("""{"type":"transmogrify","level":11}"""),
        )
    }

    @Test
    fun `setQuality carries a preset label and a bitrate request`() {
        val parsed = ControlMessage.parse(
            """{"type":"setQuality","preset":"resilient","opusBitrateBps":64000}""",
        )

        val quality = parsed as ControlMessage.Inbound.SetQuality
        assertEquals("resilient", quality.preset)
        assertEquals(64_000, quality.opusBitrateBps)
    }

    @Test
    fun `a PCM preset omits the bitrate rather than sending zero`() {
        // Zero would clamp to the minimum and quietly wreck the encoder for
        // every other listener, so absence has to stay distinguishable.
        val parsed = ControlMessage.parse("""{"type":"setQuality","preset":"lossless"}""")

        val quality = parsed as ControlMessage.Inbound.SetQuality
        assertEquals("lossless", quality.preset)
        assertNull(quality.opusBitrateBps)
    }

    @Test
    fun `stats omits the Opus bitrate on a PCM stream`() {
        val pcm = JSONObject(
            ControlMessage.stats(1, 1, 1, 0, 1, opusBitrateBps = null),
        )
        assertFalse(pcm.has("opusBitrateBps"))

        val opus = JSONObject(
            ControlMessage.stats(1, 1, 1, 0, 1, opusBitrateBps = 64_000),
        )
        assertEquals(64_000, opus.getInt("opusBitrateBps"))
    }

    @Test
    fun `malformed input never throws`() {
        // Anything on the LAN can send this; a parse failure must not be able
        // to take down a client's connection coroutine.
        assertEquals(ControlMessage.Inbound.Unknown, ControlMessage.parse(""))
        assertEquals(ControlMessage.Inbound.Unknown, ControlMessage.parse("not json at all"))
        assertEquals(ControlMessage.Inbound.Unknown, ControlMessage.parse("[1,2,3]"))
        assertEquals(ControlMessage.Inbound.Unknown, ControlMessage.parse("""{"noType":true}"""))
    }

    @Test
    fun `bye carries a machine-readable reason`() {
        val bye = JSONObject(ControlMessage.bye(ControlMessage.ByeReason.STREAM_STOPPED))

        assertEquals(ControlMessage.Type.BYE, bye.getString("type"))
        assertEquals("stream-stopped", bye.getString("reason"))
    }

    @Test
    fun `stats reports measured counters`() {
        val stats = JSONObject(
            ControlMessage.stats(
                packetsSent = 1_523,
                bytesSent = 5_847_552,
                bitrateBps = 1_536_000,
                droppedPackets = 3,
                clientCount = 2,
            ),
        )

        assertEquals(1_523L, stats.getLong("packetsSent"))
        assertEquals(5_847_552L, stats.getLong("bytesSent"))
        assertEquals(1_536_000, stats.getInt("bitrateBps"))
        assertEquals(3L, stats.getLong("droppedPackets"))
        assertEquals(2, stats.getInt("clientCount"))
    }
}
