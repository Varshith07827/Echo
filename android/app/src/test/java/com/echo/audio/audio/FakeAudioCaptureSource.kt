package com.echo.audio.audio

import com.echo.audio.core.EchoConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlin.math.PI
import kotlin.math.sin

/**
 * A synthetic [AudioCaptureSource] for tests and for running the app on an
 * emulator without a MediaProjection consent dialog.
 *
 * Generating a tone rather than replaying a recording keeps the fake free of
 * test fixtures, and a continuous phase means a listener can hear a dropout or
 * a packet-boundary bug directly.
 *
 * Wire it in by swapping the factory in
 * [com.echo.audio.di.EchoContainer.streamingEngine]:
 *
 * ```kotlin
 * captureSourceFactory = { FakeAudioCaptureSource() }
 * ```
 */
class FakeAudioCaptureSource(
    private val toneHz: Double = 440.0,
    private val amplitude: Double = 0.25,
    /** Stop after this many packets; null streams indefinitely. */
    private val packetLimit: Int? = null,
    /** Emit in real time. Tests usually want this off so they run instantly. */
    private val paced: Boolean = false,
) : AudioCaptureSource {

    override fun capture(): Flow<ByteArray> = flow {
        var frameIndex = 0L
        var emitted = 0

        while (packetLimit == null || emitted < packetLimit) {
            val packet = ByteArray(EchoConfig.PCM_BYTES_PER_PACKET)

            for (frame in 0 until EchoConfig.FRAMES_PER_PACKET) {
                val t = (frameIndex + frame).toDouble() / EchoConfig.SAMPLE_RATE_HZ
                val sample = (sin(2 * PI * toneHz * t) * amplitude * Short.MAX_VALUE).toInt().toShort()

                for (channel in 0 until EchoConfig.CHANNEL_COUNT) {
                    val offset = (frame * EchoConfig.CHANNEL_COUNT + channel) * 2
                    // Little-endian, matching AudioRecord's native output.
                    packet[offset] = (sample.toInt() and 0xFF).toByte()
                    packet[offset + 1] = ((sample.toInt() shr 8) and 0xFF).toByte()
                }
            }

            frameIndex += EchoConfig.FRAMES_PER_PACKET
            emitted++
            emit(packet)

            if (paced) delay(EchoConfig.PACKET_DURATION_MS.toLong())
        }
    }
}
