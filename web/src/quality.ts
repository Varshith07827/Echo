/**
 * Quality presets.
 *
 * A preset bundles the three independent knobs that actually determine how the
 * stream feels, so the user picks an outcome rather than tuning parameters they
 * would have to understand first:
 *
 *  1. **Codec** — Opus or PCM. Changing it needs a reconnect, because the codec
 *     is negotiated at connect time (PROTOCOL.md §3.3) and the decoder is
 *     already configured for the old one.
 *  2. **Opus bitrate** — a request to the phone's encoder, shared with any other
 *     Opus listener. Lowest request wins (PROTOCOL.md §4.2).
 *  3. **Jitter buffer depth** — purely local, and by far the biggest lever on
 *     both latency and stutter.
 *
 * The presets are chosen so that each is the best answer to a question a real
 * listener actually has, rather than being three points on one slider:
 * *"it's out of sync with the video"*, *"it keeps stuttering"*, *"I want it to
 * sound perfect"*.
 */

import { CodecToken, PayloadType } from './protocol.js';

export interface QualityPreset {
  readonly id: string;
  readonly label: string;
  /** One-line explanation shown under the control. */
  readonly description: string;
  /** Codec tokens to offer, most preferred first. */
  readonly codecs: readonly string[];
  /**
   * Requested Opus bitrate, or null for presets that do not use Opus.
   *
   * This is a ceiling as well as a starting point: automatic adaptation may
   * retreat below it under network pressure, but never above it.
   */
  readonly opusBitrateBps: number | null;
  /**
   * How far adaptation may sink under sustained pressure. Null disables
   * adaptation for this preset.
   */
  readonly minOpusBitrateBps: number | null;
  readonly targetMs: number;
  readonly minTargetMs: number;
  readonly maxTargetMs: number;
}

const OPUS = CodecToken[PayloadType.OPUS];
const PCM = CodecToken[PayloadType.PCM_S16LE];

export const QUALITY_PRESETS: readonly QualityPreset[] = [
  {
    id: 'low-latency',
    label: 'Low latency',
    description: 'Tightest sync, for watching video. Less tolerant of a weak signal.',
    // PCM is still listed as a fallback: a preset must never be the reason a
    // stream fails to start.
    codecs: [OPUS, PCM],
    opusBitrateBps: 128_000,
    // A high floor on purpose: this preset exists for sync, and dropping the
    // bitrate does nothing for latency. If the link cannot carry 48 kbps the
    // problem is not something bitrate can solve.
    minOpusBitrateBps: 48_000,
    // A 15 ms floor is about two render quanta plus slack — below that,
    // ordinary scheduling jitter alone causes underruns.
    targetMs: 20,
    minTargetMs: 15,
    maxTargetMs: 80,
  },
  {
    id: 'balanced',
    label: 'Balanced',
    description: 'The default. Low latency with enough buffer to ride out Wi-Fi hiccups.',
    codecs: [OPUS, PCM],
    opusBitrateBps: 128_000,
    // 32 kbps stereo Opus is unmistakably compressed but entirely listenable —
    // the right trade when the alternative is dropouts.
    minOpusBitrateBps: 32_000,
    targetMs: 40,
    minTargetMs: 20,
    maxTargetMs: 200,
  },
  {
    id: 'resilient',
    label: 'Resilient',
    description: 'For a weak or busy network. Noticeably delayed, but it will not stutter.',
    codecs: [OPUS, PCM],
    // Halving the bitrate matters more than it sounds: on a congested network
    // the win is fewer retransmissions, not fidelity.
    opusBitrateBps: 64_000,
    // This preset is already the answer to a bad network, so it is allowed to
    // sink furthest.
    minOpusBitrateBps: 24_000,
    targetMs: 120,
    minTargetMs: 60,
    maxTargetMs: 400,
  },
  {
    id: 'lossless',
    label: 'Lossless',
    description: 'Uncompressed PCM at 1.5 Mbps. Best on a strong network, hardest on the battery.',
    // PCM only. Offering Opus as a fallback would silently defeat the one thing
    // this preset exists to guarantee.
    codecs: [PCM],
    opusBitrateBps: null,
    // No adaptation. "Lossless" that quietly switches to a lossy codec would be
    // a lie, and the codec cannot change without a reconnect anyway.
    minOpusBitrateBps: null,
    targetMs: 40,
    minTargetMs: 20,
    maxTargetMs: 200,
  },
];

export const DEFAULT_PRESET_ID = 'balanced';

export function findPreset(id: string | null): QualityPreset {
  const match = QUALITY_PRESETS.find((preset) => preset.id === id);
  return match ?? QUALITY_PRESETS.find((p) => p.id === DEFAULT_PRESET_ID)!;
}

/**
 * Whether moving between two presets requires reconnecting.
 *
 * Only a codec change does. Bitrate and buffer depth both apply to a live
 * stream, so switching between Opus presets is seamless — and it is worth
 * keeping it that way, because that is the switch a user makes while
 * troubleshooting a stutter.
 */
export function needsReconnect(from: QualityPreset, to: QualityPreset): boolean {
  return from.codecs[0] !== to.codecs[0];
}

const STORAGE_KEY = 'echo.preset';

/**
 * Remembers the choice across reloads.
 *
 * Wrapped in try/catch because `localStorage` throws rather than degrading in
 * private-browsing modes and under some storage policies — and a preference
 * that cannot be saved must not stop the page from loading.
 */
export function loadPresetId(): string {
  try {
    return window.localStorage.getItem(STORAGE_KEY) ?? DEFAULT_PRESET_ID;
  } catch {
    return DEFAULT_PRESET_ID;
  }
}

export function savePresetId(id: string): void {
  try {
    window.localStorage.setItem(STORAGE_KEY, id);
  } catch {
    // Preference is session-only. Not worth surfacing.
  }
}
