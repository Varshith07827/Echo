/**
 * Deterministic tests for the jitter buffer.
 *
 * The buffer is the one piece of the client whose correctness cannot be judged
 * by looking at the UI: a bug shows up as an occasional click, which is exactly
 * the kind of fault that a live mock server's own timing jitter would mask. So
 * it is driven here on a synthetic clock instead, where the packet arrival
 * pattern is exact and the assertions can be sharp.
 *
 * The compiled artifact is imported rather than the TypeScript source, so what
 * is tested is literally what ships in the APK.
 *
 *   npm test
 */

import test from 'node:test';
import assert from 'node:assert/strict';

import { JitterBuffer } from '../../android/app/src/main/assets/web/js/audio/jitter-buffer.js';

const SAMPLE_RATE = 48000;
const CHANNELS = 2;
/** Frames per network packet (20 ms). */
const PACKET_FRAMES = 960;
/** Frames per audio render quantum, matching an AudioWorklet block. */
const QUANTUM_FRAMES = 128;

const OPTIONS = {
  sampleRate: SAMPLE_RATE,
  channelCount: CHANNELS,
  targetMs: 40,
  minTargetMs: 20,
  maxTargetMs: 200,
  capacityMs: 1000,
};

function makePacket(frames = PACKET_FRAMES) {
  return [new Float32Array(frames).fill(0.5), new Float32Array(frames).fill(-0.5)];
}

function makeOutput(frames = QUANTUM_FRAMES) {
  return [new Float32Array(frames), new Float32Array(frames)];
}

/**
 * Runs the buffer against a producer/consumer schedule.
 *
 * @param packetsPerQuantumRatio how many packets arrive per rendered quantum.
 *   The balanced value is QUANTUM_FRAMES / PACKET_FRAMES; higher means the
 *   sender is running fast, lower means it is running slow.
 */
function simulate(buffer, quanta, packetsPerQuantumRatio) {
  const output = makeOutput();
  let packetCredit = 0;
  let silentBlocks = 0;
  const bufferedSamples = [];

  for (let i = 0; i < quanta; i++) {
    packetCredit += packetsPerQuantumRatio;
    while (packetCredit >= 1) {
      buffer.push(makePacket());
      packetCredit -= 1;
    }

    if (!buffer.read(output, QUANTUM_FRAMES)) silentBlocks++;
    bufferedSamples.push(buffer.stats().bufferedMs);
  }

  return { silentBlocks, bufferedSamples, stats: buffer.stats() };
}

/** The rate at which production exactly matches consumption. */
const BALANCED = QUANTUM_FRAMES / PACKET_FRAMES;

test('fills to target before playing, then plays continuously', () => {
  const buffer = new JitterBuffer(OPTIONS);
  const output = makeOutput();

  // Nothing buffered: must output silence rather than garbage.
  assert.equal(buffer.read(output, QUANTUM_FRAMES), false);
  assert.equal(output[0].every((sample) => sample === 0), true);

  // One 20 ms packet is below the 40 ms target, so still filling.
  buffer.push(makePacket());
  assert.equal(buffer.read(output, QUANTUM_FRAMES), false);

  // Two packets reaches the target and playback starts.
  buffer.push(makePacket());
  assert.equal(buffer.read(output, QUANTUM_FRAMES), true);
  assert.equal(output[0][0], 0.5);
  assert.equal(output[1][0], -0.5);
});

test('steady arrival plays without underruns and holds latency near target', () => {
  const buffer = new JitterBuffer(OPTIONS);
  const { stats, bufferedSamples } = simulate(buffer, 4000, BALANCED);

  assert.equal(stats.underruns, 0, 'a perfectly paced sender must never underrun');

  // Latency should settle near the 40 ms target and stay there.
  const settled = bufferedSamples.slice(1000);
  const max = Math.max(...settled);
  assert.ok(max < 80, `buffer should stay near target, peaked at ${max.toFixed(1)} ms`);
});

test('a fast sender is corrected gradually instead of in one large cut', () => {
  const buffer = new JitterBuffer(OPTIONS);
  // 0.3% fast. Real crystals differ by well under 0.01%, so this is already an
  // order of magnitude worse than any hardware Echo will meet.
  const { stats, bufferedSamples } = simulate(buffer, 20000, BALANCED * 1.003);

  const settled = bufferedSamples.slice(4000);
  const max = Math.max(...settled);
  assert.ok(max < 100, `drift must stay bounded, peaked at ${max.toFixed(1)} ms`);

  // The regression this guards: a trim-everything-at-once policy produces a
  // sawtooth, i.e. a large drop between consecutive blocks. Each correction
  // should be a few ms, never tens of ms.
  let largestDrop = 0;
  for (let i = 1; i < settled.length; i++) {
    largestDrop = Math.max(largestDrop, settled[i - 1] - settled[i]);
  }
  assert.ok(
    largestDrop < 12,
    `corrections must be gradual; largest single drop was ${largestDrop.toFixed(1)} ms`,
  );

  assert.equal(stats.underruns, 0, 'trimming must not cause underruns');
});

test('a slow sender underruns, and the target grows to compensate', () => {
  const buffer = new JitterBuffer(OPTIONS);
  const { stats } = simulate(buffer, 4000, BALANCED * 0.97);

  assert.ok(stats.underruns > 0, 'a starved buffer must report underruns');
  assert.ok(
    stats.targetMs > OPTIONS.targetMs,
    `target should adapt upward, stayed at ${stats.targetMs} ms`,
  );
  assert.ok(stats.targetMs <= OPTIONS.maxTargetMs, 'target must respect its ceiling');
});

