package com.echo.audio.net

import com.echo.audio.core.EchoConfig
import com.echo.audio.protocol.PayloadCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Tests the server half of quality presets (PROTOCOL.md §4.2).
 *
 * Two properties matter here and neither is obvious from reading the happy
 * path: a bitrate arriving off the network must be clamped before it reaches
 * `MediaCodec`, and when listeners disagree the *lowest* request has to win.
 */
class QualityRequestTest {

    private fun session(codec: PayloadCodec = PayloadCodec.OPUS) =
        ClientSession(id = 1, remoteAddress = "192.168.1.10", codec = codec)

    @Test
    fun `a request is recorded as sent when it is in range`() {
        val session = session()
        session.recordQualityRequest("resilient", 64_000)

        assertEquals("resilient", session.qualityPreset)
        assertEquals(64_000, session.requestedOpusBitrateBps)
    }

    @Test
    fun `an absurd bitrate is clamped, not trusted`() {
        // This value arrives from anything on the Wi-Fi network. Passing it
        // through would either fail to configure the encoder or produce a
        // stream nothing can decode.
        val tooHigh = session()
        tooHigh.recordQualityRequest("silly", Int.MAX_VALUE)
        assertEquals(EchoConfig.OPUS_MAX_BITRATE_BPS, tooHigh.requestedOpusBitrateBps)

        val tooLow = session()
        tooLow.recordQualityRequest("silly", 0)
        assertEquals(EchoConfig.OPUS_MIN_BITRATE_BPS, tooLow.requestedOpusBitrateBps)

        val negative = session()
        negative.recordQualityRequest("silly", -1)
        assertEquals(EchoConfig.OPUS_MIN_BITRATE_BPS, negative.requestedOpusBitrateBps)
    }

    @Test
    fun `a preset with no bitrate leaves the previous request intact`() {
        val session = session()
        session.recordQualityRequest("balanced", 128_000)
        session.recordQualityRequest("lossless", null)

        assertEquals("lossless", session.qualityPreset)
        assertEquals(128_000, session.requestedOpusBitrateBps)
    }

    @Test
    fun `no request means no opinion`() {
        assertNull(session().requestedOpusBitrateBps)
        assertNull(ClientRegistry().lowestRequestedOpusBitrate())
    }

    @Test
    fun `the lowest request across listeners wins`() {
        val registry = ClientRegistry()
        val modest = registry.register("192.168.1.10", PayloadCodec.OPUS) { }
        val greedy = registry.register("192.168.1.11", PayloadCodec.OPUS) { }

        greedy.recordQualityRequest("balanced", 128_000)
        modest.recordQualityRequest("resilient", 64_000)

        // Protecting the struggling listener costs the other a little fidelity;
        // the reverse would leave the struggling one broken.
        assertEquals(64_000, registry.lowestRequestedOpusBitrate())
    }

    @Test
    fun `PCM listeners do not influence the encoder`() {
        val registry = ClientRegistry()
        val opus = registry.register("192.168.1.10", PayloadCodec.OPUS) { }
        val pcm = registry.register("192.168.1.11", PayloadCodec.PCM_S16LE) { }

        opus.recordQualityRequest("balanced", 128_000)
        // A PCM client has no encoder to reconfigure, so even an extreme request
        // from one must not drag the Opus listeners down.
        pcm.recordQualityRequest("resilient", 24_000)

        assertEquals(128_000, registry.lowestRequestedOpusBitrate())
    }

    @Test
    fun `a departing listener stops constraining the others`() {
        val registry = ClientRegistry()
        val staying = registry.register("192.168.1.10", PayloadCodec.OPUS) { }
        val leaving = registry.register("192.168.1.11", PayloadCodec.OPUS) { }

        staying.recordQualityRequest("balanced", 128_000)
        leaving.recordQualityRequest("resilient", 64_000)
        assertEquals(64_000, registry.lowestRequestedOpusBitrate())

        registry.unregister(leaving)
        assertEquals(128_000, registry.lowestRequestedOpusBitrate())
    }

    @Test
    fun `the published snapshot carries the preset for the phone UI`() {
        val registry = ClientRegistry()
        val session = registry.register("192.168.1.10", PayloadCodec.OPUS) { }
        session.recordQualityRequest("resilient", 64_000)
        registry.publish()

        assertEquals("resilient", registry.clients.value.single().qualityPreset)
    }
}
