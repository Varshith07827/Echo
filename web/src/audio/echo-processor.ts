/**
 * The AudioWorklet that actually feeds the sound card.
 *
 * Runs on the real-time audio thread, which imposes two hard rules that shape
 * everything here:
 *
 *  1. `process()` must return within the render quantum (128 frames ≈ 2.7 ms at
 *     48 kHz) or the browser drops the block and the user hears a click. So this
 *     file allocates nothing, and does no work beyond a memory copy.
 *  2. It cannot touch the DOM, the network, or wall-clock time. Everything it
 *     needs arrives over `port`.
 *
 * Audio is delivered from the main thread as planar Float32 arrays with their
 * backing buffers transferred, so crossing the thread boundary costs a pointer
 * handoff rather than a copy.
 */

import {
  JitterBuffer,
  DEFAULT_JITTER_OPTIONS,
  type JitterBufferOptions,
} from './jitter-buffer.js';

/** Messages the main thread sends in. */
type InboundMessage =
  | { type: 'audio'; channels: Float32Array[] }
  | { type: 'reset' }
  | { type: 'configure'; targetMs: number; minTargetMs: number; maxTargetMs: number };

/** Messages sent back out. */
export interface WorkletStatsMessage {
  type: 'stats';
  bufferedMs: number;
  targetMs: number;
  underruns: number;
  overflows: number;
  resyncs: number;
  playing: boolean;
}

/**
 * How often to report stats, in render quanta. 32 quanta ≈ 85 ms at 48 kHz —
 * fast enough for a responsive readout, infrequent enough that postMessage
 * never becomes a meaningful share of the audio thread's budget.
 */
const STATS_INTERVAL_QUANTA = 32;

class EchoProcessor extends AudioWorkletProcessor {
  private readonly buffer: JitterBuffer;
  private quantaSinceReport = 0;

  constructor(options?: AudioWorkletNodeOptions) {
    super(options);

    const provided = (options?.processorOptions ?? {}) as Partial<JitterBufferOptions>;
    this.buffer = new JitterBuffer({
      ...DEFAULT_JITTER_OPTIONS,
      ...provided,
      // `sampleRate` is the context's true rate. Trusting the constructor
      // argument instead would silently mistune every ms↔frames conversion if
      // the browser ever gave us a context at a different rate than requested.
      sampleRate,
    });

    this.port.onmessage = (event: MessageEvent<InboundMessage>) => {
      const message = event.data;
      if (message.type === 'audio') {
        this.buffer.push(message.channels);
      } else if (message.type === 'reset') {
        this.buffer.reset();
      } else if (message.type === 'configure') {
        this.buffer.configure(message.targetMs, message.minTargetMs, message.maxTargetMs);
      }
    };
  }

  process(_inputs: Float32Array[][], outputs: Float32Array[][]): boolean {
    const output = outputs[0];
    if (output === undefined || output.length === 0) return true;

    const frameCount = output[0]?.length ?? 0;
    if (frameCount > 0) {
      this.buffer.read(output, frameCount);
    }

    if (++this.quantaSinceReport >= STATS_INTERVAL_QUANTA) {
      this.quantaSinceReport = 0;
      const stats = this.buffer.stats();
      const message: WorkletStatsMessage = { type: 'stats', ...stats };
      this.port.postMessage(message);
    }

    // Always true: this node is a source that must keep running even while
    // silent. Returning false would let the browser garbage-collect it, and
    // playback would never resume after a pause in the stream.
    return true;
  }
}

registerProcessor('echo-processor', EchoProcessor);
