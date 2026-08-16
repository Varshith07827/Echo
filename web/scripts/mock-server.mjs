#!/usr/bin/env node
/**
 * A mock Echo phone, for developing the browser client without an Android
 * device.
 *
 * It implements the server half of `shared/protocol/PROTOCOL.md` exactly: the
 * same `hello`, the same 12-byte binary header, the same stats and pong
 * messages, at the same 20 ms cadence. The only difference from the real phone
 * is the audio itself, which is a generated tone rather than captured playback.
 *
 * Because it is protocol-accurate, a client that works here works against the
 * phone — which makes it the fastest way to iterate on the UI, the jitter
 * buffer, and the reconnect logic.
 *
 *   npm run mock
 *   open http://localhost:8080
 */

import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { extname, join, normalize, resolve } from 'node:path';
import { dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { WebSocketServer } from 'ws';
import OpusScript from 'opusscript';

const webRoot = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const assetRoot = resolve(webRoot, '../android/app/src/main/assets/web');

const PORT = Number(process.env['PORT'] ?? 8080);

/**
 * Percentage of packets to discard, for exercising the client's loss handling.
 *
 * Dropping a packet here means *not sending it while still advancing the
 * sequence number*, which is precisely what the phone does when a client's
 * outbound queue overflows (PROTOCOL.md §5). That makes it a faithful way to
 * test gap detection and automatic bitrate adaptation, neither of which can be
 * exercised on a healthy loopback connection.
 *
 *   MOCK_DROP_PERCENT=3 npm run mock
 */
const DROP_PERCENT = Number(process.env['MOCK_DROP_PERCENT'] ?? 0);

/**
 * Only drop above this bitrate, simulating a link with a real capacity rather
 * than one that is uniformly broken. Adaptation should find this level.
 *
 *   MOCK_LINK_CAPACITY_BPS=64000 MOCK_DROP_PERCENT=5 npm run mock
 */
const LINK_CAPACITY_BPS = Number(process.env['MOCK_LINK_CAPACITY_BPS'] ?? 0);

// Must match EchoConfig.kt.
const SAMPLE_RATE = 48000;
const CHANNEL_COUNT = 2;
const PACKET_DURATION_MS = 20;
const FRAMES_PER_PACKET = (SAMPLE_RATE * PACKET_DURATION_MS) / 1000;
const HEADER_BYTES = 12;
const MAGIC = 0xecc0;
const PROTOCOL_VERSION = 1;
const PAYLOAD_TYPE_PCM = 0x01;
const PAYLOAD_TYPE_OPUS = 0x02;
const OPUS_BITRATE = 128000;

/** libopus OPUS_SET_BITRATE_REQUEST. */
const OPUS_SET_BITRATE = 4002;

/** Clamp bounds for a client-requested bitrate, matching EchoConfig.kt. */
const MIN_BITRATE = 24000;
const MAX_BITRATE = 256000;

/**
 * libopus's lookahead at 48 kHz, in samples. The encoder emits this many
 * priming samples before real audio, and a decoder given an OpusHead discards
 * them. opusscript exposes no CTL *getter*, so the library's documented default
 * is used — the same 6.5 ms every standard libopus build reports.
 */
const OPUS_PRE_SKIP_SAMPLES = 312;

/**
 * Builds the RFC 7845 Identification Header.
 *
 * The real phone gets this from MediaCodec's `csd-0`; here it is constructed by
 * hand so the mock hands clients a header of exactly the same shape. Channel
 * mapping family 0 covers mono and stereo, which is all Echo sends, and makes
 * the header 19 bytes.
 */
function buildOpusHead(channelCount, sampleRate) {
  const head = Buffer.alloc(19);
  head.write('OpusHead', 0, 'ascii');
  head.writeUInt8(1, 8); // version
  head.writeUInt8(channelCount, 9);
  head.writeUInt16LE(OPUS_PRE_SKIP_SAMPLES, 10);
  head.writeUInt32LE(sampleRate, 12);
  head.writeInt16LE(0, 16); // output gain
  head.writeUInt8(0, 18); // channel mapping family
  return head;
}

const CONTENT_TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.map': 'application/json; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
};

