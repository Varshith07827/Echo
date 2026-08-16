package com.echo.audio.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Process
import com.echo.audio.core.EchoConfig
import com.echo.audio.core.EchoLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlin.coroutines.coroutineContext

/**
 * Captures the audio other apps are playing, using Android 10's
 * AudioPlaybackCapture API driven by a live [MediaProjection] token.
 *
 * Only apps that allow capture are included. An app is capturable when its
 * playback uses a matched usage *and* it has not opted out via
 * `android:allowAudioPlaybackCapture="false"` or a `MEDIA` capture policy of
 * `ALLOW_CAPTURE_BY_NONE`. This is enforced by the platform mixer, not by Echo,
 * and cannot be worked around — see `docs/LIMITATIONS.md`.
 */
class PlaybackCaptureSource(
    private val projection: MediaProjection,
) : AudioCaptureSource {

    private companion object {
        const val TAG = "Capture"

        /**
         * Ask the platform for four packets of headroom. AudioRecord treats this
         * as a minimum, and a larger ring buffer costs latency only when we fall
         * behind — which four packets (80 ms) makes unlikely without adding
         * steady-state delay, since we always drain to empty.
         */
        const val BUFFER_PACKETS = 4
    }

    @SuppressLint("MissingPermission") // RECORD_AUDIO is checked by the caller before construction.
    override fun capture(): Flow<ByteArray> = flow {
        val record = createAudioRecord()

        try {
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                throw AudioCaptureException(
                    "AudioRecord failed to initialise (state=${record.state})",
                )
            }

            // The capture loop is latency-sensitive: raise the thread above the
            // default background priority so a busy UI cannot starve it.
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw AudioCaptureException("AudioRecord did not enter the recording state")
            }
            EchoLog.i(TAG, "Playback capture started at ${EchoConfig.SAMPLE_RATE_HZ} Hz")

            val packet = ByteArray(EchoConfig.PCM_BYTES_PER_PACKET)
            while (true) {
                coroutineContext.ensureActive()
                readFully(record, packet)
                // Copy on emit: the consumer may retain the buffer past the next
                // read, so the loop must not hand out its own scratch array.
                emit(packet.copyOf())
            }
        } finally {
            // Ordering matters: stop the stream before releasing the object, and
            // release even on cancellation so the mic indicator clears promptly.
            runCatching { if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop() }
                .onFailure { EchoLog.w(TAG, "Ignoring error while stopping AudioRecord", it) }
            record.release()
            EchoLog.i(TAG, "Playback capture stopped")
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Fills [destination] completely.
     *
     * `AudioRecord.read` is allowed to return a short read, so a single call
     * cannot be assumed to yield a whole packet. Emitting a partially filled
     * buffer would splice silence into the middle of the audio, so loop until
     * the packet is whole.
     */
    private suspend fun readFully(record: AudioRecord, destination: ByteArray) {
        var offset = 0
        while (offset < destination.size) {
            coroutineContext.ensureActive()
            val read = record.read(destination, offset, destination.size - offset)
            when {
                read > 0 -> offset += read
                read == 0 -> Unit // Timed out with no data; retry.
                else -> throw AudioCaptureException("AudioRecord.read failed: ${describeError(read)}")
            }
        }
    }

    private fun createAudioRecord(): AudioRecord {
        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            // USAGE_MEDIA covers music and video players; USAGE_GAME covers game
            // audio; USAGE_UNKNOWN catches apps that never set an attribute,
            // which in practice is a large share of them. Deliberately excluded:
            // USAGE_VOICE_COMMUNICATION (calls), USAGE_NOTIFICATION and
            // USAGE_ALARM — streaming those to a laptop is surprising, and calls
            // are not capturable by policy anyway.
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(EchoConfig.SAMPLE_RATE_HZ)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val minBufferBytes = AudioRecord.getMinBufferSize(
            EchoConfig.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferBytes = maxOf(
            minBufferBytes,
            EchoConfig.PCM_BYTES_PER_PACKET * BUFFER_PACKETS,
        )

        return AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferBytes)
            .setAudioPlaybackCaptureConfig(captureConfig)
            .build()
    }

    private fun describeError(code: Int): String = when (code) {
        AudioRecord.ERROR_INVALID_OPERATION -> "ERROR_INVALID_OPERATION (recorder not initialised)"
        AudioRecord.ERROR_BAD_VALUE -> "ERROR_BAD_VALUE"
        AudioRecord.ERROR_DEAD_OBJECT -> "ERROR_DEAD_OBJECT (capture session lost)"
        else -> "ERROR ($code)"
    }
}
