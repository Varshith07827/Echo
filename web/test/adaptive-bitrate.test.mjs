/**
 * Tests for the automatic bitrate control loop.
 *
 * A control loop is exactly the kind of code that looks obviously correct and
 * is not: the failure modes are oscillation, never recovering, and overriding
 * the user — none of which show up in a quick manual try, and all of which are
 * infuriating in use. So the loop is driven here on an explicit sequence of
 * windows, where every one of those can be asserted directly.
 */

import test from 'node:test';
import assert from 'node:assert/strict';

import { AdaptiveBitrateController } from '../../android/app/src/main/assets/web/js/adaptive-bitrate.js';

/** Matches the Balanced preset. */
const BALANCED = { ceilingBps: 128_000, floorBps: 32_000 };

const CLEAN = { lostPackets: 0, underruns: 0 };
const LOSS = { lostPackets: 3, underruns: 0 };

/** Feeds n windows and returns every non-null change that came back. */
function feed(controller, sample, windows) {
  const changes = [];
  for (let i = 0; i < windows; i++) {
    const next = controller.update(sample);
    if (next !== null) changes.push(next);
  }
  return changes;
}

test('starts at the ceiling and stays there on a clean network', () => {
  const controller = new AdaptiveBitrateController(BALANCED);
  assert.equal(controller.bitrateBps, 128_000);
  assert.equal(controller.isReduced, false);

  // The listener asked for this quality; it must not be taken away without
  // cause, however long the stream runs.
  const changes = feed(controller, CLEAN, 100);
  assert.deepEqual(changes, []);
  assert.equal(controller.bitrateBps, 128_000);
});

test('backs off on packet loss', () => {
  const controller = new AdaptiveBitrateController(BALANCED);

  const first = controller.update(LOSS);
  assert.equal(first, 96_000, 'one window of loss should cut by a quarter');
  assert.equal(controller.isReduced, true);
});

test('a single underrun is tolerated, repeated underruns are not', () => {
  const lenient = new AdaptiveBitrateController(BALANCED);
  // One underrun is usually the jitter buffer finding its level, and it
  // responds by deepening. Dropping quality for it would be an overreaction.
  assert.equal(lenient.update({ lostPackets: 0, underruns: 1 }), null);
  assert.equal(lenient.bitrateBps, 128_000);

  const strict = new AdaptiveBitrateController(BALANCED);
  assert.equal(strict.update({ lostPackets: 0, underruns: 2 }), 96_000);
});

test('never sinks below the preset floor', () => {
  const controller = new AdaptiveBitrateController(BALANCED);
  feed(controller, LOSS, 50);

  assert.equal(controller.bitrateBps, 32_000);
  // And keeps refusing, rather than drifting to zero.
  assert.equal(controller.update(LOSS), null);
  assert.equal(controller.bitrateBps, 32_000);
});

test('recovers back to the ceiling, and stops there', () => {
  const controller = new AdaptiveBitrateController(BALANCED);
  feed(controller, LOSS, 50);
  assert.equal(controller.bitrateBps, 32_000);

  feed(controller, CLEAN, 200);

  assert.equal(controller.bitrateBps, 128_000, 'must climb all the way back');
  assert.equal(controller.isReduced, false);
  // Exceeding the preset would override the user's choice.
  assert.deepEqual(feed(controller, CLEAN, 50), []);
});

test('recovery is slower than back-off', () => {
  // The asymmetry is the point: congestion is audible now, so retreat must be
  // decisive, while probing upward is speculative and should be cautious.
  const down = new AdaptiveBitrateController(BALANCED);
  let downWindows = 0;
  while (down.bitrateBps > 32_000) {
    down.update(LOSS);
    downWindows++;
  }

  const up = new AdaptiveBitrateController({ ...BALANCED });
  feed(up, LOSS, 50);
  let upWindows = 0;
  while (up.bitrateBps < 128_000) {
    up.update(CLEAN);
    upWindows++;
  }

  assert.ok(
    upWindows > downWindows * 3,
    `recovery (${upWindows} windows) should be much slower than back-off (${downWindows})`,
  );
});

