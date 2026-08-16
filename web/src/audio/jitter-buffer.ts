/**
 * An adaptive jitter buffer for live PCM playback.
 *
 * ## Why this exists
 *
 * Packets arrive over Wi-Fi in bursts and gaps, while the sound card consumes
 * samples at an exactly constant rate. Feeding the card directly from the
 * network would underrun on every hiccup. The buffer absorbs that variance, and
 * its depth *is* the latency the listener hears — so the whole design is a
 * single trade-off: hold as little as possible, but never run dry.
 *
 * ## How it adapts
 *
 * Start optimistically low. Every underrun raises the target; sustained clean
 * playback lowers it again, slowly. The asymmetry is intentional — an underrun
 * is audible and must be fixed immediately, whereas a few extra milliseconds of
 * delay is not, so recovery can afford to be cautious.
 *
 * ## Clock drift
 *
 * The phone's audio clock and the Mac's are independent crystals, so they run at
 * imperceptibly different rates — a few parts per million. Over a long session
 * that difference accumulates in one direction: the buffer either slowly fills
 * or slowly drains. [assessDrift] catches the filling case by discarding a few
 * milliseconds once the window's *trough* shows a real surplus. The draining
 * case surfaces as an occasional underrun, which the adaptation already handles.
 *
 * ## Stalls, which are not drift
 *
 * A consumer that stops pulling — most commonly an `AudioContext` taking a
 * couple of hundred milliseconds to spin up after `resume()` — fills the buffer
 * far faster than any clock difference could. Correcting that gently would leave
 * hundreds of milliseconds of avoidable latency in place for half a minute, so
 * [resyncIfBeyondOperatingRange] handles it separately, with one decisive trim.
 *
 * This class is deliberately free of Web Audio and DOM types so it can run
 * unchanged inside an AudioWorklet, in the ScriptProcessor fallback, and in a
 * plain unit test.
 */

export interface JitterBufferOptions {
  readonly sampleRate: number;
  readonly channelCount: number;
  /** Initial and minimum depth in ms. */
  readonly targetMs: number;
  readonly minTargetMs: number;
  readonly maxTargetMs: number;
  /** Ring capacity in ms. Must comfortably exceed maxTargetMs. */
  readonly capacityMs: number;
}

export const DEFAULT_JITTER_OPTIONS: JitterBufferOptions = {
  sampleRate: 48000,
  channelCount: 2,
  // 40 ms is two packets: enough to ride out the normal spacing jitter of a
  // quiet LAN, and inside the 40–60 ms target the product brief asks for.
  targetMs: 40,
  minTargetMs: 20,
  // Beyond ~200 ms the delay is more annoying than the dropouts it prevents;
  // at that point the network is the problem, and the UI says so.
  maxTargetMs: 200,
  capacityMs: 1000,
};

/**
 * Drift is assessed over a window rather than instantaneously, because a burst
 * of packets and a genuinely over-full buffer look identical at a single point
 * in time. One second is long enough to span several burst/gap cycles.
 */
const DRIFT_WINDOW_MS = 1000;

/**
 * How far the window's *lowest* observed depth may exceed target before it
 * counts as surplus. Sized above normal jitter so ordinary variance never
 * triggers a trim.
 */
const DRIFT_MARGIN_MS = 15;

/**
 * Most that may be discarded per window. Real crystals differ by well under
 * 100 ppm, which accumulates ~0.1 ms per window, so this has roughly eighty
 * times the headroom actually needed — while staying small enough that a
 * correction is inaudible.
 */
const DRIFT_MAX_TRIM_MS = 8;

export interface JitterBufferStats {
  readonly bufferedMs: number;
  readonly targetMs: number;
  readonly underruns: number;
  readonly overflows: number;
  readonly resyncs: number;
  readonly playing: boolean;
}

