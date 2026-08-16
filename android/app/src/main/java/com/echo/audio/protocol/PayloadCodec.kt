package com.echo.audio.protocol

/**
 * The audio formats Echo can put on the wire.
 *
 * Each client is served exactly one of these, chosen at connect time from the
 * `codecs` query parameter (PROTOCOL.md §3.3). Modelling it as an enum rather
 * than a bare Int keeps the negotiation, the session, the registry and the
 * encoder from passing around magic numbers.
 */
enum class PayloadCodec(
    /** Value written into the packet header's `payloadType` field. */
    val wireValue: Int,
    /** Token used in the `codecs` query parameter and in `hello`. */
    val token: String,
) {
    PCM_S16LE(AudioPacket.PayloadType.PCM_S16LE, "pcm"),
    OPUS(AudioPacket.PayloadType.OPUS, "opus"),
    ;

    companion object {

        /** The format every server can produce and every client can play. */
        val DEFAULT: PayloadCodec = PCM_S16LE

        fun fromToken(token: String): PayloadCodec? =
            entries.firstOrNull { it.token.equals(token.trim(), ignoreCase = true) }

        /**
         * Picks the client's most-preferred codec that the server can serve.
         *
         * @param header raw `codecs` query value, e.g. `"opus,pcm"`. A null or
         *   blank value means the client predates negotiation and gets
         *   [DEFAULT].
         * @param available codecs this server can actually produce right now —
         *   which excludes Opus when the device has no Opus encoder.
         *
         * Preference order is the client's, not the server's: only the client
         * knows whether its Opus decoder is hardware-backed, and it is the side
         * that pays for a bad choice.
         */
        fun negotiate(header: String?, available: Set<PayloadCodec>): PayloadCodec {
            if (header.isNullOrBlank()) return DEFAULT

            val requested = header.split(',')
                .mapNotNull { fromToken(it) }

            return requested.firstOrNull { it in available }
                // The client asked only for things we cannot produce. Sending
                // PCM is better than refusing the connection: PCM is the
                // universal format, and `hello` tells the client what it is
                // actually getting.
                ?: DEFAULT
        }
    }
}