const httpServer = createServer(async (request, response) => {
  const url = new URL(request.url ?? '/', `http://${request.headers.host}`);

  if (url.pathname === '/health') {
    response.writeHead(200, { 'content-type': 'application/json' });
    response.end(JSON.stringify({ service: 'echo-mock', protocolVersion: PROTOCOL_VERSION }));
    return;
  }

  const relative = url.pathname === '/' ? 'index.html' : url.pathname.slice(1);
  // normalize + prefix check keeps `..` from escaping the asset root, mirroring
  // WebAssets.sanitize on the Android side.
  const filePath = join(assetRoot, normalize(relative));
  if (!filePath.startsWith(assetRoot)) {
    response.writeHead(403).end('Forbidden');
    return;
  }

  try {
    const body = await readFile(filePath);
    response.writeHead(200, {
      'content-type': CONTENT_TYPES[extname(filePath)] ?? 'application/octet-stream',
      'cache-control': 'no-store',
    });
    response.end(body);
  } catch {
    response.writeHead(404).end('Not found');
  }
});

const wss = new WebSocketServer({ server: httpServer, path: '/audio' });

wss.on('connection', (socket, request) => {
  // Codec negotiation, mirroring PROTOCOL.md §3.3: the client's preference
  // order wins, and a client that sends nothing gets PCM.
  const requested = new URL(request.url, 'http://localhost').searchParams.get('codecs');
  const preferences = (requested ?? 'pcm').split(',').map((token) => token.trim().toLowerCase());
  const useOpus = preferences.includes('opus');

  let encoder = null;
  let opusHead = null;
  let effectiveBitrate = useOpus ? OPUS_BITRATE : null;
  if (useOpus) {
    encoder = new OpusScript(SAMPLE_RATE, CHANNEL_COUNT, OpusScript.Application.AUDIO);
    encoder.encoderCTL(OPUS_SET_BITRATE, OPUS_BITRATE);
    opusHead = buildOpusHead(CHANNEL_COUNT, SAMPLE_RATE);
  }

  console.log(`mock: client connected (codec=${useOpus ? 'opus' : 'pcm'})`);

  let sequence = 0;
  let packetsSent = 0;
  let bytesSent = 0;
  let droppedPackets = 0;
  let bytesAtLastTick = 0;
  const startedAt = Date.now();

  // Phase accumulates across packets so the tone is continuous — a phase reset
  // every packet would produce a 50 Hz buzz that masks real glitches.
  let phase = 0;

  socket.send(
    JSON.stringify({
      type: 'hello',
      protocolVersion: PROTOCOL_VERSION,
      serverName: 'Mock Phone',
      payloadType: useOpus ? PAYLOAD_TYPE_OPUS : PAYLOAD_TYPE_PCM,
      codec: useOpus ? 'opus' : 'pcm',
      sampleRate: SAMPLE_RATE,
      channelCount: CHANNEL_COUNT,
      bitsPerSample: 16,
      framesPerPacket: FRAMES_PER_PACKET,
      packetDurationMs: PACKET_DURATION_MS,
      nominalBitrateBps: useOpus ? OPUS_BITRATE : SAMPLE_RATE * CHANNEL_COUNT * 16,
      ...(opusHead === null ? {} : { opusHead: opusHead.toString('base64') }),
    }),
  );

  /** Generates one 20 ms stereo tone packet as interleaved PCM_S16LE. */
  function generatePcm() {
    const pcm = Buffer.allocUnsafe(FRAMES_PER_PACKET * CHANNEL_COUNT * 2);

    // 440 Hz left, 660 Hz right — distinct per channel so a channel-swap or a
    // mono downmix bug is immediately audible.
    for (let i = 0; i < FRAMES_PER_PACKET; i++) {
      const t = phase + i / SAMPLE_RATE;
      const left = Math.sin(2 * Math.PI * 440 * t) * 0.25;
      const right = Math.sin(2 * Math.PI * 660 * t) * 0.25;
      pcm.writeInt16LE(Math.round(left * 32767), i * 4);
      pcm.writeInt16LE(Math.round(right * 32767), i * 4 + 2);
    }
    phase += FRAMES_PER_PACKET / SAMPLE_RATE;
    return pcm;
  }

  function sendPacket() {
    const pcm = generatePcm();
    const payload = encoder === null ? pcm : Buffer.from(encoder.encode(pcm, FRAMES_PER_PACKET));

    const frame = Buffer.allocUnsafe(HEADER_BYTES + payload.length);
    frame.writeUInt16BE(MAGIC, 0);
    frame.writeUInt8(PROTOCOL_VERSION, 2);
    frame.writeUInt8(encoder === null ? PAYLOAD_TYPE_PCM : PAYLOAD_TYPE_OPUS, 3);
    frame.writeUInt32BE(sequence, 4);
    frame.writeUInt32BE((Date.now() - startedAt) & 0xffffffff, 8);
    payload.copy(frame, HEADER_BYTES);

    // The sequence number advances whether or not the packet goes out — that is
    // what makes the loss visible to the client as a gap.
    sequence++;

    if (shouldDrop()) {
      droppedPackets++;
      return;
    }

    socket.send(frame);
    packetsSent++;
    bytesSent += frame.length;
  }

  /** Whether this packet should be discarded, per the configured link model. */
  function shouldDrop() {
    if (DROP_PERCENT <= 0) return false;
    // With a capacity configured, the link only misbehaves above it, so the
    // client's adaptation has a level to find rather than a uniformly bad path.
    if (LINK_CAPACITY_BPS > 0 && (effectiveBitrate ?? 0) <= LINK_CAPACITY_BPS) return false;
    return Math.random() * 100 < DROP_PERCENT;
  }

  /*
   * Deadline-based pacing, not setInterval.
   *
   * `setInterval(20)` on Node drifts and bunches: the event loop fires late,
   * then several callbacks land in quick succession. A client sees that as a
   * burst followed by a gap, which looks exactly like a bad network — so the
   * mock would be testing its own timer rather than the client. Tracking an
   * absolute deadline and emitting however many packets are due keeps the
   * long-run rate locked to real time, which is what a hardware audio clock
   * does.
   */
  let nextDeadline = Date.now();
  let audioTimer = null;

  function pump() {
    if (socket.readyState !== socket.OPEN) return;

    const now = Date.now();
    // Cap the catch-up burst so a suspended laptop does not produce a flood on
    // resume; the real capture pipeline cannot run ahead like that either.
    let budget = 8;
    while (nextDeadline <= now && budget-- > 0) {
      sendPacket();
      nextDeadline += PACKET_DURATION_MS;
    }
    if (nextDeadline <= now) nextDeadline = now + PACKET_DURATION_MS;

    audioTimer = setTimeout(pump, Math.max(0, nextDeadline - Date.now()));
  }

  pump();

  const statsTimer = setInterval(() => {
    if (socket.readyState !== socket.OPEN) return;
    const bitrateBps = (bytesSent - bytesAtLastTick) * 8;
    bytesAtLastTick = bytesSent;
    socket.send(
      JSON.stringify({
        type: 'stats',
        packetsSent,
        bytesSent,
        bitrateBps,
        droppedPackets,
        clientCount: wss.clients.size,
        // Reported so the client can see what actually took effect, which may
        // differ from what it asked for.
        ...(effectiveBitrate === null ? {} : { opusBitrateBps: effectiveBitrate }),
      }),
    );
  }, 1000);

  socket.on('message', (raw, isBinary) => {
    if (isBinary) return;
    let message;
    try {
      message = JSON.parse(raw.toString());
    } catch {
      return;
    }

    if (message.type === 'ping') {
      socket.send(
        JSON.stringify({
          type: 'pong',
          clientTimeMs: message.clientTimeMs,
          serverTimeMs: Date.now() - startedAt,
        }),
      );
    } else if (message.type === 'clientInfo') {
      console.log(`mock: client identifies as "${message.name}"`);
    } else if (message.type === 'setQuality') {
      applyQuality(message);
    }
  });

  /**
   * Applies a `setQuality` request, mirroring the phone's behaviour.
   *
   * The phone restarts MediaCodec to change bitrate; libopus can do it live
   * through a CTL, so this is simpler than the real thing — but the observable
   * contract is identical: the request is clamped, and the effective value is
   * reported back in `stats`.
   */
  function applyQuality(message) {
    const requested = message.opusBitrateBps;
    if (encoder === null || typeof requested !== 'number') {
      // A PCM listener has no encoder to reconfigure. Record the label so the
      // log still shows what was asked for.
      console.log(`mock: preset=${message.preset} (no encoder to reconfigure)`);
      return;
    }

    effectiveBitrate = Math.min(MAX_BITRATE, Math.max(MIN_BITRATE, Math.round(requested)));
    encoder.encoderCTL(OPUS_SET_BITRATE, effectiveBitrate);
    console.log(`mock: preset=${message.preset} bitrate=${effectiveBitrate}`);
  }

  socket.on('close', () => {
    if (audioTimer !== null) clearTimeout(audioTimer);
    clearInterval(statsTimer);
    // opusscript wraps an emscripten heap allocation, which is not reclaimed by
    // GC — leaking it would grow the process on every reconnect.
    if (encoder !== null) encoder.delete();
    console.log('mock: client disconnected');
  });
});

httpServer.listen(PORT, () => {
  console.log(`mock Echo phone listening on http://localhost:${PORT}`);
});