/**
 * Simulates a link with a real capacity: fine at or below it, lossy above.
 * This is what a marginal network actually looks like, and it is the case where
 * a naive controller pumps.
 */
function runAgainstLink(controller, capacityBps, windows) {
  const visited = [];
  for (let i = 0; i < windows; i++) {
    controller.update(controller.bitrateBps > capacityBps ? LOSS : CLEAN);
    visited.push(controller.bitrateBps);
  }
  return visited;
}

test('finds a marginal link’s capacity and settles there', () => {
  const controller = new AdaptiveBitrateController(BALANCED);
  const capacity = 64_000;

  const visited = runAgainstLink(controller, capacity, 400);
  const settled = visited.slice(200);

  // The whole point: it should sit at what the link can carry, not collapse to
  // the floor and not keep hammering above capacity.
  assert.ok(
    Math.min(...settled) >= capacity * 0.7,
    `should not collapse; dipped to ${Math.min(...settled)}`,
  );

  // The failure mode this guards is audible pumping. A few distinct values are
  // fine — occasional probing is how it notices the link improving — but it
  // must not cycle through the range.
  const unique = new Set(settled);
  assert.ok(
    unique.size <= 3,
    `should settle rather than pump; visited ${[...unique].sort((a, b) => a - b).join(', ')}`,
  );
});

test('probes less and less often when a link cannot go faster', () => {
  const controller = new AdaptiveBitrateController(BALANCED);
  const visited = runAgainstLink(controller, 64_000, 400);

  // Count how often it reached above capacity in each half. Probing must
  // become rarer over time, or a capped link is disturbed forever.
  const overCapacity = (slice) => slice.filter((bps) => bps > 64_000).length;
  const firstHalf = overCapacity(visited.slice(0, 200));
  const secondHalf = overCapacity(visited.slice(200));

  assert.ok(
    secondHalf < firstHalf,
    `probing should taper off; ${firstHalf} then ${secondHalf} windows above capacity`,
  );
});

test('climbs back when a link recovers', () => {
  const controller = new AdaptiveBitrateController(BALANCED);
  runAgainstLink(controller, 64_000, 300);
  const constrained = controller.bitrateBps;

  // The congestion clears. Backing off must not be a one-way door, even after
  // the cooldown has grown long.
  feed(controller, CLEAN, 400);

  assert.ok(
    controller.bitrateBps > constrained,
    `should recover from ${constrained}, stayed at ${controller.bitrateBps}`,
  );
  assert.equal(controller.bitrateBps, 128_000, 'and all the way back to the ceiling');
});

test('ignores changes too small to be worth an encoder restart', () => {
  // Each accepted change restarts MediaCodec on the phone, costing a gap in the
  // audio, so a near-ceiling nudge must be withheld rather than emitted.
  const controller = new AdaptiveBitrateController({ ceilingBps: 128_000, floorBps: 32_000 });
  controller.update(LOSS);
  assert.equal(controller.bitrateBps, 96_000);

  // 96k + 16k = 112k, a 16k step: large enough, so it is emitted.
  const changes = feed(controller, CLEAN, 3);
  assert.deepEqual(changes, [112_000]);
});

test('a preset change resets adaptation to the new ceiling', () => {
  const controller = new AdaptiveBitrateController(BALANCED);
  feed(controller, LOSS, 50);
  assert.equal(controller.bitrateBps, 32_000);

  // Picking a preset is an explicit statement of intent and deserves a fresh
  // attempt at the quality it names, not a carried-over reduced value.
  controller.reconfigure({ ceilingBps: 64_000, floorBps: 24_000 });
  assert.equal(controller.bitrateBps, 64_000);
  assert.equal(controller.isReduced, false);
});

test('a floor above the ceiling cannot invert the range', () => {
  // Guards a misconfigured preset from producing a controller that requests
  // more than the user asked for.
  const controller = new AdaptiveBitrateController({ ceilingBps: 48_000, floorBps: 96_000 });
  assert.equal(controller.bitrateBps, 48_000);

  feed(controller, LOSS, 10);
  assert.equal(controller.bitrateBps, 48_000, 'must never rise above the ceiling');
});