export class JitterBuffer {
  private readonly sampleRate: number;
  private readonly channelCount: number;
  private readonly capacityFrames: number;
  // Not readonly: a quality preset retargets these while the buffer runs.
  private minTargetFrames: number;
  private maxTargetFrames: number;

  /** One ring per channel, planar — the layout Web Audio outputs want. */
  private readonly rings: Float32Array[];

  private writeIndex = 0;
  private readIndex = 0;
  private availableFrames = 0;

  private targetFrames: number;

  /**
   * False while refilling after a start or an underrun. Output is silent in
   * this state; playback resumes only once the target depth is reached, so a
   * recovery does not immediately underrun again.
   */
  private playing = false;

  private underruns = 0;
  private overflows = 0;

  /** Times the buffer was snapped back after running past its ceiling. */
  private resyncs = 0;

  /** Consecutive process() calls served without running dry. */
  private cleanCallCount = 0;

  /** Length of the drift observation window, in frames of playback. */
  private readonly driftWindowFrames: number;

  /** Lowest depth observed during the current drift window. */
  private troughFrames = Number.POSITIVE_INFINITY;

  private framesSinceDriftCheck = 0;

  constructor(options: JitterBufferOptions = DEFAULT_JITTER_OPTIONS) {
    this.sampleRate = options.sampleRate;
    this.channelCount = options.channelCount;
    this.capacityFrames = this.msToFrames(options.capacityMs);
    this.minTargetFrames = this.msToFrames(options.minTargetMs);
    this.maxTargetFrames = this.msToFrames(options.maxTargetMs);
    this.targetFrames = this.msToFrames(options.targetMs);
    this.driftWindowFrames = this.msToFrames(DRIFT_WINDOW_MS);

    this.rings = [];
    for (let channel = 0; channel < this.channelCount; channel++) {
      this.rings.push(new Float32Array(this.capacityFrames));
    }
  }

  /**
   * Appends one packet of planar audio.
   *
   * On overflow the oldest audio is discarded rather than the newest, for the
   * same reason the server drops its queue head: keeping the freshest audio is
   * what keeps playback anchored to live.
   */
  push(channels: readonly Float32Array[]): void {
    const frameCount = channels[0]?.length ?? 0;
    if (frameCount === 0) return;

    if (frameCount > this.capacityFrames) {
      // A single packet larger than the whole ring means the stream is
      // misconfigured; keeping only the tail is the best salvage available.
      this.overflows++;
      return;
    }

    const overflowFrames = this.availableFrames + frameCount - this.capacityFrames;
    if (overflowFrames > 0) {
      this.discard(overflowFrames);
      this.overflows++;
    }

    for (let channel = 0; channel < this.channelCount; channel++) {
      const source = channels[channel];
      if (source === undefined) continue;
      const ring = this.rings[channel]!;

      // The write may straddle the end of the ring, so it is done as up to two
      // contiguous copies rather than a per-sample loop.
      const firstChunk = Math.min(frameCount, this.capacityFrames - this.writeIndex);
      ring.set(source.subarray(0, firstChunk), this.writeIndex);
      if (firstChunk < frameCount) {
        ring.set(source.subarray(firstChunk), 0);
      }
    }

    this.writeIndex = (this.writeIndex + frameCount) % this.capacityFrames;
    this.availableFrames += frameCount;

    if (!this.playing && this.availableFrames >= this.targetFrames) {
      this.playing = true;
    }
  }

