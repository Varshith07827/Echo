/**
 * Automatic bitrate control.
 *
 * ## Why this lives on the client
 *
 * The phone is the encoder, so the obvious place for a control loop is the
 * server. It is the wrong place. The signals that matter — did *this* listener
 * lose packets, did *this* listener hear a gap — are per client, and the client
 * is the only side that observes them directly. Putting the loop here also
 * means no new protocol message: the client already requests a bitrate with
 * `setQuality`, and the server already arbitrates between listeners by taking
 * the lowest request. Adaptive bitrate is therefore a pure addition to one
 * side, with the wire format untouched.
 *
 * ## The signals
 *
 * **Sequence gaps** are the strong one. Echo runs over TCP, so packets are not
 * lost in transit — a gap means the *server* discarded queued packets for this
 * client because its socket would not drain (PROTOCOL.md §5). That is a direct
 * statement that the link cannot carry the current bitrate.
 *
 * **Underruns** are the weaker one, and the one the listener actually hears.
 * They have causes bitrate cannot fix (main-thread jank, a stalled sender), so
 * they are treated as corroborating evidence rather than as a trigger on their
 * own — the jitter buffer already responds to them by deepening.
 *
 * ## Why AIMD
 *
 * Decrease multiplicatively, increase additively — the same shape TCP uses, and
 * for the same reason: congestion is happening *now* and is audible, so backing
 * off must be decisive, whereas probing upward is speculative and should cost
 * nothing if it is wrong. It also mirrors the asymmetry already in the jitter
 * buffer, which raises its target instantly on an underrun and lowers it slowly.
 *
 * Plain AIMD is not quite enough, though. On a link that is fine at 64 kbps and
 * not at 80, it pumps: probe up, lose packets, multiply down, climb back, repeat
 * — a 25 % quality swing every few seconds, which is more irritating than simply
 * sitting at the lower rate. Two refinements fix that, and both come from
 * keeping information plain AIMD discards:
 *
 *  - **A failed probe reverts to the level that worked**, rather than
 *    multiplying blindly downward. We just demonstrated that the previous rate
 *    was fine, so throwing that away and dropping 25 % below it is needless.
 *  - **Each failed probe doubles the wait before the next one.** A link that
 *    cannot go faster is asked less and less often, so the excursions become
 *    rare instead of rhythmic.
 *
 * Together these converge on the link's actual capacity and stay there.
 *
 * ## What it will not do
 *
 * It never exceeds the preset's bitrate, and never changes codec. The preset is
 * the user's stated intent; adaptation may only retreat from it under
 * demonstrated pressure and then recover back toward it. Automation that
 * overrides a deliberate choice is worse than no automation.
 */

export interface AdaptiveBitrateOptions {
  /** The preset's bitrate. Adaptation never goes above this. */
  readonly ceilingBps: number;
  /** The lowest this preset is willing to sink to. */
  readonly floorBps: number;
}

/** What happened since the last evaluation. */
export interface NetworkSample {
  /** Packets the server dropped for us, detected as sequence gaps. */
  readonly lostPackets: number;
  /** Times the jitter buffer ran dry. */
  readonly underruns: number;
}

/**
 * Multiplicative decrease factor. 0.75 reaches the floor from 128 kbps in four
 * steps — fast enough to stop audible trouble within a few seconds, gradual
 * enough that a single unlucky sample does not collapse quality.
 */
const DECREASE_FACTOR = 0.75;

/**
 * Additive increase step. Larger than [MIN_CHANGE_BPS] so that every probe is
 * actually worth an encoder restart on the phone.
 */
const INCREASE_STEP_BPS = 16_000;

/**
 * Clean evaluations before the first upward probe. At a 3 s cadence, 9 s.
 */
const BASE_PROBE_COOLDOWN = 3;

/**
 * Ceiling on the probe cooldown, in evaluations. At a 3 s cadence this is two
 * minutes — rare enough that a link which genuinely cannot go faster is barely
 * disturbed, frequent enough to notice when conditions improve.
 */
const MAX_PROBE_COOLDOWN = 40;

/**
 * Changes smaller than this are not worth requesting. Each accepted change
 * costs a `MediaCodec` restart on the phone and therefore a small gap in the
 * audio, so the loop must not chase noise.
 */
const MIN_CHANGE_BPS = 8_000;

/**
 * Underruns tolerated in one evaluation before they count as pressure.
 *
 * A single underrun is usually the jitter buffer finding its level, and it
 * responds by deepening. Two or more in one window is a pattern.
 */
