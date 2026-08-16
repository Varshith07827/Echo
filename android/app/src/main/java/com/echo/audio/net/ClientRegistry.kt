package com.echo.audio.net

import com.echo.audio.core.EchoLog
import com.echo.audio.protocol.ControlMessage
import com.echo.audio.protocol.PayloadCodec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Immutable snapshot of a connected client, for the UI to render. */
data class ConnectedClient(
    val id: Long,
    val displayName: String,
    val remoteAddress: String,
    val codec: PayloadCodec,
    val qualityPreset: String?,
    val latencyMs: Int?,
    val bufferMs: Int?,
    val droppedPackets: Long,
)

/**
 * Tracks every connected browser and fans audio out to all of them.
 *
 * Sessions are held in a [ConcurrentHashMap] because they are added and removed
 * from Ktor's per-connection coroutines while the capture loop iterates them at
 * 50 Hz. A lock around the broadcast path would put the capture loop behind
 * connection churn; a concurrent map lets the fan-out proceed lock-free.
 */
class ClientRegistry {

    private companion object {
        const val TAG = "Clients"
    }

    private val sessions = ConcurrentHashMap<Long, ClientSession>()
    private val nextId = AtomicLong(1)

    private val _clients = MutableStateFlow<List<ConnectedClient>>(emptyList())

    /** Observable client list, for the phone UI. */
    val clients: StateFlow<List<ConnectedClient>> = _clients.asStateFlow()

    val clientCount: Int get() = sessions.size

    /**
     * Creates a session and makes it visible to broadcasts.
     *
     * [prelude] runs on the new session *before* it joins the map. That
     * ordering is what guarantees the `hello` message reaches the client ahead
     * of any audio packet: if the session were published first, a broadcast
     * from the capture loop could slip into its queue in between.
     */
    fun register(
        remoteAddress: String,
        codec: PayloadCodec,
        prelude: (ClientSession) -> Unit,
    ): ClientSession {
        val session = ClientSession(nextId.getAndIncrement(), remoteAddress, codec)
        prelude(session)
        sessions[session.id] = session
        EchoLog.i(TAG, "Client connected: $remoteAddress (now ${sessions.size})")
        publish()
        return session
    }

    fun unregister(session: ClientSession) {
        sessions.remove(session.id)
        session.close()
        EchoLog.i(TAG, "Client disconnected: ${session.remoteAddress} (now ${sessions.size})")
        publish()
    }

    /**
     * Fans one encoded audio packet out to every client using [codec]. Never
     * suspends.
     *
     * Clients on other codecs are skipped rather than sent a format they cannot
     * decode, which is what lets a PCM listener and an Opus listener share one
     * capture session.
     */
    fun broadcastAudio(codec: PayloadCodec, frame: ByteArray) {
        // The same immutable frame is shared by every client on this codec;
        // nothing mutates it after encoding, so a copy per client would be
        // pure waste.
        sessions.values.forEach { session ->
            if (session.codec == codec) session.enqueueAudio(frame)
        }
    }

    /**
     * Whether any client is listening in [codec].
     *
     * The engine checks this before doing a codec's work, so a stream with only
     * Opus listeners never pays to build PCM frames, and vice versa.
     */
    fun hasClientsFor(codec: PayloadCodec): Boolean =
        sessions.values.any { it.codec == codec }

    fun broadcastControl(json: String) {
        sessions.values.forEach { it.enqueueControl(json) }
    }

    /** Tells every client the stream is ending, so they skip reconnect backoff. */
    fun broadcastBye(reason: String) {
        broadcastControl(ControlMessage.bye(reason))
    }

    /** Total packets dropped across all clients, for the stats message. */
    fun totalDroppedPackets(): Long = sessions.values.sumOf { it.droppedPackets }

    /**
     * The lowest Opus bitrate any listener has asked for, or null if none has.
     *
     * Lowest rather than highest, because the encoder is shared: a listener
     * asking for less is usually one that is struggling, and protecting it
     * costs the others only a little fidelity. See PROTOCOL.md §4.2.
     */
    fun lowestRequestedOpusBitrate(): Int? = sessions.values
        .asSequence()
        .filter { it.codec == PayloadCodec.OPUS }
        .mapNotNull { it.requestedOpusBitrateBps }
        .minOrNull()

    /** Republishes the snapshot after a session's mutable fields change. */
    fun publish() {
        _clients.value = sessions.values
            .sortedBy { it.id }
            .map { session ->
                ConnectedClient(
                    id = session.id,
                    displayName = session.displayName,
                    remoteAddress = session.remoteAddress,
                    codec = session.codec,
                    qualityPreset = session.qualityPreset,
                    latencyMs = session.reportedLatencyMs,
                    bufferMs = session.reportedBufferMs,
                    droppedPackets = session.droppedPackets,
                )
            }
    }

    /** Drops every session, used when the server shuts down. */
    fun clear() {
        sessions.values.forEach { it.close() }
        sessions.clear()
        publish()
    }
}
