package com.echo.audio.protocol

import com.echo.audio.core.EchoConfig
import org.json.JSONObject
import java.util.Base64

/**
 * JSON control-channel messages. See `shared/protocol/PROTOCOL.md` §4.
 *
 * These use `org.json`, which is part of the Android platform, rather than
 * kotlinx.serialization. The control channel is four small message types on a
 * cold path; a serialization plugin, its runtime dependency and its build-time
 * codegen would all be overhead for no benefit. The hot path — audio — carries
 * no JSON at all.
 */
object ControlMessage {

    /** Discriminator values shared with the browser client. */
    object Type {
        const val HELLO = "hello"
        const val STATS = "stats"
        const val PONG = "pong"
        const val BYE = "bye"
        const val PING = "ping"
        const val CLIENT_INFO = "clientInfo"
        const val SET_QUALITY = "setQuality"
    }

    /** Reasons accompanying a [Type.BYE]. */
    object ByeReason {
        const val STREAM_STOPPED = "stream-stopped"
        const val SERVER_SHUTDOWN = "server-shutdown"
        const val REPLACED = "replaced"
    }

    /**
     * Describes the stream a client is about to receive. Sent once, before any
     * audio frame, because the client cannot build its AudioContext graph until
     * it knows the sample rate.
     */
    fun hello(
        serverName: String,
        codec: PayloadCodec,
        /** RFC 7845 Identification Header; required for [PayloadCodec.OPUS]. */
        opusHead: ByteArray? = null,
    ): String = JSONObject()
        .put("type", Type.HELLO)
        .put("protocolVersion", AudioPacket.VERSION)
        .put("serverName", serverName)
        .put("payloadType", codec.wireValue)
        .put("codec", codec.token)
        .put("sampleRate", EchoConfig.SAMPLE_RATE_HZ)
        .put("channelCount", EchoConfig.CHANNEL_COUNT)
        .put("bitsPerSample", EchoConfig.BITS_PER_SAMPLE)
        .put("framesPerPacket", EchoConfig.FRAMES_PER_PACKET)
        .put("packetDurationMs", EchoConfig.PACKET_DURATION_MS)
        .put(
            "nominalBitrateBps",
            when (codec) {
                PayloadCodec.PCM_S16LE -> EchoConfig.NOMINAL_BITRATE_BPS
                PayloadCodec.OPUS -> EchoConfig.OPUS_BITRATE_BPS
            },
        )
        .apply {
            // Only meaningful for Opus, and omitted rather than sent as null so
            // a client can test for presence.
            if (codec == PayloadCodec.OPUS && opusHead != null) {
                // java.util.Base64, not android.util.Base64: the platform class
                // is a throwing stub in local unit tests, and this is on the
                // path ControlMessageTest exercises.
                put("opusHead", Base64.getEncoder().encodeToString(opusHead))
            }
        }
        .toString()

    fun stats(
        packetsSent: Long,
        bytesSent: Long,
        bitrateBps: Int,
        droppedPackets: Long,
        clientCount: Int,
        /** Effective encoder bitrate; null when nothing is encoding Opus. */
        opusBitrateBps: Int? = null,
    ): String = JSONObject()
        .put("type", Type.STATS)
        .put("packetsSent", packetsSent)
        .put("bytesSent", bytesSent)
        .put("bitrateBps", bitrateBps)
        .put("droppedPackets", droppedPackets)
        .put("clientCount", clientCount)
        .apply {
            // Omitted rather than zero, so a client can tell "PCM stream" from
            // "Opus at 0 kbps", which would be nonsense.
            if (opusBitrateBps != null) put("opusBitrateBps", opusBitrateBps)
        }
        .toString()

    /** Echoes the client's own clock back so it can compute RTT unambiguously. */
    fun pong(clientTimeMs: Long, serverTimeMs: Long): String = JSONObject()
        .put("type", Type.PONG)
        .put("clientTimeMs", clientTimeMs)
        .put("serverTimeMs", serverTimeMs)
        .toString()

    fun bye(reason: String): String = JSONObject()
        .put("type", Type.BYE)
        .put("reason", reason)
        .toString()

    /**
     * Parses an inbound client message.
     *
     * Returns [Inbound.Unknown] rather than throwing for unrecognised or
     * malformed input: per PROTOCOL.md §4 an unknown type must be ignored so a
     * newer client can talk to an older server.
     */
    fun parse(raw: String): Inbound = runCatching {
        val json = JSONObject(raw)
        when (json.optString("type")) {
            Type.PING -> Inbound.Ping(
                clientTimeMs = json.optLong("clientTimeMs"),
                // Absent on the first ping, before the client has an RTT sample.
                reportedLatencyMs = if (json.has("reportedLatencyMs")) {
                    json.optInt("reportedLatencyMs")
                } else {
                    null
                },
                bufferMs = if (json.has("bufferMs")) json.optInt("bufferMs") else null,
            )
            Type.CLIENT_INFO -> Inbound.ClientInfo(
                name = json.optString("name").ifBlank { null },
                userAgent = json.optString("userAgent").ifBlank { null },
            )
            Type.SET_QUALITY -> Inbound.SetQuality(
                preset = json.optString("preset").ifBlank { null },
                // Absent for PCM presets, which have no encoder to reconfigure.
                opusBitrateBps = if (json.has("opusBitrateBps")) {
                    json.optInt("opusBitrateBps")
                } else {
                    null
                },
            )
            else -> Inbound.Unknown
        }
    }.getOrDefault(Inbound.Unknown)

    /** Decoded client → server messages. */
    sealed interface Inbound {
        data class Ping(
            val clientTimeMs: Long,
            val reportedLatencyMs: Int?,
            val bufferMs: Int?,
        ) : Inbound
        data class ClientInfo(val name: String?, val userAgent: String?) : Inbound
        data class SetQuality(val preset: String?, val opusBitrateBps: Int?) : Inbound
        data object Unknown : Inbound
    }
}