const UNDERRUN_PRESSURE_THRESHOLD = 2;

export class AdaptiveBitrateController {
  private ceilingBps: number;
  private floorBps: number;
  private currentBps: number;
  private cleanEvaluations = 0;

  /**
   * The rate we stepped up from, while an upward probe is outstanding. Null
   * when the current rate is considered settled rather than speculative.
   */
  private preProbeBps: number | null = null;

  private probeCooldown = BASE_PROBE_COOLDOWN;

  constructor(options: AdaptiveBitrateOptions) {
    this.ceilingBps = options.ceilingBps;
    this.floorBps = Math.min(options.floorBps, options.ceilingBps);
    // Start optimistic. The listener asked for this quality; make them prove
    // the network cannot carry it before taking it away.
    this.currentBps = this.ceilingBps;
  }

  get bitrateBps(): number {
    return this.currentBps;
  }

  /** True when adaptation has pulled below what the preset asked for. */
  get isReduced(): boolean {
    return this.currentBps < this.ceilingBps;
  }

  /**
   * Applies a new preset's bounds.
   *
   * Resets to the new ceiling rather than carrying the adapted value across:
   * choosing a preset is an explicit statement of intent, and it deserves a
   * fresh attempt at the quality it names even if the previous one was
   * struggling.
   */
  reconfigure(options: AdaptiveBitrateOptions): void {
    this.ceilingBps = options.ceilingBps;
    this.floorBps = Math.min(options.floorBps, options.ceilingBps);
    this.currentBps = this.ceilingBps;
    this.cleanEvaluations = 0;
    this.preProbeBps = null;
    this.probeCooldown = BASE_PROBE_COOLDOWN;
  }

  /**
   * Folds in one evaluation window.
   *
   * @returns the new bitrate to request, or `null` when nothing changed by
   *   enough to be worth acting on.
   */
  update(sample: NetworkSample): number | null {
    const previous = this.currentBps;

    if (this.isUnderPressure(sample)) {
      this.handlePressure();
    } else {
      this.handleCleanWindow();
    }

    const delta = Math.abs(this.currentBps - previous);
    if (delta === 0) return null;

    if (delta < MIN_CHANGE_BPS) {
      // Too small to be worth an encoder restart. Roll it back so the change
      // accumulates into a later, larger step instead of being lost.
      this.currentBps = previous;
      return null;
    }

    return this.currentBps;
  }

  /**
   * Backs off, using what the last probe told us.
   *
   * If a probe is outstanding, this pressure is almost certainly the probe's
   * own doing — so the honest response is to undo it and wait longer next time,
   * not to punish the rate that was working before it.
   */
  private handlePressure(): void {
    this.cleanEvaluations = 0;

    if (this.preProbeBps !== null) {
      this.currentBps = this.preProbeBps;
      this.preProbeBps = null;
      this.probeCooldown = Math.min(MAX_PROBE_COOLDOWN, this.probeCooldown * 2);
      return;
    }

    // Pressure with no probe outstanding means the link itself deteriorated at
    // a rate it was previously sustaining. Cut decisively, and be willing to
    // probe again soon — conditions have changed, so old evidence is stale.
    this.currentBps = Math.max(this.floorBps, Math.round(this.currentBps * DECREASE_FACTOR));
    this.probeCooldown = BASE_PROBE_COOLDOWN;
  }

  private handleCleanWindow(): void {
    this.cleanEvaluations++;
    if (this.cleanEvaluations < this.probeCooldown) return;

    this.cleanEvaluations = 0;

    if (this.preProbeBps !== null) {
      // The probe survived a full cooldown. Accept the new rate, and shorten
      // the wait so a recovering link climbs back at an increasing pace.
      this.preProbeBps = null;
      this.probeCooldown = Math.max(BASE_PROBE_COOLDOWN, Math.floor(this.probeCooldown / 2));
      return;
    }

    if (this.currentBps >= this.ceilingBps) return;

    this.preProbeBps = this.currentBps;
    this.currentBps = Math.min(this.ceilingBps, this.currentBps + INCREASE_STEP_BPS);
  }

  /**
   * Whether the link is showing strain.
   *
   * A sequence gap is sufficient on its own — over TCP it can only mean the
   * server gave up on queued audio for this client. Underruns need to be
   * repeated, because one is ordinary and the jitter buffer already handles it.
   */
  private isUnderPressure(sample: NetworkSample): boolean {
    return sample.lostPackets > 0 || sample.underruns >= UNDERRUN_PRESSURE_THRESHOLD;
  }
}
