/**
 * Composition root for the browser client.
 *
 * This is the only module that knows about transport, playback and the DOM at
 * the same time. Everything below it stays independently testable:
 * `connection.ts` has no audio, `player.ts` has no network, `ui.ts` has neither.
 */
import { AdaptiveBitrateController } from './adaptive-bitrate.js';
import { EchoConnection } from './connection.js';
import { EchoPlayer } from './audio/player.js';
import { isOpusDecodeSupported, OpusStreamDecoder } from './audio/opus-decoder.js';
import { CodecToken, decodePacketHeader, decodePcmS16, payloadView, PayloadType, } from './protocol.js';
import { findPreset, loadPresetId, needsReconnect, savePresetId, } from './quality.js';
import { EchoUi } from './ui.js';
/** How often the metric readouts refresh. 4 Hz reads as live but stays legible. */
const METRICS_INTERVAL_MS = 250;
/**
 * How often the bitrate control loop evaluates. Long enough for packet loss to
 * mean something, short enough to stop audible trouble within a few seconds.
 */
const ADAPTATION_INTERVAL_MS = 3000;
/**
 * Largest sequence gap treated as loss rather than as a stream restart. 500
 * packets is 10 seconds of audio — far more than any queue can hold, so
 * anything beyond it is a new stream, not a dropout.
 */