  /**
   * Fills [output] with the next block of audio.
   *
   * @returns true if real audio was written, false if silence was written
   *   because the buffer is still filling or has run dry.
   */
  read(output: readonly Float32Array[], frameCount: number): boolean {
    if (!this.playing) {
      this.writeSilence(output, frameCount, 0);
      return false;
    }

    if (this.availableFrames < frameCount) {
      // Underrun. Emit what we have, pad the rest, and stop playing so the
      // buffer refills to target before we try again.
      const partial = this.availableFrames;
      if (partial > 0) this.copyOut(output, partial, 0);
      this.writeSilence(output, frameCount - partial, partial);

      this.underruns++;
      this.cleanCallCount = 0;
      this.playing = false;
      this.growTarget();
      // The buffer just emptied, so any surplus the window had observed is
      // stale. Starting fresh stops a pre-underrun trough from provoking a trim
      // at the very moment the buffer is trying to refill.
      this.resetDriftWindow();
      return false;
    }

    this.copyOut(output, frameCount, 0);
    this.cleanCallCount++;
    this.maybeShrinkTarget();

    // Sample the trough *after* consuming, so it reflects the emptiest the
    // buffer actually got rather than its level before this block was drawn.
    this.troughFrames = Math.min(this.troughFrames, this.availableFrames);
    this.framesSinceDriftCheck += frameCount;
    if (this.framesSinceDriftCheck >= this.driftWindowFrames) {
      this.assessDrift();
    }

    return true;
  }

  /**
   * Retargets the buffer while it is running, for a quality-preset change.
   *
   * Lowering the target needs no special handling: drift correction trims the
   * surplus gradually, so latency slides down without a discontinuity.
   *
   * Raising it is the interesting case. A deeper target cannot fill itself —
   * the sender produces audio at exactly the rate the sound card consumes it,
   * so extra depth only ever accumulates during a refill. If the buffer already
   * holds enough, the new target simply takes effect the next time it refills.
   * If it does not, the only way to actually gain depth is to stop and refill
   * now, which costs a brief silence. That is the right trade: a listener who
   * just chose a more resilient preset is asking for depth, and paying for it
   * once is better than the setting quietly doing nothing until the next
   * dropout.
   */
  configure(targetMs: number, minTargetMs: number, maxTargetMs: number): void {
    this.minTargetFrames = this.msToFrames(minTargetMs);
    this.maxTargetFrames = this.msToFrames(maxTargetMs);

    const requested = this.msToFrames(targetMs);
    this.targetFrames = Math.min(
      this.maxTargetFrames,
      Math.max(this.minTargetFrames, requested),
    );

    if (this.playing && this.availableFrames < this.targetFrames) {
      this.playing = false;
    }

    // The window's trough describes a buffer that no longer exists.
    this.resetDriftWindow();
    this.cleanCallCount = 0;
  }

  stats(): JitterBufferStats {
    return {
      bufferedMs: this.framesToMs(this.availableFrames),
      targetMs: this.framesToMs(this.targetFrames),
      underruns: this.underruns,
      overflows: this.overflows,
      resyncs: this.resyncs,
      playing: this.playing,
    };
  }

  /** Drops all buffered audio, e.g. after a reconnect. */
  reset(): void {
    this.writeIndex = 0;
    this.readIndex = 0;
    this.availableFrames = 0;
    this.playing = false;
    this.cleanCallCount = 0;
    this.resetDriftWindow();
  }

  // ------------------------------------------------------------- internals

  private copyOut(
    output: readonly Float32Array[],
    frameCount: number,
    outputOffset: number,
  ): void {
    for (let channel = 0; channel < this.channelCount; channel++) {
      const destination = output[channel];
      if (destination === undefined) continue;
      const ring = this.rings[channel]!;

      const firstChunk = Math.min(frameCount, this.capacityFrames - this.readIndex);
      destination.set(
        ring.subarray(this.readIndex, this.readIndex + firstChunk),
        outputOffset,
      );
      if (firstChunk < frameCount) {
        destination.set(ring.subarray(0, frameCount - firstChunk), outputOffset + firstChunk);
      }
    }

    this.readIndex = (this.readIndex + frameCount) % this.capacityFrames;
    this.availableFrames -= frameCount;
  }

  private writeSilence(
    output: readonly Float32Array[],
    frameCount: number,
    outputOffset: number,
  ): void {
    if (frameCount <= 0) return;
    for (const channel of output) {
      channel.fill(0, outputOffset, outputOffset + frameCount);
    }
  }

