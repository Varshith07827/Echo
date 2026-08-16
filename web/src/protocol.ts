/**
 * Wire protocol bindings for the browser client.
 *
 * This file is the client-side counterpart of the Kotlin `protocol` package and
 * of `shared/protocol/PROTOCOL.md`. All three must change together.
 */

export const PROTOCOL_VERSION = 1;
export const PACKET_MAGIC = 0xecc0;
export const HEADER_BYTES = 12;

export const PayloadType = {
  PCM_S16LE: 0x01,
  OPUS: 0x02,
} as const;

export type PayloadTypeValue = (typeof PayloadType)[keyof typeof PayloadType];

/** Tokens used in the `codecs` query parameter and in `hello`. See §3.3. */
export const CodecToken = {
  [PayloadType.PCM_S16LE]: 'pcm',
  [PayloadType.OPUS]: 'opus',
} as const;

/** Stream parameters, learned from the server's `hello`. */
export interface StreamConfig {
  readonly protocolVersion: number;
  readonly serverName: string;
  readonly payloadType: number;
  /** Same value as `payloadType`, as a token. Present from the Opus release on. */
  readonly codec?: string;
  readonly sampleRate: number;
  readonly channelCount: number;
  readonly bitsPerSample: number;
  readonly framesPerPacket: number;
  readonly packetDurationMs: number;
  readonly nominalBitrateBps?: number;
  /**
   * Base64 RFC 7845 Identification Header. Present only when `payloadType` is
   * OPUS. Carries the encoder's pre-skip, so a decoder given this header
   * discards the priming samples instead of playing them.
   */
  readonly opusHead?: string;
}

/**
 * Decodes the base64 `opusHead` into the bytes `AudioDecoder` wants, or returns
 * null if it is not a usable RFC 7845 Identification Header.
 *
 * The validation is not paranoia. `AudioDecoder` accepts a malformed
 * description from both `isConfigSupported` and `configure` without complaint,
 * and only fails once audio flows — with an opaque "Decoding error" that gives
 * no hint the header was the problem. Android's MediaCodec really does hand back
 * an 83-byte vendor wrapper rather than the 19-byte header, so this case is
 * real, not hypothetical. Checking the magic here turns a silent stream into a
 * decoder configured without pre-skip, which merely costs a few milliseconds of
 * artefact at the start.
 */
export function decodeOpusHead(base64: string): Uint8Array | null {
  let binary: string;
  try {
    binary = atob(base64);
  } catch {
    return null;
  }

  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }

  return isOpusHead(bytes) ? bytes : null;
}

/** RFC 7845 §5.1: 19 bytes minimum, beginning with the ASCII magic. */
function isOpusHead(bytes: Uint8Array): boolean {
  const MAGIC = 'OpusHead';
  if (bytes.length < 19) return false;
  for (let i = 0; i < MAGIC.length; i++) {
    if (bytes[i] !== MAGIC.charCodeAt(i)) return false;
  }
  return true;
}

export interface ServerStats {
  readonly packetsSent: number;
  readonly bytesSent: number;
  readonly bitrateBps: number;
  readonly droppedPackets: number;
  readonly clientCount: number;
  /**
   * Effective encoder bitrate — what the phone actually applied, which may
   * differ from what this client requested when several listeners disagree.
   * Absent on PCM streams.
   */
  readonly opusBitrateBps?: number;
}

/** A decoded audio packet: header fields plus the still-encoded PCM payload. */
export interface AudioPacketHeader {
  readonly version: number;
  readonly payloadType: number;
  readonly sequence: number;
  readonly timestampMs: number;
}

export class ProtocolError extends Error {}

/**
 * Reads the 12-byte header off a binary frame.
 *
 * Returns the header and the payload's byte range rather than a copy of the
 * payload: the caller converts straight from the original buffer into Float32,
 * so materialising an intermediate Uint8Array would be a wasted allocation on
 * a path that runs 50 times a second.
 */
export function decodePacketHeader(buffer: ArrayBuffer): AudioPacketHeader {
  if (buffer.byteLength < HEADER_BYTES) {
    throw new ProtocolError(`Frame too short: ${buffer.byteLength} bytes`);
  }

  const view = new DataView(buffer);

  // Big-endian, matching the Kotlin encoder.
  const magic = view.getUint16(0, false);
  if (magic !== PACKET_MAGIC) {
    throw new ProtocolError(`Bad magic 0x${magic.toString(16)}`);
  }

  return {
    version: view.getUint8(2),
    payloadType: view.getUint8(3),
    sequence: view.getUint32(4, false),
    timestampMs: view.getUint32(8, false),
  };
}