const MAX_PLAUSIBLE_GAP_PACKETS = 500;
class EchoApp {
    ui;
    player = new EchoPlayer();
    connection;
    streamConfig = null;
    serverStats = null;
    /** Half the last round trip, in ms; null until the first pong. */
    oneWayLatencyMs = null;
    /**
     * Set once the user has granted the audio gesture. It stays true across
     * reconnects, so a dropped Wi-Fi connection resumes playback by itself
     * instead of asking the user to click Enable again.
     */
    audioEnabled = false;
    /** Peak amplitude of the most recent packet, for the visualiser. */
    lastLevel = 0;
    /** Non-null only while an Opus stream is being decoded. */
    opusDecoder = null;
    /**
     * Codec tokens offered to the phone, most preferred first. Populated by
     * capability detection before the first connection, and narrowed to PCM if
     * the Opus decoder fails at runtime.
     */
    supportedCodecs = [CodecToken[PayloadType.PCM_S16LE]];
    /** Codecs this browser can decode, before any preset narrows them. */
    decodableCodecs = [CodecToken[PayloadType.PCM_S16LE]];
    preset = findPreset(loadPresetId());
    bitrate = new AdaptiveBitrateController({
        ceilingBps: this.preset.opusBitrateBps ?? 0,
        floorBps: this.preset.minOpusBitrateBps ?? 0,
    });
    /** Last packet sequence seen, for gap detection. Null before the first. */
    lastSequence = null;
    /** Packets the server dropped for us since the last evaluation. */
    lostPackets = 0;
    /** Underrun count at the last evaluation, for differencing. */
    lastUnderruns = 0;
    constructor() {
        this.ui = new EchoUi({
            onEnableAudio: () => void this.enableAudio(),
            onVolumeChange: (volume) => this.player.setVolume(volume),
            onReconnect: () => this.connection.retryNow(),
            onPresetChange: (presetId) => this.applyPreset(presetId),
        });
        this.player.setVolume(this.ui.initialVolume());
        this.connection = new EchoConnection(buildWebSocketUrl(), {
            onStateChange: (state, detail) => this.handleStateChange(state, detail),
            onHello: (config) => void this.handleHello(config),
            onAudio: (frame) => this.handleAudio(frame),
            onServerStats: (stats) => {
                this.serverStats = stats;
            },
            onRoundTrip: (rtt) => {
                this.oneWayLatencyMs = rtt / 2;
            },
        }, {
            bufferMsProvider: () => this.player.status()?.stats.bufferedMs ?? null,
            latencyMsProvider: () => this.estimatedLatencyMs(),
            codecsProvider: () => this.supportedCodecs,
            qualityProvider: () => ({
                preset: this.preset.id,
                // The adapted value, not the preset's nominal — this is the whole
                // point of the loop, and it is re-sent on every reconnect so the
                // phone does not revert to the ceiling after a blip.
                opusBitrateBps: this.preset.opusBitrateBps === null ? null : this.bitrate.bitrateBps,
            }),
        });
        this.ui.setPreset(this.preset.id);
        this.player.setBufferProfile(this.preset);
        window.setInterval(() => this.refreshMetrics(), METRICS_INTERVAL_MS);
        window.setInterval(() => this.evaluateNetwork(), ADAPTATION_INTERVAL_MS);
    }
    /**
     * One turn of the bitrate control loop.
     *
     * Runs on its own slower timer rather than inside [refreshMetrics], because
     * the two have genuinely different cadences: the readouts want to look live
     * at 4 Hz, while the control loop needs a window long enough for loss to be
     * meaningful and infrequent enough that each decision is worth an encoder
     * restart on the phone.
     */
    evaluateNetwork() {
        // Nothing to control on a PCM stream, and nothing to measure before audio
        // is actually flowing.
        if (this.preset.opusBitrateBps === null || !this.audioEnabled)
            return;
        const stats = this.player.status()?.stats;
        const underruns = stats?.underruns ?? 0;
        const underrunDelta = Math.max(0, underruns - this.lastUnderruns);
        this.lastUnderruns = underruns;
        const lost = this.lostPackets;
        this.lostPackets = 0;
        const next = this.bitrate.update({ lostPackets: lost, underruns: underrunDelta });
        if (next === null)
            return;
        console.info(`Echo: adapting bitrate to ${Math.round(next / 1000)} kbps ` +
            `(lost=${lost}, underruns=${underrunDelta})`);
        this.connection.sendQuality();
    }
    /**
     * Applies a quality preset.
     *
     * The buffer depth and the bitrate request both apply to a live stream, so
     * switching between Opus presets is seamless. Only a codec change forces a
     * reconnect — and that is deliberate: the codec is fixed at connect time, and
     * the switch a user makes while chasing a stutter is between Opus presets,
     * which stays gapless.
     */
    applyPreset(presetId) {
        const next = findPreset(presetId);
        const reconnecting = needsReconnect(this.preset, next);
        this.preset = next;
        savePresetId(next.id);
        this.ui.setPreset(next.id);
        // A preset change is an explicit statement of intent, so adaptation starts
        // over at the new ceiling rather than carrying a reduced value across.
        this.bitrate.reconfigure({
            ceilingBps: next.opusBitrateBps ?? 0,
            floorBps: next.minOpusBitrateBps ?? 0,
        });
        // Intersect the preset's wishes with what this browser can actually decode,
        // so a preset can narrow the offer but never widen it past reality.
        this.supportedCodecs = next.codecs.filter((codec) => this.decodableCodecs.includes(codec));
        if (this.supportedCodecs.length === 0) {
            this.supportedCodecs = [CodecToken[PayloadType.PCM_S16LE]];
        }
        this.player.setBufferProfile(next);
        if (reconnecting) {
            this.ui.setSubtitle(`Switching to ${next.label.toLowerCase()}…`);
            this.connection.retryNow();
        }
        else {
            this.connection.sendQuality();
        }
    }
    /**
     * Detects decodable codecs, then connects.
     *
     * Detection has to finish first: the codec is negotiated in the WebSocket URL,
     * so by the time the socket opens the answer must already be known. The probe
     * is a few milliseconds and needs no user gesture.
     */
    async start() {
        this.decodableCodecs = await detectSupportedCodecs();
        this.supportedCodecs = this.preset.codecs.filter((codec) => this.decodableCodecs.includes(codec));
        if (this.supportedCodecs.length === 0) {
            this.supportedCodecs = [CodecToken[PayloadType.PCM_S16LE]];
        }
        this.connection.connect();
    }
    // --------------------------------------------------------------- handlers
    handleStateChange(state, detail) {
        this.ui.setConnectionState(state, detail);
        if (state === 'connected')
            return;
        // Any non-connected state means audio has stopped arriving. Drop what is
        // buffered so that when the stream resumes we start from live audio rather
        // than replaying a stale fragment from before the interruption.
        this.player.reset();
        // Drop packets already queued in the decoder too, or the first audio after
        // a reconnect would be the tail of the previous connection.
        this.opusDecoder?.reset();
        this.lastLevel = 0;
        this.ui.setLevel(0);
        // Sequence restarts at 0 on the next stream, so the old value would read as
        // a huge gap. The pending loss count goes too: it describes a connection
        // that no longer exists, and blaming the new one for it would drop the
        // bitrate for a fault that has already been resolved by reconnecting.
        this.lastSequence = null;
        this.lostPackets = 0;
        // The subtitle names who we are connected to, so it must not keep claiming
        // a live connection after one drops.
        const serverName = this.streamConfig?.serverName;
        switch (state) {
            case 'reconnecting':
            case 'connecting':
                this.ui.setSubtitle(serverName === undefined ? 'Looking for your phone…' : `Reconnecting to ${serverName}…`);
                break;
            case 'ended':
                this.ui.setSubtitle(serverName === undefined ? 'Not streaming' : `${serverName} stopped streaming`);
                break;
            case 'failed':
            case 'idle':
                this.ui.setSubtitle('Not streaming');
                break;
        }
        // 'connected' is unreachable: it returned above, where the subtitle is
        // already set from `hello`.
    }
    async handleHello(config) {
        if (config.payloadType !== PayloadType.PCM_S16LE && config.payloadType !== PayloadType.OPUS) {
            this.ui.setSubtitle('This phone is sending a format this page cannot play.');
            this.ui.setReadyToEnable(false, 'Unsupported audio format.');
            return;
        }
        const formatChanged = this.streamConfig !== null &&
            (this.streamConfig.sampleRate !== config.sampleRate ||
                this.streamConfig.channelCount !== config.channelCount ||
                this.streamConfig.payloadType !== config.payloadType);
        this.streamConfig = config;
        this.ui.setSubtitle(`Connected to ${config.serverName}`);
        // The decoder is rebuilt on every hello. A reconnect may have negotiated a
        // different codec — for instance if the phone's Opus encoder went away —
        // and carrying over a decoder configured for the old format would silently
        // produce noise.
        await this.prepareDecoder(config);
        if (!this.audioEnabled) {
            this.ui.setReadyToEnable(true, 'Your browser needs one click before it can play audio.');
            return;
        }
        // Already playing: rebuild the graph only if the format actually changed.
        // Tearing down a working AudioContext on every reconnect would add an
        // audible gap for no reason.
        if (formatChanged || !this.player.isReady) {
            await this.startPlayback(config);
        }
        else {
            await this.player.resume();
        }
    }
    handleAudio(frame) {
        const config = this.streamConfig;
        if (config === null || !this.audioEnabled || !this.player.isReady)
            return;
        try {
            const header = decodePacketHeader(frame);
            this.trackSequence(header.sequence);
            switch (header.payloadType) {
                case PayloadType.PCM_S16LE: {
                    this.pushChannels(decodePcmS16(frame, config.channelCount));
                    break;
                }
                case PayloadType.OPUS: {
                    // Decoding is asynchronous: the packet is queued here and arrives
                    // back through the decoder's output callback, which is where it
                    // reaches the player.
                    this.opusDecoder?.decode(payloadView(frame), header.timestampMs * 1000);
                    break;
                }
                // A payload type this build does not know about. Ignoring it is
                // correct — the stream may still contain types we do handle.
                default:
                    break;
            }
        }
        catch (error) {
            // A malformed frame is not worth killing the stream over — skip it and
            // keep playing. Persistent corruption shows up as audible dropouts and in
            // the console.
            console.warn('Echo: discarding malformed packet.', error);
        }
    }
    /**
     * Counts packets the server dropped for us, from gaps in the sequence.
     *
     * Echo runs over TCP, so nothing is lost in transit and a gap can only mean
     * the server discarded queued audio because our socket would not drain
     * (PROTOCOL.md §5). That makes it an unusually clean congestion signal — it
     * is a statement about *this* client, not an aggregate, and it cannot be
     * confused with reordering.
     */
    trackSequence(sequence) {
        const previous = this.lastSequence;
        this.lastSequence = sequence;
        if (previous === null)
            return;
        // Unsigned 32-bit arithmetic: sequence wraps, and a naive subtraction would
        // read the wrap as an enormous loss.
        const gap = (sequence - previous - 1) >>> 0;
        if (gap === 0)
            return;
        // A huge "gap" means the stream restarted rather than that we lost half a
        // million packets — sequence resets to 0 on every new stream.
        if (gap > MAX_PLAUSIBLE_GAP_PACKETS)
            return;
        this.lostPackets += gap;
    }
    /** The single point where decoded audio, from any codec, reaches playback. */
    pushChannels(channels) {
        this.lastLevel = peakLevel(channels);
        // Ownership of the channel buffers passes to the player here; they must not
        // be touched afterwards, which is why the level is computed first.
        this.player.push(channels);
    }
    /**
     * Builds the decoder the negotiated codec needs, if any.
     *
     * PCM needs none — `decodePcmS16` is a synchronous transform, not a stateful
     * codec — so this only ever constructs an Opus decoder.
     */
    async prepareDecoder(config) {
        this.opusDecoder?.close();
        this.opusDecoder = null;
        if (config.payloadType !== PayloadType.OPUS)
            return;
        const decoder = new OpusStreamDecoder(config, {
            onChannels: (channels) => this.pushChannels(channels),
            onError: (error) => this.handleOpusFailure(error),
        });
        try {
            await decoder.start();
            this.opusDecoder = decoder;
        }
        catch (error) {
            decoder.close();
            this.handleOpusFailure(error instanceof Error ? error : new Error(String(error)));
        }
    }
    /**
     * Recovers from an Opus decoder that failed after negotiation succeeded.
     *
     * Capability detection said the browser could do this, so a failure here
     * means the probe was optimistic — a codec claimed but not usable in
     * practice. Rather than leave the user with silence, drop Opus from the
     * offered set and reconnect; the phone will then negotiate PCM, which always
     * works.
     */
    handleOpusFailure(error) {
        console.error('Echo: Opus decoding failed; falling back to PCM.', error);
        this.opusDecoder?.close();
        this.opusDecoder = null;
        this.supportedCodecs = [CodecToken[PayloadType.PCM_S16LE]];
        this.ui.setSubtitle('Switching to uncompressed audio…');
        this.connection.retryNow();
    }
    // ---------------------------------------------------------------- actions
    async enableAudio() {
        const config = this.streamConfig;
        if (config === null)
            return;
        try {
            await this.startPlayback(config);
            this.audioEnabled = true;
        }
        catch (error) {
            console.error('Echo: could not start playback.', error);
            this.ui.setReadyToEnable(true, 'Could not start audio. Try again.');
        }
    }
    async startPlayback(config) {
        await this.player.start(config);
        this.player.setVolume(this.player.getVolume());
        this.ui.setPlaying(true);
    }
    // ---------------------------------------------------------------- metrics
    /**
     * Network delay plus our own buffering. See PROTOCOL.md §6 for what this
     * figure does and does not include.
     */
    estimatedLatencyMs() {
        if (this.oneWayLatencyMs === null)
            return null;
        const bufferedMs = this.player.status()?.stats.bufferedMs ?? 0;
        return this.oneWayLatencyMs + bufferedMs;
    }
    refreshMetrics() {
        this.ui.setLevel(this.lastLevel);
        const status = this.player.status();
        const config = this.streamConfig;
        this.ui.setMetrics({
            latencyMs: this.estimatedLatencyMs(),
            bitrateBps: this.serverStats?.bitrateBps ?? null,
            bufferMs: status?.stats.bufferedMs ?? null,
            quality: config === null ? null : describeQuality(config),
        });
        this.ui.setPresetNote(this.describePresetState());
    }
    /**
     * The line under the preset buttons.
     *
     * Quality can change without the user touching anything, so when that happens
     * the interface has to say why. Silent automatic degradation is the thing
     * that makes people distrust automation.
     */
    describePresetState() {
        const effective = this.serverStats?.opusBitrateBps;
        const requested = this.preset.opusBitrateBps;
        if (requested === null || effective === undefined)
            return this.preset.description;
        // Another listener asked for less, and the phone has one shared encoder.
        if (effective < this.bitrate.bitrateBps) {
            return `Another device asked for ${Math.round(effective / 1000)} kbps, so that is what the phone is sending.`;
        }
        if (this.bitrate.isReduced) {
            return `Network is busy — holding ${Math.round(effective / 1000)} kbps to keep playback smooth. It will recover on its own.`;
        }
        return this.preset.description;
    }
}
/**
 * Derives the WebSocket URL from the page's own address.
 *
 * Using `location.host` rather than a hard-coded IP is what makes the QR-code
 * flow work: whatever address the user reached the phone on — Wi-Fi, hotspot,
 * or an mDNS name — the socket follows it automatically.
 */