test('bursty arrival is absorbed without dropouts', () => {
  const buffer = new JitterBuffer(OPTIONS);
  const output = makeOutput();
  let silentBlocks = 0;

  // Prime to target.
  buffer.push(makePacket());
  buffer.push(makePacket());

  // Five packets at once, then a long gap — a worse burst than Wi-Fi produces.
  for (let round = 0; round < 200; round++) {
    for (let i = 0; i < 5; i++) buffer.push(makePacket());
    // 5 packets = 100 ms = ~37.5 quanta of playback.
    for (let q = 0; q < 37; q++) {
      if (!buffer.read(output, QUANTUM_FRAMES)) silentBlocks++;
    }
  }

  assert.equal(silentBlocks, 0, 'bursts within capacity must not cause silence');
});

test('a stalled consumer is resynced in one step, not ground down slowly', () => {
  const buffer = new JitterBuffer(OPTIONS);

  // Reproduces AudioContext startup: packets keep arriving while nothing pulls.
  // 20 packets is 400 ms, double the 200 ms ceiling.
  for (let i = 0; i < 20; i++) buffer.push(makePacket());
  assert.ok(buffer.stats().bufferedMs > 350, 'the stall should have built a backlog');

  // The consumer starts. Once a full drift window has been observed, the
  // backlog is recognised as a stall rather than as jitter tolerance.
  const { stats } = simulate(buffer, 500, BALANCED);

  assert.ok(stats.resyncs > 0, 'the resync must be reported');
  assert.ok(
    stats.bufferedMs < 100,
    `backlog should be gone within a second, left ${stats.bufferedMs.toFixed(1)} ms`,
  );

  // Crucially it recovers in one window, not the ~30 s that 8 ms/s would take.
  const { stats: after } = simulate(buffer, 2000, BALANCED);
  assert.equal(after.underruns, stats.underruns, 'the resync must not cause underruns later');
});

test('normal deep buffering is not mistaken for a stall', () => {
  // Resilient-style settings: a 400 ms ceiling must genuinely allow a deep
  // buffer, or the preset would be silently undone by the resync.
  const buffer = new JitterBuffer({ ...OPTIONS, targetMs: 120, minTargetMs: 60, maxTargetMs: 400 });

  // 15 packets = 300 ms, deep but inside the declared operating range.
  for (let i = 0; i < 15; i++) buffer.push(makePacket());
  const { stats } = simulate(buffer, 2000, BALANCED);

  assert.equal(stats.resyncs, 0, 'within the ceiling is not a stall');
  assert.ok(
    stats.bufferedMs > 100,
    `deep buffering must survive, kept ${stats.bufferedMs.toFixed(1)} ms`,
  );
});

test('raising the target mid-stream refills rather than doing nothing', () => {
  const buffer = new JitterBuffer(OPTIONS);
  const output = makeOutput();

  buffer.push(makePacket());
  buffer.push(makePacket());
  assert.equal(buffer.read(output, QUANTUM_FRAMES), true);

  // Switching to a deeper preset while only ~40 ms is buffered.
  buffer.configure(120, 60, 400);
  assert.equal(buffer.stats().targetMs, 120);

  // It must stop and refill; carrying on would leave the new depth unachieved.
  assert.equal(buffer.read(output, QUANTUM_FRAMES), false);

  for (let i = 0; i < 7; i++) buffer.push(makePacket());
  assert.equal(buffer.read(output, QUANTUM_FRAMES), true);
});

test('lowering the target mid-stream keeps playing', () => {
  const buffer = new JitterBuffer({ ...OPTIONS, targetMs: 120, minTargetMs: 60, maxTargetMs: 400 });
  const output = makeOutput();

  for (let i = 0; i < 7; i++) buffer.push(makePacket());
  assert.equal(buffer.read(output, QUANTUM_FRAMES), true);

  // Going to a tighter preset must not introduce a gap — this is the switch a
  // user makes while listening, so it has to be seamless.
  buffer.configure(20, 15, 80);
  assert.equal(buffer.read(output, QUANTUM_FRAMES), true);
  assert.equal(buffer.stats().targetMs, 20);
});

test('reset clears buffered audio and re-arms the fill phase', () => {
  const buffer = new JitterBuffer(OPTIONS);
  const output = makeOutput();

  buffer.push(makePacket());
  buffer.push(makePacket());
  assert.equal(buffer.read(output, QUANTUM_FRAMES), true);

  buffer.reset();
  assert.equal(buffer.stats().bufferedMs, 0);
  // After a reset the buffer must refill before playing, not resume instantly.
  assert.equal(buffer.read(output, QUANTUM_FRAMES), false);
});

test('overflow discards the oldest audio, keeping playback anchored to live', () => {
  const buffer = new JitterBuffer({ ...OPTIONS, capacityMs: 100 });

  // Push well past the 100 ms ring capacity.
  for (let i = 0; i < 20; i++) buffer.push(makePacket());

  const stats = buffer.stats();
  assert.ok(stats.overflows > 0, 'exceeding capacity must be reported');
  assert.ok(stats.bufferedMs <= 100, 'buffered audio must never exceed capacity');
});
