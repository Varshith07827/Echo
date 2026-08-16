package com.echo.audio.audio

import kotlinx.coroutines.flow.Flow

/**
 * A source of raw PCM audio.
 *
 * Abstracting the capture behind an interface keeps [com.echo.audio.streaming.StreamingEngine]
 * independent of MediaProjection, which in turn makes the engine unit-testable
 * against a synthetic source (see `FakeAudioCaptureSource` in the test source
 * set) without an emulator or a projection consent dialog.
 */
interface AudioCaptureSource {

    /**
     * Emits fixed-size PCM buffers, each exactly
     * [com.echo.audio.core.EchoConfig.PCM_BYTES_PER_PACKET] bytes of
     * signed 16-bit little-endian interleaved stereo.
     *
     * The flow is cold: capture starts on collection and stops on cancellation.
     * It completes normally when the source is closed and fails with
     * [AudioCaptureException] if the platform refuses or loses the capture.
     */
    fun capture(): Flow<ByteArray>
}

/** Raised when the platform cannot start or sustain audio capture. */
class AudioCaptureException(message: String, cause: Throwable? = null) :
    Exception(message, cause)
