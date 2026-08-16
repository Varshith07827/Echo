/**
 * Playback: turns decoded PCM into sound on the Mac's speakers.
 *
 * Two engines implement the same [PlaybackEngine] contract:
 *
 *  - [WorkletEngine] — the real one. Buffering runs on the audio thread, so it
 *    is immune to main-thread jank: a busy tab cannot cause a dropout.
 *  - [ScriptProcessorEngine] — the fallback, for browsers without AudioWorklet.
 *    Identical buffering logic (the same [JitterBuffer] class), but it runs on
 *    the main thread, so heavy page activity *can* cause glitches.
 *
 * Both share the buffering implementation rather than reimplementing it, so the
 * fallback is a different scheduling strategy, not a second algorithm to keep
 * in sync.
 */
import { JitterBuffer, DEFAULT_JITTER_OPTIONS } from './jitter-buffer.js';
/** Path of the compiled worklet, relative to the page. */
const WORKLET_MODULE_URL = './js/audio/echo-processor.js';
const WORKLET_PROCESSOR_NAME = 'echo-processor';
/**
 * ScriptProcessor block size. 2048 frames ≈ 43 ms at 48 kHz — the smallest
 * size that reliably avoids main-thread starvation on the deprecated API. The
 * worklet path uses the browser's own 128-frame quantum instead.
 */
const FALLBACK_BUFFER_SIZE = 2048;
class WorkletEngine {
    workletNode;
    kind = 'worklet';
    lastStats = {
        bufferedMs: 0,
        targetMs: DEFAULT_JITTER_OPTIONS.targetMs,
        underruns: 0,
        overflows: 0,
        resyncs: 0,
        playing: false,
    };
    constructor(workletNode) {
        this.workletNode = workletNode;
        this.workletNode.port.onmessage = (event) => {
            if (event.data?.type !== 'stats')
                return;
            const { bufferedMs, targetMs, underruns, overflows, resyncs, playing } = event.data;
            this.lastStats = { bufferedMs, targetMs, underruns, overflows, resyncs, playing };
        };
    }
    get node() {
        return this.workletNode;
    }
    push(channels) {
        // Transfer the backing buffers instead of structured-cloning them. The
        // arrays were just allocated by the decoder and are never touched again on
        // this side, so handing over ownership is both safe and free.
        const transfer = channels.map((channel) => channel.buffer);
        this.workletNode.port.postMessage({ type: 'audio', channels }, transfer);
    }
    reset() {
        this.workletNode.port.postMessage({ type: 'reset' });
    }
    configure(profile) {
        this.workletNode.port.postMessage({ type: 'configure', ...profile });
    }
    stats() {
        return this.lastStats;
    }
    dispose() {
        this.workletNode.port.onmessage = null;
        this.workletNode.disconnect();
    }
}
class ScriptProcessorEngine {
    processorNode;
    kind = 'scriptprocessor';
    buffer;
    scratch = [];
    constructor(processorNode, sampleRate, channelCount) {
        this.processorNode = processorNode;
        this.buffer = new JitterBuffer({
            ...DEFAULT_JITTER_OPTIONS,
            sampleRate,
            channelCount,
        });
        this.processorNode.onaudioprocess = (event) => {
            const output = event.outputBuffer;
            // getChannelData returns a live view, so the buffer can be filled in
            // place with no intermediate allocation per block.
            this.scratch.length = 0;
            for (let channel = 0; channel < output.numberOfChannels; channel++) {
                this.scratch.push(output.getChannelData(channel));
            }
            this.buffer.read(this.scratch, output.length);
        };
    }
    get node() {
        return this.processorNode;
    }
    push(channels) {
        this.buffer.push(channels);
    }
    reset() {
        this.buffer.reset();
    }
    configure(profile) {
        this.buffer.configure(profile.targetMs, profile.minTargetMs, profile.maxTargetMs);
    }
    stats() {
        return this.buffer.stats();
    }
    dispose() {
        this.processorNode.onaudioprocess = null;
        this.processorNode.disconnect();
    }
}
/**
 * Owns the AudioContext and the playback graph:
 *
 * ```
 * engine node → gain (volume) → destination
 * ```
 */
