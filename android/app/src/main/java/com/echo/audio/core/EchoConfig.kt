package com.echo.audio.core

/**
 * Compile-time configuration for the whole app.
 *
 * These values are duplicated in `shared/protocol/version.json`; that file is
 * the human-facing contract and this object is its Kotlin binding. Changing one
 * without the other is a bug.
 */
object EchoConfig {

    /** Port for both the HTTP client bundle and the WebSocket upgrade. */
    const val HTTP_PORT: Int = 8080

    /** WebSocket route that carries audio and control messages. */
    const val WEBSOCKET_PATH: String = "/audio"

    /**
     * 48 kHz is the native mixer rate on every modern Android device. Requesting
     * it verbatim avoids an implicit resample in the capture path, and it is
     * also the rate Chrome's AudioContext defaults to on macOS, so the sample
     * clock matches end to end with no conversion at either boundary.
     */
    const val SAMPLE_RATE_HZ: Int = 48_000

    /** Stereo. Playback capture delivers a downmix of all matched streams. */
    const val CHANNEL_COUNT: Int = 2

    const val BITS_PER_SAMPLE: Int = 16

    /**
     * Packet duration drives the latency floor. 20 ms is the sweet spot: short
     * enough that packetisation adds little delay, long enough that per-packet
     * WebSocket framing overhead (a few bytes on ~3.8 KB) stays negligible and
     * we send a manageable 50 packets/second rather than 200.
     */
    const val PACKET_DURATION_MS: Int = 20

    /** Audio frames (sample-pairs) per packet: 48000 * 0.020 = 960. */
    const val FRAMES_PER_PACKET: Int = SAMPLE_RATE_HZ * PACKET_DURATION_MS / 1000

    /** Bytes of PCM per packet: 960 frames * 2 channels * 2 bytes = 3840. */
    const val PCM_BYTES_PER_PACKET: Int = FRAMES_PER_PACKET * CHANNEL_COUNT * (BITS_PER_SAMPLE / 8)

    /**
     * Per-client outbound queue depth, in packets. 64 * 20 ms ≈ 1.3 s of slack —
     * enough to absorb a Wi-Fi hiccup, small enough that a wedged client cannot
     * accumulate an unbounded backlog. See PROTOCOL.md §5.
     */
    const val OUTBOUND_QUEUE_PACKETS: Int = 64

    /** How often the server pushes a `stats` control message. */
    const val STATS_INTERVAL_MS: Long = 1_000L

    /** Uncompressed wire bitrate: 48000 * 2ch * 16bit = 1.536 Mbps. */
    const val NOMINAL_BITRATE_BPS: Int = SAMPLE_RATE_HZ * CHANNEL_COUNT * BITS_PER_SAMPLE

    /**
     * Opus target bitrate. 128 kbps stereo is generally considered transparent
     * for music, and it is 12× less than raw PCM — which matters more for radio
     * power draw than for bandwidth on a home network.
     *
     * Note that 20 ms is already Opus's frame size, so switching to Opus does
     * not add a packetisation delay; it adds only the encoder's lookahead
     * (~6.5 ms) and the codec's own processing time.
     */
    const val OPUS_BITRATE_BPS: Int = 128_000

    /**
     * Bounds for a client-requested bitrate (PROTOCOL.md §4.2). Requests arrive
     * from the network and are clamped, never trusted: below ~24 kbps stereo
     * music is genuinely unpleasant, and above 256 kbps Opus gains nothing
     * audible while giving up the bandwidth saving that is the point.
     */
    const val OPUS_MIN_BITRATE_BPS: Int = 24_000
    const val OPUS_MAX_BITRATE_BPS: Int = 256_000

    /**
     * Smallest bitrate change worth acting on.
     *
     * Every change restarts `MediaCodec`, which costs a short gap in the audio,
     * so the encoder must not chase small movements. Clients running automatic
     * adaptation already quantise their requests, but this is the backstop that
     * matters when several listeners' requests interact — the minimum across
     * them can otherwise wobble by a few hundred bits per second indefinitely.
     */
    const val OPUS_BITRATE_CHANGE_THRESHOLD_BPS: Int = 8_000

    /** mDNS service type used for zero-configuration discovery. */
    const val NSD_SERVICE_TYPE: String = "_echo-audio._tcp."
    const val NSD_SERVICE_NAME: String = "Echo"
}
