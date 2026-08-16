/**
 * WebSocket transport: connection lifecycle, automatic reconnection, and the
 * latency probe.
 *
 * The class deliberately knows nothing about audio. It hands raw binary frames
 * to a callback and lets the caller decide what they mean, which keeps the
 * reconnect logic testable and the audio path free of network concerns.
 */

import {
  encodeClientInfo,
  encodePing,
  encodeSetQuality,
  parseServerMessage,
  PROTOCOL_VERSION,
  type ServerStats,
  type StreamConfig,
} from './protocol.js';

export type ConnectionState =
  | 'idle'
  | 'connecting'
  | 'connected'
  /** Disconnected unexpectedly; a retry is scheduled. */
  | 'reconnecting'
  /** The server said goodbye. Retrying slowly in case it comes back. */
  | 'ended'
  /** Gave up, or the protocol version is incompatible. Manual retry only. */
  | 'failed';

export interface ConnectionCallbacks {
  onStateChange(state: ConnectionState, detail?: string): void;
  onHello(config: StreamConfig): void;
  onAudio(frame: ArrayBuffer): void;
  onServerStats(stats: ServerStats): void;
  /** Fired on every completed round trip. */
  onRoundTrip(rttMs: number): void;
}

export interface ConnectionOptions {
  /** Returns the client's current jitter-buffer depth, reported to the phone. */
  readonly bufferMsProvider: () => number | null;
  /** Returns the latency figure the UI is showing, reported to the phone. */
  readonly latencyMsProvider: () => number | null;
  /**
   * Codec tokens this client can decode, most preferred first. Sent as the
   * `codecs` query parameter so the server knows the format before it sends
   * `hello` (PROTOCOL.md §3.3).
   *
   * A function rather than a fixed list so the set can narrow at runtime — if
   * the Opus decoder fails after connecting, the next reconnect asks for PCM.
   */
  readonly codecsProvider: () => readonly string[];
  /** The current quality request, or null if the client has no preference. */
  readonly qualityProvider: () => QualityRequest | null;
}

export interface QualityRequest {
  readonly preset: string;
  readonly opusBitrateBps: number | null;
}

/** Ping cadence. Frequent enough to track a changing network, cheap enough to ignore. */
const PING_INTERVAL_MS = 2000;

/** Reconnect backoff. */
const BACKOFF_BASE_MS = 250;
const BACKOFF_FACTOR = 1.8;
const BACKOFF_MAX_MS = 8000;

/**
 * Retry delay after a graceful `bye`. Fixed rather than exponential: the server
 * told us it stopped on purpose, so it is likely to come back when the user
 * presses Start again, and a steady 3 s poll reconnects promptly without the
 * backoff having crept up to eight seconds in the meantime.
 */
const ENDED_RETRY_MS = 3000;

export class EchoConnection {
  private socket: WebSocket | null = null;
  private state: ConnectionState = 'idle';

  private reconnectTimer: number | null = null;
  private pingTimer: number | null = null;

  private attempt = 0;
  /** Set while the caller has explicitly closed, to suppress reconnection. */
  private stopped = false;

  /** clientTimeMs of the most recent unanswered ping. */
  private pendingPingAt: number | null = null;

  constructor(
    private readonly url: string,
    private readonly callbacks: ConnectionCallbacks,
    private readonly options: ConnectionOptions,
  ) {}

  get currentState(): ConnectionState {
    return this.state;
  }

  connect(): void {
    this.stopped = false;
    this.clearReconnectTimer();

    if (this.socket !== null && this.socket.readyState <= WebSocket.OPEN) return;

    this.setState(this.attempt === 0 ? 'connecting' : 'reconnecting');

    let socket: WebSocket;
    try {
      socket = new WebSocket(this.negotiatedUrl());
    } catch (error) {
      this.scheduleReconnect(`Could not open a connection: ${String(error)}`);
      return;
    }

    // Without this, binary frames arrive as Blobs and every packet would need
    // an async read before it could be decoded — unacceptable on the audio path.
    socket.binaryType = 'arraybuffer';
    this.socket = socket;

    socket.onopen = () => this.handleOpen();
    socket.onmessage = (event) => this.handleMessage(event);
    socket.onerror = () => {
      // The error event carries no useful detail by design (it would leak
      // cross-origin information), so the close handler does the reporting.
    };
    socket.onclose = (event) => this.handleClose(event);
  }

  /** Manual retry, e.g. from the Reconnect button. */
  retryNow(): void {
    this.attempt = 0;
    this.teardownSocket();
    this.connect();
  }

  close(): void {
    this.stopped = true;
    this.clearReconnectTimer();
    this.stopPingLoop();
    this.teardownSocket();
    this.setState('idle');
  }

  /**
   * The socket URL with the current codec preferences appended.
   *
   * Rebuilt on every attempt rather than once in the constructor, so a codec
   * that turns out to be broken is dropped on the very next reconnect.
   */
  private negotiatedUrl(): string {
    const codecs = this.options.codecsProvider();
    if (codecs.length === 0) return this.url;

    const separator = this.url.includes('?') ? '&' : '?';
    return `${this.url}${separator}codecs=${encodeURIComponent(codecs.join(','))}`;
  }

  // ------------------------------------------------------------- handlers

  private handleOpen(): void {
    this.attempt = 0;
    this.setState('connected');

    this.send(encodeClientInfo(describeThisDevice(), navigator.userAgent));
    // Re-sent on every connection, not just when the user changes it: the
    // phone forgets a client's request when the session ends, so a reconnect
    // would otherwise silently revert to the default bitrate.
    this.sendQuality();
    this.startPingLoop();
  }