function buildWebSocketUrl() {
    const scheme = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
    return `${scheme}//${window.location.host}/audio`;
}
/**
 * Peak amplitude across all channels.
 *
 * Sampled every 16th frame: this runs on the main thread for every packet, and
 * the visualiser cannot show the difference between an exact peak and one taken
 * from a sixteenth of the samples.
 */
function peakLevel(channels) {
    let peak = 0;
    for (const channel of channels) {
        for (let index = 0; index < channel.length; index += 16) {
            const sample = Math.abs(channel[index] ?? 0);
            if (sample > peak)
                peak = sample;
        }
    }
    return Math.min(1, peak);
}
/**
 * The Quality tile's text, e.g. "Opus · 48k · stereo".
 *
 * The codec is named because it is the one thing about the stream the user can
 * neither hear nor infer: a listener cannot tell 128 kbps Opus from PCM by ear,
 * but it changes what the bitrate reading means.
 */
function describeQuality(config) {
    const codec = config.payloadType === PayloadType.OPUS ? 'Opus' : 'PCM';
    const rate = `${Math.round(config.sampleRate / 1000)}k`;
    const channels = config.channelCount === 2 ? 'stereo' : 'mono';
    return `${codec} · ${rate} · ${channels}`;
}
/**
 * Probes what this browser can play, most preferred first.
 *
 * Opus is preferred where available: it is roughly 12× less data than PCM,
 * which matters more for the phone's radio power draw than for bandwidth on a
 * home network. PCM is always listed as a fallback, so negotiation can never
 * fail to find common ground.
 */
async function detectSupportedCodecs() {
    const codecs = [];
    // Probed at the format the phone actually sends. A browser that supports
    // Opus at some other rate would still be unable to play this stream.
    if (await isOpusDecodeSupported(48000, 2)) {
        codecs.push(CodecToken[PayloadType.OPUS]);
    }
    codecs.push(CodecToken[PayloadType.PCM_S16LE]);
    return codecs;
}
void new EchoApp().start();