export class EchoPlayer {
    context = null;
    engine = null;
    gain = null;
    volume = 1;
    /**
     * Retained rather than only forwarded, so a preset chosen before playback
     * starts — or before a reconnect rebuilds the graph — is applied to the new
     * engine instead of silently reverting to the defaults.
     */
    bufferProfile = {
        targetMs: DEFAULT_JITTER_OPTIONS.targetMs,
        minTargetMs: DEFAULT_JITTER_OPTIONS.minTargetMs,
        maxTargetMs: DEFAULT_JITTER_OPTIONS.maxTargetMs,
    };
    get isReady() {
        return this.engine !== null;
    }
    get contextState() {
        return this.context?.state ?? 'closed';
    }
    /**
     * Builds the graph for a given stream configuration.
     *
     * Must be called from a user gesture — browsers refuse to start an
     * AudioContext otherwise, which is exactly what the "Enable audio" button in
     * the UI exists to provide.
     */
    async start(config) {
        await this.stop();
        // Requesting the stream's own rate means the browser resamples nothing:
        // 48 kHz in, 48 kHz out, no conversion latency and no quality loss.
        const context = new AudioContext({
            sampleRate: config.sampleRate,
            latencyHint: 'interactive',
        });
        this.context = context;
        const gain = context.createGain();
        gain.gain.value = this.volume;
        gain.connect(context.destination);
        this.gain = gain;
        this.engine = await this.createEngine(context, config);
        this.engine.node.connect(gain);
        // A context created outside a gesture starts suspended; resume is a no-op
        // when it is already running.
        if (context.state === 'suspended') {
            await context.resume();
        }
    }
    /**
     * Prefers the worklet and falls back only on genuine unavailability.
     *
     * The fallback also covers a subtler failure than "no AudioWorklet": if the
     * page is served in a context where `addModule` is rejected, the worklet path
     * throws at load time rather than at playback time, and this catch is what
     * keeps that from being fatal.
     */
    async createEngine(context, config) {
        if (context.audioWorklet !== undefined) {
            try {
                await context.audioWorklet.addModule(WORKLET_MODULE_URL);
                const node = new AudioWorkletNode(context, WORKLET_PROCESSOR_NAME, {
                    numberOfInputs: 0,
                    numberOfOutputs: 1,
                    outputChannelCount: [config.channelCount],
                    processorOptions: {
                        ...DEFAULT_JITTER_OPTIONS,
                        ...this.bufferProfile,
                        sampleRate: config.sampleRate,
                        channelCount: config.channelCount,
                    },
                });
                return new WorkletEngine(node);
            }
            catch (error) {
                console.warn('Echo: AudioWorklet unavailable, falling back to ScriptProcessor.', error);
            }
        }
        const node = context.createScriptProcessor(FALLBACK_BUFFER_SIZE, 0, config.channelCount);
        const engine = new ScriptProcessorEngine(node, config.sampleRate, config.channelCount);
        engine.configure(this.bufferProfile);
        return engine;
    }
    push(channels) {
        this.engine?.push(channels);
    }
    /** Clears buffered audio, e.g. after a reconnect, so stale audio is not played. */
    reset() {
        this.engine?.reset();
    }
    /** Applies a quality preset's buffer depth, live if a stream is running. */
    setBufferProfile(profile) {
        this.bufferProfile = profile;
        this.engine?.configure(profile);
    }
    setVolume(volume) {
        this.volume = Math.min(1, Math.max(0, volume));
        if (this.gain === null || this.context === null)
            return;
        // Ramp rather than assign: a step change in gain is a discontinuity in the
        // waveform, which is audible as a click.
        this.gain.gain.setTargetAtTime(this.volume, this.context.currentTime, 0.015);
    }
    getVolume() {
        return this.volume;
    }
    status() {
        if (this.context === null || this.engine === null)
            return null;
        return {
            engine: this.engine.kind,
            contextState: this.context.state,
            sampleRate: this.context.sampleRate,
            stats: this.engine.stats(),
            outputLatencyMs: (this.context.outputLatency ?? 0) * 1000,
        };
    }
    async resume() {
        if (this.context?.state === 'suspended') {
            await this.context.resume();
        }
    }
    async stop() {
        this.engine?.dispose();
        this.engine = null;
        this.gain?.disconnect();
        this.gain = null;
        const context = this.context;
        this.context = null;
        if (context !== null && context.state !== 'closed') {
            await context.close().catch(() => undefined);
        }
    }
}