  /** Advances the read pointer past [frameCount] frames without emitting them. */
  private discard(frameCount: number): void {
    const dropped = Math.min(frameCount, this.availableFrames);
    this.readIndex = (this.readIndex + dropped) % this.capacityFrames;
    this.availableFrames -= dropped;
  }

  /**
   * Corrects sustained upward drift, measured on the window's low-water mark.
   *
   * Two earlier designs were wrong in instructive ways, and this method is
   * shaped by both:
   *
   *  1. *Trim everything above a high threshold.* Produces a sawtooth — latency
   *     climbs, falls off a cliff, climbs again — and each cliff discards enough
   *     audio to be plainly audible.
   *  2. *Trim a few ms whenever the buffer is above a high-water mark.* Looks
   *     gentler, but it cannot tell a burst from a surplus. A normal Wi-Fi
   *     burst of five packets briefly fills the buffer, the trimmer eats the
   *     audio it was holding, and playback then underruns during the gap that
   *     follows — the buffer actively defeating its own purpose.
   *
   * The distinguishing signal is the *trough*: how low the buffer fell at its
   * emptiest during the window. A burst raises the peak but not the trough, so
   * it is correctly ignored. Real drift raises the trough too, because the
   * buffer never fully drains back down — and only then is trimming safe, since
   * the trough is by definition audio the buffer never needed.
   */
  private assessDrift(): void {
    const trough = this.troughFrames;
    const marginFrames = this.msToFrames(DRIFT_MARGIN_MS);
    const surplus = trough - this.targetFrames - marginFrames;

    this.resetDriftWindow();
    if (surplus <= 0) return;

    // A trough above the declared ceiling is not drift and not a burst. A burst
    // raises the peak but drains away between bursts, leaving the trough low;
    // only a stalled consumer leaves the *floor* itself above the maximum useful
    // depth. That happens routinely at startup, where an `AudioContext` can take
    // a couple of hundred milliseconds to begin pulling while packets pile up.
    //
    // Grinding that away at 8 ms per second would leave hundreds of
    // milliseconds of avoidable latency in place for half a minute, so it is
    // corrected in one step instead. The single discontinuity lands about a
    // second into playback, which is a far better trade than a long, quiet tax
    // on every stream.
    if (trough > this.maxTargetFrames) {
      this.discard(trough - this.targetFrames);
      this.resyncs++;
      return;
    }

    this.discard(Math.min(surplus, this.msToFrames(DRIFT_MAX_TRIM_MS)));
  }

  private resetDriftWindow(): void {
    this.framesSinceDriftCheck = 0;
    this.troughFrames = Number.POSITIVE_INFINITY;
  }

  /** Raises the target after an underrun. */
  private growTarget(): void {
    const step = this.msToFrames(10);
    this.targetFrames = Math.min(this.maxTargetFrames, this.targetFrames + step);
  }

  /**
   * Lowers the target after a long clean run.
   *
   * The threshold is expressed in process() calls rather than seconds because
   * that is the buffer's own clock — it has no access to wall time inside an
   * AudioWorklet. At 128 frames per call and 48 kHz, ~375 calls is one second,
   * so this shaves 1 ms off the target roughly every four seconds of clean
   * playback: slow enough to be inaudible, quick enough to recover from a
   * one-off glitch within a track.
   */
  private maybeShrinkTarget(): void {
    const cleanCallsBeforeShrink = 1500;
    if (this.cleanCallCount < cleanCallsBeforeShrink) return;

    this.cleanCallCount = 0;
    const step = this.msToFrames(1);
    this.targetFrames = Math.max(this.minTargetFrames, this.targetFrames - step);
  }

  private msToFrames(ms: number): number {
    return Math.max(1, Math.round((ms * this.sampleRate) / 1000));
  }

  private framesToMs(frames: number): number {
    return (frames * 1000) / this.sampleRate;
  }
}