/**
 * A view of the packet's payload, without copying.
 *
 * Used for compressed payloads, which are handed to the decoder as-is. It is a
 * view rather than a copy because `EncodedAudioChunk` copies the data itself,
 * so an intermediate allocation on a 50 Hz path would be pure waste.
 */
export function payloadView(buffer: ArrayBuffer): Uint8Array {
  return new Uint8Array(buffer, HEADER_BYTES, buffer.byteLength - HEADER_BYTES);
}

/**
 * Converts the interleaved signed-16-bit payload into planar float channels,
 * which is the layout the Web Audio API works in.
 *
 * Division by 32768 rather than 32767 is deliberate: it maps the full signed
 * range exactly onto [-1, 1) with no asymmetry and no clipping of the most
 * negative sample.
 */
export function decodePcmS16(
  buffer: ArrayBuffer,
  channelCount: number,
): Float32Array[] {
  const payloadBytes = buffer.byteLength - HEADER_BYTES;
  const bytesPerFrame = channelCount * 2;

  if (payloadBytes <= 0 || payloadBytes % bytesPerFrame !== 0) {
    throw new ProtocolError(
      `Payload of ${payloadBytes} bytes is not a whole number of ${channelCount}-channel frames`,
    );
  }

  const frameCount = payloadBytes / bytesPerFrame;
  const view = new DataView(buffer, HEADER_BYTES);

  const channels: Float32Array[] = [];
  for (let channel = 0; channel < channelCount; channel++) {
    channels.push(new Float32Array(frameCount));
  }

  for (let frame = 0; frame < frameCount; frame++) {
    const frameOffset = frame * bytesPerFrame;
    for (let channel = 0; channel < channelCount; channel++) {
      // Little-endian payload — see PROTOCOL.md §3.1 for why the payload's
      // endianness differs from the header's.
      const sample = view.getInt16(frameOffset + channel * 2, true);
      channels[channel]![frame] = sample / 32768;
    }
  }

  return channels;
}

// ------------------------------------------------------------ control channel

export type ServerMessage =
  | ({ type: 'hello' } & StreamConfig)
  | ({ type: 'stats' } & ServerStats)
  | { type: 'pong'; clientTimeMs: number; serverTimeMs: number }
  | { type: 'bye'; reason: string }
  | { type: 'unknown' };

/**
 * Parses a text frame from the server.
 *
 * Unrecognised and malformed messages both collapse to `unknown` so that a
 * newer server can add message types without breaking this client, per
 * PROTOCOL.md §4.
 */
export function parseServerMessage(raw: string): ServerMessage {
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch {
    return { type: 'unknown' };
  }

  if (typeof parsed !== 'object' || parsed === null) return { type: 'unknown' };

  const message = parsed as Record<string, unknown>;
  switch (message['type']) {
    case 'hello':
    case 'stats':
    case 'pong':
    case 'bye':
      return message as unknown as ServerMessage;
    default:
      return { type: 'unknown' };
  }
}

export function encodePing(
  clientTimeMs: number,
  reportedLatencyMs: number | null,
  bufferMs: number | null,
): string {
  const payload: Record<string, unknown> = { type: 'ping', clientTimeMs };
  // Omitted rather than sent as null before the first round trip completes.
  if (reportedLatencyMs !== null) payload['reportedLatencyMs'] = Math.round(reportedLatencyMs);
  if (bufferMs !== null) payload['bufferMs'] = Math.round(bufferMs);
  return JSON.stringify(payload);
}

export function encodeClientInfo(name: string, userAgent: string): string {
  return JSON.stringify({ type: 'clientInfo', name, userAgent });
}

export function encodeSetQuality(preset: string, opusBitrateBps: number | null): string {
  const payload: Record<string, unknown> = { type: 'setQuality', preset };
  // Omitted for PCM presets, where there is no encoder to reconfigure.
  if (opusBitrateBps !== null) payload['opusBitrateBps'] = opusBitrateBps;
  return JSON.stringify(payload);
}
