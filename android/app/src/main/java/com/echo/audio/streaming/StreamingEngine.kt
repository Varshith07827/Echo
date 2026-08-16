package com.echo.audio.streaming

import android.content.Context
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import com.echo.audio.audio.AudioCaptureException
import com.echo.audio.audio.AudioCaptureSource
import com.echo.audio.audio.OpusEncoder
import com.echo.audio.core.EchoConfig
import com.echo.audio.core.EchoLog
import com.echo.audio.net.ClientRegistry
import com.echo.audio.net.ConnectedClient
import com.echo.audio.net.EchoHttpServer
import com.echo.audio.net.NetworkAddresses
import com.echo.audio.net.NsdAdvertiser
import com.echo.audio.net.WebAssets
import com.echo.audio.protocol.AudioPacket
import com.echo.audio.protocol.ControlMessage
import com.echo.audio.protocol.PayloadCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.math.abs
import kotlin.math.max
import kotlin.time.Duration.Companion.milliseconds

/**
 * Owns the whole streaming pipeline: capture → encode → fan out, plus the
 * embedded server and its lifecycle.
 *
 * The engine is a process singleton held by [com.echo.audio.EchoApplication], not
 * by the service or the ViewModel. That is deliberate:
 *
 *  - The **service** is an Android lifecycle host. It exists to keep the process
 *    alive and own the MediaProjection foreground type; it should not also own
 *    audio state, because service restarts and rebinds would then churn it.
 *  - The **ViewModel** is destroyed and recreated across configuration changes
 *    and process-death restores, but the stream must survive both.
 *
 * With the engine outside both, the service and the UI are thin observers of one
 * authoritative state, and no Binder or IPC plumbing is needed.
 */
