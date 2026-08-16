package com.echo.audio.net

import com.echo.audio.core.EchoConfig
import com.echo.audio.protocol.PayloadCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests the per-client back-pressure policy from PROTOCOL.md §5.
 *
 * The behaviour under test is what protects the capture loop: a client that
 * stops draining must lose its own packets rather than stall the encoder or
 * grow without bound.
 */
class ClientSessionTest {

    private fun packet(marker: Byte) = byteArrayOf(marker)

    private fun ClientSession.drainMarkers(): List<Byte> = buildList {
        while (true) {
            val frame = outboundFrames.tryReceive().getOrNull() ?: break
            if (frame is OutboundFrame.Audio) add(frame.bytes[0])
        }
    }

    @Test
    fun `queue accepts a full window without dropping`() {
        val session = ClientSession(id = 1, remoteAddress = "192.168.1.10")

        repeat(EchoConfig.OUTBOUND_QUEUE_PACKETS) { session.enqueueAudio(packet(it.toByte())) }

        assertEquals(0L, session.droppedPackets)
    }

    @Test
    fun `overflow discards the oldest packet, not the newest`() {
        val session = ClientSession(id = 1, remoteAddress = "192.168.1.10")
        val capacity = EchoConfig.OUTBOUND_QUEUE_PACKETS

        // Fill, then push one more than fits.
        repeat(capacity + 1) { session.enqueueAudio(packet(it.toByte())) }

        assertEquals(1L, session.droppedPackets)

        val markers = session.drainMarkers()
        assertEquals(capacity, markers.size)

        // Packet 0 — the stalest audio — is the one that went. The newest packet
        // must survive, because that is what keeps playback anchored to live.
        assertEquals(1.toByte(), markers.first())
        assertEquals(capacity.toByte(), markers.last())
    }

    @Test
    fun `a wedged client loses packets without unbounded growth`() {
        val session = ClientSession(id = 1, remoteAddress = "192.168.1.10")
        val capacity = EchoConfig.OUTBOUND_QUEUE_PACKETS
        val sent = capacity * 4

        repeat(sent) { session.enqueueAudio(packet((it % 128).toByte())) }

        assertEquals((sent - capacity).toLong(), session.droppedPackets)
        assertEquals(capacity, session.drainMarkers().size)
    }

    @Test
    fun `control messages are queued alongside audio`() {
        val session = ClientSession(id = 1, remoteAddress = "192.168.1.10")

        assertTrue(session.enqueueControl("""{"type":"hello"}"""))

        val first = session.outboundFrames.tryReceive().getOrNull()
        assertTrue(first is OutboundFrame.Control)
    }

    @Test
    fun `closing the session refuses further control messages`() {
        val session = ClientSession(id = 1, remoteAddress = "192.168.1.10")
        session.close()

        assertEquals(false, session.enqueueControl("""{"type":"bye"}"""))
    }

    @Test
    fun `display name falls back to the peer address until the client identifies`() {
        val session = ClientSession(id = 1, remoteAddress = "192.168.1.10")
        assertEquals("192.168.1.10", session.displayName)

        // Blank names must not erase a usable fallback.
        session.describeAs("")
        assertEquals("192.168.1.10", session.displayName)

        session.describeAs("MacBook Air")
        assertEquals("MacBook Air", session.displayName)
    }

    @Test
    fun `a session defaults to PCM and remembers its negotiated codec`() {
        assertEquals(
            PayloadCodec.PCM_S16LE,
            ClientSession(id = 1, remoteAddress = "192.168.1.10").codec,
        )
        assertEquals(
            PayloadCodec.OPUS,
            ClientSession(id = 2, remoteAddress = "192.168.1.11", codec = PayloadCodec.OPUS).codec,
        )
    }

    @Test
    fun `client-reported metrics are retained and partial reports do not erase them`() {
        val session = ClientSession(id = 1, remoteAddress = "192.168.1.10")

        session.recordClientReport(latencyMs = 46, bufferMs = 40)
        assertEquals(46, session.reportedLatencyMs)
        assertEquals(40, session.reportedBufferMs)

        // A ping that omits a field should leave the previous value in place
        // rather than blanking the phone's readout.
        session.recordClientReport(latencyMs = null, bufferMs = 38)
        assertEquals(46, session.reportedLatencyMs)
        assertEquals(38, session.reportedBufferMs)
    }
}
