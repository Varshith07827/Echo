package com.echo.audio.audio

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import com.echo.audio.core.EchoConfig
import com.echo.audio.core.EchoLog
import java.io.Closeable
import java.nio.ByteBuffer

/**
 * Encodes captured PCM to Opus using the platform's `MediaCodec`.
 *
 * `MediaCodec` is used rather than bundling libopus because the codec is already
 * on every device, is hardware-accelerated on Snapdragon, and adds nothing to
 * the APK. The cost is that availability is a runtime question rather than a
 * compile-time one — not every Android build ships an Opus *encoder*, even
 * though all of them ship a decoder — so [isSupported] is a real check and the
 * caller must be prepared to fall back to PCM.
 *
 * The codec is driven synchronously. Asynchronous mode would mean a callback on
 * another thread and a queue to get packets back onto the streaming coroutine,
 * to solve a scheduling problem that does not exist here: input arrives every
 * 20 ms and output is 1:1 with input, so a feed-then-drain call with a zero
 * timeout never blocks meaningfully.
 */
class OpusEncoder(
    private val sampleRate: Int = EchoConfig.SAMPLE_RATE_HZ,
    private val channelCount: Int = EchoConfig.CHANNEL_COUNT,
    private val bitrateBps: Int = EchoConfig.OPUS_BITRATE_BPS,
) : Closeable {

    companion object {
        private const val TAG = "Opus"
        private const val MIME = MediaFormat.MIMETYPE_AUDIO_OPUS

        /**
         * Input dequeue timeout. Small but non-zero: the encoder is normally
         * ready instantly, and waiting a moment is cheaper than dropping a
         * packet inside our 20 ms budget.
         */
        private const val INPUT_TIMEOUT_US = 2_000L


        /** Whether this device can encode Opus at all. */
        fun isSupported(): Boolean = runCatching {
            val format = MediaFormat.createAudioFormat(
                MIME,
                EchoConfig.SAMPLE_RATE_HZ,
                EchoConfig.CHANNEL_COUNT,
            )
            MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format) != null
        }.getOrElse {
            EchoLog.w(TAG, "Encoder capability check failed; assuming unavailable", it)
            false
        }
    }

    private var codec: MediaCodec? = null
    private val bufferInfo = MediaCodec.BufferInfo()

    /** Bitrate the running encoder was configured with. */
    @Volatile
    var currentBitrateBps: Int = bitrateBps
        private set

    /**
     * The RFC 7845 Identification Header, available once the encoder has been
     * primed. Sent to clients in `hello` so their decoder knows the channel
     * mapping and can discard the encoder's priming samples.
     */
    @Volatile
    var opusHead: ByteArray? = null
        private set

    val isRunning: Boolean get() = codec != null

    /**
     * Starts the encoder and primes it with one packet of silence.
     *
     * Priming is not optional: [opusHead] only exists once the codec has
     * produced its configuration output, and `hello` needs it *before* the
     * first client connects. Feeding 20 ms of silence and discarding the result
     * is the cheapest way to get there.
     *
     * @return true if the encoder is ready; false if this device cannot encode
     *   Opus, in which case the caller should serve PCM.
     */
    fun start(): Boolean {
        if (codec != null) return true

        return runCatching {
            val format = MediaFormat.createAudioFormat(MIME, sampleRate, channelCount).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, currentBitrateBps)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, EchoConfig.PCM_BYTES_PER_PACKET)
            }

            val encoder = MediaCodec.createEncoderByType(MIME)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            codec = encoder

            primeForCodecConfig()

            if (opusHead == null) {
                // Not fatal — a decoder can run without the header, it just
                // cannot skip the priming samples. Worth a warning, not a
                // failure.
                EchoLog.w(TAG, "Encoder produced no OpusHead; clients will decode without pre-skip")
            }
            EchoLog.i(TAG, "Opus encoder started at $bitrateBps bps")
            true
        }.getOrElse { error ->
            EchoLog.w(TAG, "Could not start the Opus encoder; falling back to PCM", error)
            close()
            false
        }
    }

    /**
     * Feeds one PCM packet and emits whatever the encoder has ready.
     *
     * [onPacket] may be invoked zero, one, or more times per call: the encoder
     * buffers internally, so output does not line up one-for-one with input at
     * the start of a stream. The timestamp passed back is the encoder's own,
     * not the caller's, so a delayed packet still carries the time of the audio
     * it actually contains.
     */
    fun encode(pcm: ByteArray, presentationTimeUs: Long, onPacket: (ByteArray, Long) -> Unit) {
        val encoder = codec ?: return

        try {
            queueInput(encoder, pcm, presentationTimeUs)
            drainOutput(encoder, onPacket)
        } catch (error: IllegalStateException) {
            // The codec has died — usually because the device reclaimed it.
            // Shut it down so the engine falls back to PCM rather than throwing
            // once per packet for the rest of the stream.
            EchoLog.e(TAG, "Opus encoder failed; disabling it for this stream", error)
            close()
        }
    }

    /**
     * Changes the encoder's bitrate, restarting the codec.
     *
     * `MediaCodec.setParameters` can adjust bitrate live, but only for video
     * encoders — the audio equivalent is not part of the API contract and
     * silently does nothing on many devices. Restarting through
     * stop → configure → start is the documented reuse path and is what
     * actually works everywhere.
     *
     * Existing clients do **not** need to reconfigure their decoders. Opus
     * bitrate is a per-packet property, and the OpusHead only describes channel
     * mapping and pre-skip, neither of which changes here. The cost is a gap of
     * a few packets, which listeners' jitter buffers largely absorb.
     *
     * @return true if the encoder is running at [newBitrateBps] afterwards.
     */
    fun changeBitrate(newBitrateBps: Int): Boolean {
        if (newBitrateBps == currentBitrateBps) return true

        val encoder = codec
        currentBitrateBps = newBitrateBps

        if (encoder == null) {
            // Not running; the new value applies when it next starts.
            return false
        }

        return runCatching {
            encoder.stop()
            val format = MediaFormat.createAudioFormat(MIME, sampleRate, channelCount).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, newBitrateBps)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, EchoConfig.PCM_BYTES_PER_PACKET)
            }
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            EchoLog.i(TAG, "Opus bitrate changed to $newBitrateBps bps")
            true
        }.getOrElse { error ->
            // A failed reconfigure leaves the codec in an undefined state, so it
            // is torn down rather than used. The engine sees isRunning go false,
            // stops advertising Opus, and new clients get PCM.
            EchoLog.e(TAG, "Bitrate change failed; disabling the Opus encoder", error)
            close()
            false
        }
    }

    override fun close() {
        val encoder = codec ?: return
        codec = null
        runCatching { encoder.stop() }
            .onFailure { EchoLog.w(TAG, "Ignoring error while stopping the encoder", it) }
        runCatching { encoder.release() }
        EchoLog.i(TAG, "Opus encoder released")
    }

    // -------------------------------------------------------------- internals

    private fun queueInput(encoder: MediaCodec, pcm: ByteArray, presentationTimeUs: Long) {
        val index = encoder.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (index < 0) {
            // No input buffer free. Dropping is correct for live audio: waiting
            // would push the whole capture loop behind real time.
            EchoLog.d(TAG) { "No input buffer available; dropping a packet" }
            return
        }

        val buffer = encoder.getInputBuffer(index) ?: return
        buffer.clear()
        buffer.put(pcm)
        encoder.queueInputBuffer(index, 0, pcm.size, presentationTimeUs, 0)
    }

    private fun drainOutput(encoder: MediaCodec, onPacket: (ByteArray, Long) -> Unit) {
        while (true) {
            // Zero timeout: take what is ready and return. Anything not ready
            // yet will be collected on the next packet's call.
            val index = encoder.dequeueOutputBuffer(bufferInfo, 0)

            when {
                index >= 0 -> {
                    val buffer = encoder.getOutputBuffer(index)
                    if (buffer != null) handleOutput(buffer, onPacket)
                    encoder.releaseOutputBuffer(index, false)
                }

                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> captureCodecConfig(encoder.outputFormat)

                // INFO_TRY_AGAIN_LATER and INFO_OUTPUT_BUFFERS_CHANGED both mean
                // "nothing more for now".
                else -> return
            }
        }
    }

    private fun handleOutput(buffer: ByteBuffer, onPacket: (ByteArray, Long) -> Unit) {
        val isConfig = bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0

        if (isConfig) {
            // Some encoders deliver the header here rather than through the
            // output format. The first config buffer is the OpusHead; the ones
            // that follow are pre-skip and seek pre-roll, which a live stream
            // does not need.
            if (opusHead == null && bufferInfo.size > 0) {
                opusHead = OpusCodecConfig.extractOpusHead(buffer.copyRange(bufferInfo.offset, bufferInfo.size))
            }
            return
        }

        if (bufferInfo.size <= 0) return
        onPacket(
            buffer.copyRange(bufferInfo.offset, bufferInfo.size),
            bufferInfo.presentationTimeUs,
        )
    }

    private fun captureCodecConfig(format: MediaFormat) {
        if (opusHead != null) return
        val csd = runCatching { format.getByteBuffer("csd-0") }.getOrNull() ?: return
        opusHead = OpusCodecConfig.extractOpusHead(csd.copyRange(csd.position(), csd.remaining()))
    }

    /** Feeds silence until the encoder yields its configuration data. */
    private fun primeForCodecConfig() {
        val encoder = codec ?: return
        val silence = ByteArray(EchoConfig.PCM_BYTES_PER_PACKET)

        // A handful of attempts is ample; the header appears on the first or
        // second. The bound exists so a misbehaving encoder cannot spin here.
        repeat(4) {
            if (opusHead != null) return
            queueInput(encoder, silence, 0L)
            // Priming output is 20 ms of encoded silence with no listeners yet,
            // so it is discarded rather than sent.
            drainOutput(encoder) { _, _ -> }
        }
    }

    private fun ByteBuffer.copyRange(offset: Int, length: Int): ByteArray {
        val bytes = ByteArray(length)
        val duplicate = duplicate()
        duplicate.position(offset)
        duplicate.get(bytes, 0, length)
        return bytes
    }


}