class StreamingEngine(
    private val appContext: Context,
    private val serverName: String,
    private val captureSourceFactory: (MediaProjection) -> AudioCaptureSource,
) {

    private companion object {
        const val TAG = "Engine"
        const val WAKE_LOCK_TAG = "Echo:streaming"

        /**
         * The waveform is a mood indicator, not a meter. Sampling one packet in
         * four (≈12 Hz) is plenty for a smooth animation and keeps the level
         * calculation off three quarters of the audio packets.
         */
        const val LEVEL_SAMPLE_EVERY_N_PACKETS = 4
    }

    /**
     * Default dispatcher, not IO: this scope runs the encode/fan-out loop, which
     * is CPU-bound and must not queue behind blocking IO work. The capture flow
     * moves itself to IO internally via `flowOn`.
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val registry = ClientRegistry()
    private val nsd = NsdAdvertiser(appContext)
    private val webAssets = WebAssets(appContext.assets)

    private val server = EchoHttpServer(
        webAssets = webAssets,
        registry = registry,
        serverName = serverName,
        onClientsChanged = registry::publish,
        availableCodecs = ::availableCodecs,
        opusHead = { opusEncoder?.opusHead },
    )

    private val _state = MutableStateFlow(StreamingState())
    val state: StateFlow<StreamingState> = _state.asStateFlow()

    /** Connected browsers, surfaced straight from the registry. */
    val clients: StateFlow<List<ConnectedClient>> = registry.clients

    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var captureJob: Job? = null
    private var statsJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /**
     * Non-null only while an Opus encoder is running. Started at stream start
     * (not lazily on the first Opus client) because `hello` must carry the
     * OpusHead, and that only exists once the encoder has been primed.
     */
    private var opusEncoder: OpusEncoder? = null

    /**
     * Bitrate the encoder should be running at, recomputed once per second by
     * the stats loop and applied by the capture loop at a packet boundary.
     *
     * The indirection exists because `MediaCodec` is not safe to reconfigure
     * from an arbitrary thread, and `setQuality` arrives on a Ktor connection
     * coroutine. Routing the request through a volatile field means the codec
     * is only ever touched by the coroutine that owns it — and it debounces a
     * burst of requests into at most one restart per second for free.
     */
    @Volatile
    private var desiredOpusBitrateBps: Int = EchoConfig.OPUS_BITRATE_BPS

    /**
     * Codecs clients may negotiate. Opus drops out of the set if the device has
     * no encoder, or if the platform reclaims the codec mid-stream — in which
     * case new clients transparently get PCM instead.
     */
    private fun availableCodecs(): Set<PayloadCodec> = buildSet {
        add(PayloadCodec.PCM_S16LE)
        if (opusEncoder?.isRunning == true) add(PayloadCodec.OPUS)
    }

    /** Called when the platform tears down the projection on its own. */
    var onProjectionRevoked: (() -> Unit)? = null

    // ------------------------------------------------------------- lifecycle

    /**
     * Starts the server and capture. Safe to call twice; the second call is a
     * no-op while a stream is live.
     *
     * Failures land in [StreamingState.status] as [StreamingStatus.Failed]
     * rather than throwing, because every caller is a UI or service callback
     * with no better recovery than displaying the message.
     */
    fun start(mediaProjection: MediaProjection) {
        if (_state.value.isStreaming || _state.value.isBusy) {
            EchoLog.i(TAG, "start() ignored; already ${_state.value.status}")
            return
        }
        _state.update { it.copy(status = StreamingStatus.Starting) }

        val address = NetworkAddresses.findLocalIPv4()
        if (address == null) {
            fail("Not connected to a Wi-Fi network. Join the same network as your Mac and try again.")
            return
        }

        try {
            server.start()
        } catch (error: Exception) {
            EchoLog.e(TAG, "Server failed to bind", error)
            fail("Port ${EchoConfig.HTTP_PORT} is already in use. Close the other app using it and try again.")
            return
        }

        projection = mediaProjection
        // Android 14+ requires a callback to be registered before the projection
        // is used. It is also how we learn the user revoked consent from the
        // system UI, or that another app took over the projection.
        projectionCallback = object : MediaProjection.Callback() {
            override fun onStop() {
                EchoLog.i(TAG, "MediaProjection stopped by the system or the user")
                onProjectionRevoked?.invoke()
            }
        }.also { mediaProjection.registerCallback(it, Handler(Looper.getMainLooper())) }

        // Started before the server accepts connections so that the very first
        // `hello` can already advertise Opus and carry its header.
        startOpusEncoderIfSupported()

        nsd.register()
        acquireWakeLock()

        val startedAtMs = System.currentTimeMillis()
        _state.update {
            it.copy(
                status = StreamingStatus.Streaming,
                ipAddress = address,
                port = EchoConfig.HTTP_PORT,
                packetsSent = 0,
                bytesSent = 0,
                bitrateBps = 0,
                droppedPackets = 0,
                uptimeMs = 0,
                outputLevel = 0f,
            )
        }

        captureJob = scope.launch { runCaptureLoop(mediaProjection, startedAtMs) }
        statsJob = scope.launch { runStatsLoop(startedAtMs) }

        EchoLog.i(TAG, "Streaming started on http://$address:${EchoConfig.HTTP_PORT}")
    }

    /**
     * Stops capture, tells clients why, and releases every system resource.
     *
     * Blocking briefly on the capture job is intentional: `AudioRecord.release()`
     * runs in that job's `finally` block, and returning before it completes
     * would leave the recorder — and the system's privacy indicator — alive past
     * the point the user asked it to stop.
     */
    fun stop(reason: String = ControlMessage.ByeReason.STREAM_STOPPED) {
        if (_state.value.status is StreamingStatus.Idle) return
        EchoLog.i(TAG, "Stopping ($reason)")

        registry.broadcastBye(reason)

        statsJob?.cancel()
        statsJob = null

        runBlocking { captureJob?.cancelAndJoin() }
        captureJob = null

        projectionCallback?.let { callback ->
            runCatching { projection?.unregisterCallback(callback) }
        }
        projectionCallback = null
        runCatching { projection?.stop() }
        projection = null

        nsd.unregister()
        server.stop()
        opusEncoder?.close()
        opusEncoder = null
        releaseWakeLock()

        _state.update {
            StreamingState(
                status = StreamingStatus.Idle,
                ipAddress = it.ipAddress,
                port = it.port,
            )
        }
    }

    /** Tears the engine down for good; used when the process is going away. */
    fun shutdown() {
        stop(ControlMessage.ByeReason.SERVER_SHUTDOWN)
        scope.cancel()
    }

    // ------------------------------------------------------------ hot path

    /**
     * The audio hot path: read a packet, stamp it, hand it to every client.
     *
     * Encoding is a header write plus one array copy, and fan-out never
     * suspends, so this loop's period is governed entirely by how fast
     * AudioRecord produces packets — which is exactly what we want, since that
     * is the real audio clock.
     */
    private suspend fun runCaptureLoop(mediaProjection: MediaProjection, startedAtMs: Long) {
        // Per-codec sequence numbers. The Opus encoder emits on its own
        // schedule, so the two streams are not packet-aligned and cannot share
        // a counter — see PROTOCOL.md §3.2.
        var pcmSequence = 0
        var opusSequence = 0
        var captured = 0L
        var packets = 0L
        var bytes = 0L

        try {
            captureSourceFactory(mediaProjection).capture().collect { pcm ->
                val elapsedMs = System.currentTimeMillis() - startedAtMs

                // Each branch is skipped entirely when nobody is listening on
                // that codec, so a stream with only Opus listeners never pays
                // to build PCM frames, and vice versa.
                if (registry.hasClientsFor(PayloadCodec.PCM_S16LE)) {
                    val frame = AudioPacket.encode(
                        payload = pcm,
                        payloadLength = pcm.size,
                        sequence = pcmSequence++,
                        timestampMs = elapsedMs.toInt(),
                        payloadType = PayloadCodec.PCM_S16LE.wireValue,
                    )
                    registry.broadcastAudio(PayloadCodec.PCM_S16LE, frame)
                    packets++
                    bytes += frame.size
                }

                val encoder = opusEncoder
                if (encoder != null && registry.hasClientsFor(PayloadCodec.OPUS)) {
                    // Applied here, between packets, because this is the only
                    // coroutine allowed to touch the codec. Small movements are
                    // ignored: a restart costs an audible gap, so it must be
                    // worth making.
                    val drift = abs(encoder.currentBitrateBps - desiredOpusBitrateBps)
                    if (drift >= EchoConfig.OPUS_BITRATE_CHANGE_THRESHOLD_BPS) {
                        encoder.changeBitrate(desiredOpusBitrateBps)
                    }

                    // The encoder's own presentation timestamp is passed back to
                    // us, so a packet that emerges late still carries the time of
                    // the audio it actually contains rather than the time it was
                    // emitted.
                    encoder.encode(pcm, elapsedMs * 1_000) { opusPayload, presentationTimeUs ->
                        val frame = AudioPacket.encode(
                            payload = opusPayload,
                            payloadLength = opusPayload.size,
                            sequence = opusSequence++,
                            timestampMs = (presentationTimeUs / 1_000).toInt(),
                            payloadType = PayloadCodec.OPUS.wireValue,
                        )
                        registry.broadcastAudio(PayloadCodec.OPUS, frame)
                        packets++
                        bytes += frame.size
                    }
                }

                captured++
                val level = if (captured % LEVEL_SAMPLE_EVERY_N_PACKETS == 0L) peakLevel(pcm) else null
                _state.update { current ->
                    current.copy(
                        packetsSent = packets,
                        bytesSent = bytes,
                        outputLevel = level ?: current.outputLevel,
                    )
                }
            }
        } catch (_: CancellationException) {
            // Normal stop.
        } catch (error: AudioCaptureException) {
            EchoLog.e(TAG, "Capture failed", error)
            fail("Audio capture stopped: ${error.message}")
        } catch (error: Exception) {
            EchoLog.e(TAG, "Unexpected capture failure", error)
            fail("Audio capture stopped unexpectedly.")
        }
    }

    /** Pushes a `stats` control message and refreshes derived UI counters. */
    private suspend fun runStatsLoop(startedAtMs: Long) {
        var lastBytes = 0L
        var lastTickMs = System.currentTimeMillis()

        while (true) {
            delay(EchoConfig.STATS_INTERVAL_MS.milliseconds)

            val now = System.currentTimeMillis()
            val snapshot = _state.value
            val elapsedMs = max(1L, now - lastTickMs)

            // Measured, not nominal: this reflects what actually left the device,
            // so a struggling client shows up as a visible bitrate dip.
            val bitrate = ((snapshot.bytesSent - lastBytes) * 8 * 1000 / elapsedMs).toInt()
            lastBytes = snapshot.bytesSent
            lastTickMs = now

            // Recomputed here rather than on every setQuality message: a
            // once-per-second cadence debounces a burst of requests into at
            // most one encoder restart.
            desiredOpusBitrateBps =
                registry.lowestRequestedOpusBitrate() ?: EchoConfig.OPUS_BITRATE_BPS

            val dropped = registry.totalDroppedPackets()
            val effectiveOpusBitrate = opusEncoder?.takeIf { it.isRunning }?.currentBitrateBps

            _state.update {
                it.copy(
                    bitrateBps = bitrate,
                    droppedPackets = dropped,
                    uptimeMs = now - startedAtMs,
                    opusBitrateBps = effectiveOpusBitrate,
                )
            }

            registry.broadcastControl(
                ControlMessage.stats(
                    packetsSent = snapshot.packetsSent,
                    bytesSent = snapshot.bytesSent,
                    bitrateBps = bitrate,
                    droppedPackets = dropped,
                    clientCount = registry.clientCount,
                    opusBitrateBps = effectiveOpusBitrate,
                ),
            )
        }
    }

    /**
     * Peak absolute amplitude of a packet, normalised to 0f..1f.
     *
     * Reads every 16th frame rather than all 960. The waveform only needs the
     * envelope, and a peak this coarse is visually indistinguishable from an
     * exact one while costing a sixteenth as much on the audio thread.
     */
    private fun peakLevel(pcm: ByteArray): Float {
        var peak = 0
        var i = 0
        val strideBytes = 16 * EchoConfig.CHANNEL_COUNT * 2
        while (i + 1 < pcm.size) {
            // PCM_S16LE: low byte first.
            val sample = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
            peak = max(peak, abs(sample))
            i += strideBytes
        }
        return (peak / Short.MAX_VALUE.toFloat()).coerceIn(0f, 1f)
    }

    // ------------------------------------------------------------- internals

    /**
     * Brings up the Opus encoder, tolerating its absence.
     *
     * Failure here is not a streaming failure: PCM always works, and a device
     * without an Opus encoder should stream rather than refuse. The engine
     * simply stops advertising Opus, and clients negotiate PCM instead.
     */
    private fun startOpusEncoderIfSupported() {
        if (!OpusEncoder.isSupported()) {
            EchoLog.i(TAG, "No Opus encoder on this device; serving PCM only")
            return
        }

        val encoder = OpusEncoder()
        opusEncoder = if (encoder.start()) {
            encoder
        } else {
            encoder.close()
            null
        }
    }

    private fun fail(message: String) {
        _state.update { it.copy(status = StreamingStatus.Failed(message)) }
        nsd.unregister()
        server.stop()
        releaseWakeLock()
    }

    /**
     * A partial wake lock keeps the CPU running with the screen off. Without it
     * the capture loop is throttled during doze and the stream stutters as soon
     * as the phone is put down — the single most common way a stream degrades.
     */
    @android.annotation.SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock != null) return
        // No timeout: a listening session has no predictable duration, and the
        // lock's real bound is the foreground service, which the user can end
        // from the notification at any time. It is released in stop().
        val power = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        wakeLock = null
    }
}
