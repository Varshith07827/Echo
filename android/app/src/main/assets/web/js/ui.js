/**
 * View layer: DOM binding and the canvas visualiser.
 *
 * Kept free of protocol and audio types so that the wiring in `main.ts` is the
 * only place where transport, playback and presentation meet.
 */
import { QUALITY_PRESETS } from './quality.js';
/**
 * One history slot per 16 ms, so 64 bars span about a second of audio
 * regardless of the display's refresh rate.
 */
const SCROLL_INTERVAL_MS = 16;
/**
 * Ceiling on the time a single frame may advance. Without it, returning to a
 * backgrounded tab (where rAF is paused) would replay minutes of history in one
 * frame-long burst.
 */
const MAX_CATCHUP_MS = 200;
function requireElement(id) {
    const element = document.getElementById(id);
    if (element === null) {
        throw new Error(`Echo: missing required element #${id}`);
    }
    return element;
}
/**
 * A scrolling level meter.
 *
 * Driven by real packet amplitude rather than an `AnalyserNode`. An analyser
 * would mean a second tap on the audio graph and an FFT the page does not
 * otherwise need, when the decoder has already touched every sample and can
 * report a peak essentially for free.
 */
class Visualizer {
    canvas;
    barCount;
    context;
    levels;
    frameHandle = null;
    active = false;
    /** Smoothed level, so the bars glide instead of snapping between packets. */
    currentLevel = 0;
    targetLevel = 0;
    /** Leftover time carried between frames by the fixed-step scroll. */
    accumulatedMs = 0;
    constructor(canvas, barCount = 64) {
        this.canvas = canvas;
        this.barCount = barCount;
        const context = canvas.getContext('2d');
        if (context === null)
            throw new Error('Echo: 2D canvas context unavailable');
        this.context = context;
        this.levels = new Array(barCount).fill(0);
        // Redraw on resize so the canvas backing store keeps matching its CSS box.
        window.addEventListener('resize', () => this.resize());
        this.resize();
    }
    setLevel(level) {
        this.targetLevel = Math.min(1, Math.max(0, level));
    }
    setActive(active) {
        this.active = active;
        if (!active)
            this.targetLevel = 0;
    }
    start() {
        if (this.frameHandle !== null)
            return;
        let lastTimestamp = null;
        const tick = (timestamp) => {
            // Advance the history on elapsed time, not once per frame. A MacBook's
            // ProMotion display runs at 120 Hz while an external monitor may run at
            // 60, and a per-frame scroll would make the meter travel at twice the
            // speed on one than the other. Time-based stepping makes the scroll rate
            // a property of the design rather than of the display.
            const elapsed = lastTimestamp === null ? SCROLL_INTERVAL_MS : timestamp - lastTimestamp;
            lastTimestamp = timestamp;
            this.accumulatedMs += Math.min(elapsed, MAX_CATCHUP_MS);
            while (this.accumulatedMs >= SCROLL_INTERVAL_MS) {
                this.accumulatedMs -= SCROLL_INTERVAL_MS;
                this.step();
            }
            this.draw();
            this.frameHandle = window.requestAnimationFrame(tick);
        };
        this.frameHandle = window.requestAnimationFrame(tick);
    }
    stop() {
        if (this.frameHandle === null)
            return;
        window.cancelAnimationFrame(this.frameHandle);
        this.frameHandle = null;
    }
    /**
     * Matches the backing store to the CSS size times the device pixel ratio,
     * which is what keeps the bars crisp on a Retina display instead of being
     * upscaled from a logical-pixel canvas.
     */
    resize() {
        const ratio = window.devicePixelRatio || 1;
        const rect = this.canvas.getBoundingClientRect();
        this.canvas.width = Math.max(1, Math.round(rect.width * ratio));
        this.canvas.height = Math.max(1, Math.round(rect.height * ratio));
        this.context.setTransform(ratio, 0, 0, ratio, 0, 0);
    }
    step() {
        // Asymmetric smoothing: rise quickly so transients register, fall slowly so
        // the meter reads as decay rather than flicker.
        const coefficient = this.targetLevel > this.currentLevel ? 0.45 : 0.12;
        this.currentLevel += (this.targetLevel - this.currentLevel) * coefficient;
        this.levels.shift();
        this.levels.push(this.currentLevel);
    }
    draw() {
        const ratio = window.devicePixelRatio || 1;
        const width = this.canvas.width / ratio;
        const height = this.canvas.height / ratio;
        this.context.clearRect(0, 0, width, height);
        const styles = getComputedStyle(document.documentElement);
        const accent = styles.getPropertyValue('--accent').trim() || '#d71921';
        const idle = styles.getPropertyValue('--text-tertiary').trim() || '#5a5a5a';
        const slotWidth = width / this.barCount;
        const barWidth = Math.max(2, slotWidth * 0.45);
        const centerY = height / 2;
        const minHeight = 2;
        for (let index = 0; index < this.barCount; index++) {
            const sample = this.levels[index] ?? 0;
            const amplitude = this.active ? sample : 0;
            const barHeight = Math.max(minHeight, amplitude * height * 0.9);
            const x = index * slotWidth + (slotWidth - barWidth) / 2;
            // Fade the trailing (older) end so the history dissolves rather than
            // ending at a hard edge.
            const age = (index + 1) / this.barCount;
            this.context.globalAlpha = this.active ? 0.3 + 0.7 * age : 0.35;
            this.context.fillStyle = this.active ? accent : idle;
            this.context.beginPath();
            this.context.roundRect(x, centerY - barHeight / 2, barWidth, barHeight, barWidth / 2);
            this.context.fill();
        }
        this.context.globalAlpha = 1;
    }
}
export class EchoUi {
    subtitle = requireElement('subtitle');
    gate = requireElement('gate');
    gateHint = requireElement('gate-hint');
    enableButton = requireElement('enable-button');
    metrics = requireElement('metrics');
    controls = requireElement('controls');
    latencyValue = requireElement('metric-latency');
    bitrateValue = requireElement('metric-bitrate');
    bufferValue = requireElement('metric-buffer');
    qualityValue = requireElement('metric-quality');
    statusDot = requireElement('status-dot');
    statusText = requireElement('status-text');
    reconnectButton = requireElement('reconnect-button');
    volumeSlider = requireElement('volume');
    volumeValue = requireElement('volume-value');
    presetOptions = requireElement('preset-options');
    presetNote = requireElement('preset-note');
    presetButtons = new Map();
    visualizer = new Visualizer(requireElement('visualizer'));
    constructor(callbacks) {
        this.enableButton.addEventListener('click', () => callbacks.onEnableAudio());
        this.reconnectButton.addEventListener('click', () => callbacks.onReconnect());
        this.volumeSlider.addEventListener('input', () => {
            const percent = Number(this.volumeSlider.value);
            this.volumeValue.textContent = `${percent}%`;
            callbacks.onVolumeChange(percent / 100);
        });
        this.buildPresetOptions(callbacks);
        this.visualizer.start();
    }
    /**
     * Renders the preset buttons from [QUALITY_PRESETS].
     *
     * Built from the data rather than written into the HTML so that adding a
     * preset is a one-line change in `quality.ts` and cannot drift out of sync
     * with the markup.
     */
    buildPresetOptions(callbacks) {
        for (const preset of QUALITY_PRESETS) {
            const button = document.createElement('button');
            button.type = 'button';
            button.className = 'preset__option';
            button.textContent = preset.label;
            button.title = preset.description;
            // role=radio rather than a pressed toggle: these are mutually exclusive,
            // and a screen reader should announce them as one choice of four.
            button.setAttribute('role', 'radio');
            button.setAttribute('aria-checked', 'false');
            button.addEventListener('click', () => callbacks.onPresetChange(preset.id));
            this.presetButtons.set(preset.id, button);
            this.presetOptions.appendChild(button);
        }
    }
    setPreset(presetId) {
        for (const [id, button] of this.presetButtons) {
            button.setAttribute('aria-checked', String(id === presetId));
        }
    }
    /** The explanatory line under the preset buttons. */
    setPresetNote(note) {
        this.presetNote.textContent = note;
    }
    /** Enables the audio gate once the phone has told us the stream format. */
    setReadyToEnable(ready, hint) {
        this.enableButton.disabled = !ready;
        this.gateHint.textContent = hint;
    }
    /** Hides the gate and reveals the metrics and controls. */
    setPlaying(playing) {
        this.gate.hidden = playing;
        this.metrics.hidden = !playing;
        this.controls.hidden = !playing;
        this.visualizer.setActive(playing);
    }
    setSubtitle(text) {
        this.subtitle.textContent = text;
    }
    setConnectionState(state, detail) {
        const { text, modifier } = describeState(state, detail);
        this.statusText.textContent = text;
        this.statusDot.className = 'status__dot';
        if (modifier !== null)
            this.statusDot.classList.add(modifier);
        // Only meaningful when we are not already trying; while reconnecting, the
        // client is doing exactly what the button would ask for.
        this.reconnectButton.disabled = state === 'connecting' || state === 'connected';
    }
    setMetrics(view) {
        this.latencyValue.textContent = view.latencyMs === null ? '—' : String(Math.round(view.latencyMs));
        this.bitrateValue.textContent =
            view.bitrateBps === null ? '—' : String(Math.round(view.bitrateBps / 1000));
        this.bufferValue.textContent = view.bufferMs === null ? '—' : String(Math.round(view.bufferMs));
        this.qualityValue.textContent = view.quality ?? '—';
    }
    setLevel(level) {
        this.visualizer.setLevel(level);
    }
    initialVolume() {
        return Number(this.volumeSlider.value) / 100;
    }
}
function describeState(state, detail) {
    switch (state) {
        case 'idle':
            return { text: 'Idle', modifier: null };
        case 'connecting':
            return { text: 'Connecting…', modifier: 'status__dot--warn' };
        case 'connected':
            return { text: 'Connected', modifier: 'status__dot--live' };
        case 'reconnecting':
            return { text: detail ?? 'Reconnecting…', modifier: 'status__dot--warn' };
        case 'ended':
            return { text: 'Phone stopped streaming · waiting', modifier: 'status__dot--warn' };
        case 'failed':
            return { text: detail ?? 'Disconnected', modifier: 'status__dot--error' };
    }
}