  /**
   * Tells the phone which Opus bitrate this client would like.
   *
   * Safe to call at any time — it is a no-op while disconnected, because the
   * request is re-sent on connect anyway.
   */
  sendQuality(): void {
    const quality = this.options.qualityProvider();
    if (quality === null) return;
    this.send(encodeSetQuality(quality.preset, quality.opusBitrateBps));
  }

  private handleMessage(event: MessageEvent<unknown>): void {
    const data = event.data;

    if (data instanceof ArrayBuffer) {
      this.callbacks.onAudio(data);
      return;
    }

    if (typeof data !== 'string') return;

    const message = parseServerMessage(data);
    switch (message.type) {
      case 'hello':
        if (message.protocolVersion !== PROTOCOL_VERSION) {
          this.failPermanently(
            `This page speaks Echo protocol v${PROTOCOL_VERSION} but the phone is using v${message.protocolVersion}. Reload the page to get the matching version.`,
          );
          return;
        }
        this.callbacks.onHello(message);
        break;

      case 'stats':
        this.callbacks.onServerStats(message);
        break;

      case 'pong': {
        // Compare against the timestamp we sent, not against the pending
        // marker, so a late pong from a previous ping cannot be misattributed.
        const rtt = Date.now() - message.clientTimeMs;
        if (this.pendingPingAt === message.clientTimeMs) this.pendingPingAt = null;
        if (rtt >= 0 && rtt < 60_000) this.callbacks.onRoundTrip(rtt);
        break;
      }

      case 'bye':
        this.setState('ended', `Phone stopped streaming (${message.reason}).`);
        break;

      case 'unknown':
        break;
    }
  }

  private handleClose(event: CloseEvent): void {
    this.stopPingLoop();
    this.socket = null;

    if (this.stopped) {
      this.setState('idle');
      return;
    }

    // A `bye` already moved us to 'ended'; the close that follows is expected
    // and should not be reported as an error.
    if (this.state === 'ended') {
      this.scheduleReconnect(undefined, ENDED_RETRY_MS);
      return;
    }

    this.scheduleReconnect(
      event.reason !== '' ? event.reason : 'Connection to the phone was lost.',
    );
  }

  // -------------------------------------------------------------- internals

  private scheduleReconnect(detail?: string, fixedDelayMs?: number): void {
    if (this.stopped || this.reconnectTimer !== null) return;

    const delay = fixedDelayMs ?? this.nextBackoffMs();
    this.attempt++;

    if (this.state !== 'ended') this.setState('reconnecting', detail);

    this.reconnectTimer = window.setTimeout(() => {
      this.reconnectTimer = null;
      this.connect();
    }, delay);
  }

  /**
   * Exponential backoff with jitter.
   *
   * The jitter matters even with a single client: without it, a phone and a
   * laptop that both lost the same Wi-Fi access point retry in lockstep,
   * repeatedly colliding on the same congested moment.
   */
  private nextBackoffMs(): number {
    const exponential = BACKOFF_BASE_MS * Math.pow(BACKOFF_FACTOR, this.attempt);
    const capped = Math.min(BACKOFF_MAX_MS, exponential);
    const jitter = capped * 0.2 * (Math.random() * 2 - 1);
    return Math.max(BACKOFF_BASE_MS, Math.round(capped + jitter));
  }

  private startPingLoop(): void {
    this.stopPingLoop();
    this.sendPing();
    this.pingTimer = window.setInterval(() => this.sendPing(), PING_INTERVAL_MS);
  }

  private stopPingLoop(): void {
    if (this.pingTimer !== null) {
      window.clearInterval(this.pingTimer);
      this.pingTimer = null;
    }
    this.pendingPingAt = null;
  }

  private sendPing(): void {
    const now = Date.now();
    this.pendingPingAt = now;
    this.send(
      encodePing(now, this.options.latencyMsProvider(), this.options.bufferMsProvider()),
    );
  }

  private send(payload: string): void {
    if (this.socket?.readyState !== WebSocket.OPEN) return;
    this.socket.send(payload);
  }

  private failPermanently(detail: string): void {
    this.stopped = true;
    this.clearReconnectTimer();
    this.stopPingLoop();
    this.teardownSocket();
    this.setState('failed', detail);
  }

  private teardownSocket(): void {
    const socket = this.socket;
    this.socket = null;
    if (socket === null) return;

    // Detach handlers before closing so the pending close event does not
    // re-enter reconnect logic for a socket we have already abandoned.
    socket.onopen = null;
    socket.onmessage = null;
    socket.onerror = null;
    socket.onclose = null;
    if (socket.readyState <= WebSocket.OPEN) socket.close();
  }

  private clearReconnectTimer(): void {
    if (this.reconnectTimer !== null) {
      window.clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
  }

  private setState(state: ConnectionState, detail?: string): void {
    this.state = state;
    this.callbacks.onStateChange(state, detail);
  }
}

/** A short, friendly name for this machine, sent to the phone for its UI. */
function describeThisDevice(): string {
  const platform = navigator.userAgent;
  if (platform.includes('Macintosh')) {
    if (platform.includes('Edg/')) return 'Mac · Edge';
    if (platform.includes('Chrome')) return 'Mac · Chrome';
    if (platform.includes('Safari')) return 'Mac · Safari';
    return 'Mac';
  }
  if (platform.includes('Windows')) return 'Windows PC';
  if (platform.includes('Linux')) return 'Linux PC';
  return 'Browser';
}
