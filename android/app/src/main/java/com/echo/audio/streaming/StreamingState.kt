package com.echo.audio.streaming

import com.echo.audio.core.EchoConfig

/** Lifecycle of the stream, as a closed set the UI can exhaustively render. */
sealed interface StreamingStatus {
    /** Nothing running. The server is not bound and no audio is captured. */
    data object Idle : StreamingStatus

    /** Consent granted; server binding and capture starting. */
    data object Starting : StreamingStatus

    /** Server bound and audio flowing. */
    data object Streaming : StreamingStatus

    /** Terminal failure. [message] is already user-facing. */
    data class Failed(val message: String) : StreamingStatus
}

/**
 * Everything the phone UI renders, in one immutable snapshot.
 *
 * A single state object rather than a bag of independent flows means the UI can
 * never observe a torn combination — such as "streaming" with a stale IP from
 * the previous session.
 */
data class StreamingState(
    val status: StreamingStatus = StreamingStatus.Idle,
    val ipAddress: String? = null,
    val port: Int = EchoConfig.HTTP_PORT,
    val packetsSent: Long = 0,
    val bytesSent: Long = 0,
    val bitrateBps: Int = 0,
    val droppedPackets: Long = 0,
    val uptimeMs: Long = 0,
    /** Effective Opus encoder bitrate, or null when nothing is encoding Opus. */
    val opusBitrateBps: Int? = null,
    /** Peak absolute amplitude of the most recent packet, 0f..1f, for the waveform. */
    val outputLevel: Float = 0f,
) {
    val isStreaming: Boolean get() = status is StreamingStatus.Streaming
    val isBusy: Boolean get() = status is StreamingStatus.Starting

    /** `http://192.168.1.42:8080` — what the QR code encodes. */
    val httpUrl: String? get() = ipAddress?.let { "http://$it:$port" }
}
