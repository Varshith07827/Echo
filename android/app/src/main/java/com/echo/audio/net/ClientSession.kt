package com.echo.audio.net

import com.echo.audio.core.EchoConfig
import com.echo.audio.protocol.PayloadCodec
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicLong

/** A frame queued for delivery to one client. */
sealed interface OutboundFrame {
    /** An encoded audio packet. Droppable under back-pressure. */
    class Audio(val bytes: ByteArray) : OutboundFrame

    /** A JSON control message. Never dropped while the queue has room. */
    class Control(val json: String) : OutboundFrame
}

/**
 * One connected browser.
 *
 * Each session owns a bounded outbound queue so that a slow or stalled client
 * degrades only its own stream. The capture loop enqueues without ever
 * suspending — audio capture that blocks on the network would drop samples at
 * the source and corrupt every listener's stream, not just the slow one.
 */
class ClientSession(
    val id: Long,
    val remoteAddress: String,
    /**
     * The format this client is served, fixed at connect time by negotiation
     * (PROTOCOL.md §3.3). It never changes mid-session: the client configured
     * its decoder from `hello` and cannot re-read a format it has already
     * committed to.
     */
    val codec: PayloadCodec = PayloadCodec.DEFAULT,
) {

    /**
     * Buffered rather than rendezvous so a brief network stall does not
     * immediately stall the writer, and bounded so a wedged client cannot grow
     * the queue without limit. Overflow policy is applied by hand in
     * [enqueueAudio] because [Channel] cannot report how many items it dropped.
     */
    private val outbound = Channel<OutboundFrame>(capacity = EchoConfig.OUTBOUND_QUEUE_PACKETS)

    private val dropped = AtomicLong(0)

    /** Friendly name from `clientInfo`, falling back to the peer address. */
    @Volatile
    var displayName: String = remoteAddress
        private set

    /** Latency the client last reported, in ms; `null` until its first ping. */
    @Volatile
    var reportedLatencyMs: Int? = null
        private set

    /** Client-side jitter buffer depth in ms, as last reported. */
    @Volatile
    var reportedBufferMs: Int? = null
        private set

    /** Opus bitrate this client asked for, or null if it never asked. */
    @Volatile
    var requestedOpusBitrateBps: Int? = null
        private set

    /** Preset label the client reported, for the phone's display. */
    @Volatile
    var qualityPreset: String? = null
        private set

    /**
     * Records a `setQuality` request.
     *
     * The bitrate is clamped rather than trusted: it arrives from the network,
     * and an out-of-range value would either make the encoder fail to configure
     * or produce a stream nothing can play.
     */
    fun recordQualityRequest(preset: String?, opusBitrateBps: Int?) {
        if (!preset.isNullOrBlank()) qualityPreset = preset
        if (opusBitrateBps != null) {
            requestedOpusBitrateBps = opusBitrateBps.coerceIn(
                EchoConfig.OPUS_MIN_BITRATE_BPS,
                EchoConfig.OPUS_MAX_BITRATE_BPS,
            )
        }
    }

    val droppedPackets: Long get() = dropped.get()

    /** Frames awaiting delivery, for the writer coroutine to consume. */
    val outboundFrames: Channel<OutboundFrame> get() = outbound

    fun describeAs(name: String?) {
        if (!name.isNullOrBlank()) displayName = name
    }

    fun recordClientReport(latencyMs: Int?, bufferMs: Int?) {
        latencyMs?.let { reportedLatencyMs = it }
        bufferMs?.let { reportedBufferMs = it }
    }

    /**
     * Queues an audio packet, discarding the oldest queued packet if the queue
     * is already full.
     *
     * Dropping the head rather than the tail keeps the stream anchored to live
     * audio: the packet at the head is the one the listener is furthest behind
     * on, so discarding it lets playback catch up instead of accumulating an
     * ever-growing delay. See PROTOCOL.md §5.
     */
    fun enqueueAudio(frame: ByteArray) {
        val item = OutboundFrame.Audio(frame)
        if (outbound.trySend(item).isSuccess) return

        // Steal the head to make room. Racing the writer here is harmless: if it
        // wins, the queue drains and our retry succeeds anyway.
        val evicted = outbound.tryReceive().getOrNull()
        if (evicted is OutboundFrame.Audio) dropped.incrementAndGet()

        if (outbound.trySend(item).isFailure) dropped.incrementAndGet()
    }

    /**
     * Queues a control message. Returns false only if the channel is closed,
     * which means the session is already ending.
     */
    fun enqueueControl(json: String): Boolean =
        outbound.trySend(OutboundFrame.Control(json)).isSuccess

    /** Releases the queue; the writer coroutine observes this and finishes. */
    fun close() {
        outbound.close()
    }
}
