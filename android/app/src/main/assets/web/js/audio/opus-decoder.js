/**
 * Opus decoding via WebCodecs.
 *
 * The browser's own `AudioDecoder` is used rather than a WASM libopus build:
 * it is hardware-accelerated where the platform offers it, adds nothing to the
 * page weight, and — crucially for a client served from a phone with no
 * internet — requires no extra asset to download. The cost is that support is a
 * runtime question, which is what [isOpusDecodeSupported] and the PCM fallback
 * exist to handle.
 */
import { decodeOpusHead } from '../protocol.js';
/**
 * Whether this browser can decode the Opus stream Echo produces.
 *
 * Checked *before* connecting, because the codec is negotiated in the WebSocket
 * URL (PROTOCOL.md §3.3) and the server has to know the answer before it sends
 * `hello`.
 *
 * The probe deliberately omits `description`: the OpusHead only arrives with
 * `hello`, which is after the connection exists. A browser that supports Opus
 * at all supports it with a valid header, and [OpusStreamDecoder.start] falls
 * back to a header-less configuration if that assumption ever fails.
 */
export async function isOpusDecodeSupported(sampleRate, channelCount) {
    if (typeof AudioDecoder === 'undefined')
        return false;
    try {
        const support = await AudioDecoder.isConfigSupported({
            codec: 'opus',
            sampleRate,
            numberOfChannels: channelCount,
        });
        return support.supported === true;
    }
    catch {
        // Some browsers throw on an unrecognised codec string rather than
        // reporting `supported: false`.
        return false;
    }
}
/**
 * Wraps `AudioDecoder` for a continuous live stream.
 *
 * Every Opus packet is independently decodable, so all chunks are key frames
 * and there is no reference chain to repair after a loss. That is what makes a
 * dropped packet a click rather than a corrupted stream, and it is why
 * [reset] after a reconnect is enough to resume cleanly.
 */
export class OpusStreamDecoder {
    config;
    callbacks;
    decoder = null;
    constructor(config, callbacks) {
        this.config = config;
        this.callbacks = callbacks;
    }
    get isReady() {
        return this.decoder !== null && this.decoder.state === 'configured';
    }
    /**
     * Configures the decoder.
     *
     * Tries with the server's OpusHead first, because that is what lets the
     * decoder discard the encoder's priming samples rather than play them as a
     * short artefact. Falls back to a header-less configuration if the browser
     * rejects the description — a stream that starts with a few milliseconds of
     * artefact is much better than one that does not start.
     */
    async start() {
        this.close();
        const decoder = new AudioDecoder({
            output: (audioData) => this.handleAudioData(audioData),
            error: (error) => this.callbacks.onError(error),
        });
        this.decoder = decoder;
        const base = {
            codec: 'opus',
            sampleRate: this.config.sampleRate,
            numberOfChannels: this.config.channelCount,
        };
        const description = this.describeHeader();
        if (description !== null) {
            const withDescription = { ...base, description };
            try {
                const support = await AudioDecoder.isConfigSupported(withDescription);
                if (support.supported === true) {
                    decoder.configure(withDescription);
                    return;
                }
                console.warn('Echo: OpusHead rejected by the decoder; configuring without pre-skip.');
            }
            catch (error) {
                console.warn('Echo: could not use the OpusHead; configuring without pre-skip.', error);
            }
        }
        decoder.configure(base);
    }
    /**
     * The validated OpusHead to configure with, or null to configure without one.
     *
     * Returning null costs only the encoder's pre-skip — a few milliseconds of
     * artefact at the very start — whereas passing a malformed header produces a
     * decoder that configures cleanly and then fails on every packet.
     */
    describeHeader() {
        const head = this.config.opusHead;
        if (head === undefined || head.length === 0)
            return null;
        const decoded = decodeOpusHead(head);
        if (decoded === null) {
            console.warn('Echo: server sent an unrecognised OpusHead; decoding without pre-skip.');
        }
        return decoded;
    }
    /**
     * Queues one Opus packet.
     *
     * @param timestampMicros the packet's presentation time. `AudioDecoder`
     *   requires it and passes it through to the output, but Echo does not use it
     *   for scheduling — the jitter buffer sequences audio by arrival, and a live
     *   stream has no timeline to seek within.
     */
    decode(payload, timestampMicros) {
        const decoder = this.decoder;
        if (decoder === null || decoder.state !== 'configured')
            return;
        decoder.decode(new EncodedAudioChunk({
            // Every Opus packet stands alone; there are no delta frames.
            type: 'key',
            timestamp: timestampMicros,
            duration: this.config.packetDurationMs * 1000,
            data: payload,
        }));
    }
    /** Drops queued work, e.g. after a reconnect, without tearing down the decoder. */
    reset() {
        const decoder = this.decoder;
        if (decoder === null || decoder.state === 'closed')
            return;
        // reset() returns the decoder to unconfigured, so it must be configured
        // again before the next packet.
        decoder.reset();
        const description = this.describeHeader();
        decoder.configure({
            codec: 'opus',
            sampleRate: this.config.sampleRate,
            numberOfChannels: this.config.channelCount,
            ...(description === null ? {} : { description }),
        });
    }
    close() {
        const decoder = this.decoder;
        this.decoder = null;
        if (decoder !== null && decoder.state !== 'closed') {
            decoder.close();
        }
    }
    /**
     * Copies decoded audio out into planar float arrays.
     *
     * `AudioData` holds a reference to memory the decoder owns and must be closed
     * promptly — leaking them stalls the decoder once its pool is exhausted, so
     * the copy and the close happen together here rather than being deferred to
     * the consumer.
     */
    handleAudioData(audioData) {
        try {
            const channels = [];
            for (let plane = 0; plane < audioData.numberOfChannels; plane++) {
                const channel = new Float32Array(audioData.numberOfFrames);
                audioData.copyTo(channel, { planeIndex: plane, format: 'f32-planar' });
                channels.push(channel);
            }
            this.callbacks.onChannels(channels);
        }
        finally {
            audioData.close();
        }
    }
}
