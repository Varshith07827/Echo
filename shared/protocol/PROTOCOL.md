# Echo Wire Protocol v1

Single source of truth for the Android server and the browser client.
Both implementations MUST be changed together when this document changes.

## 1. Transport

| Concern | Choice |
| --- | --- |
| Transport | WebSocket over TCP, local Wi-Fi only |
| HTTP endpoint | `http://<phone-ip>:8080/` — serves the browser client |
| WebSocket endpoint | `ws://<phone-ip>:8080/audio?codecs=<list>` |
| Health endpoint | `http://<phone-ip>:8080/health` — JSON, used by discovery/debug |
| TLS | None. Plaintext on a trusted LAN. See §7. |

WebSocket is used rather than WebRTC because it needs no signalling server, no
STUN/TURN, no SDP negotiation, and no certificate — three of which would violate
the "no backend, no internet" constraint. On a LAN, TCP retransmission latency is
low enough that the loss-tolerance advantage of UDP/WebRTC does not pay for its
complexity. This is revisited in `docs/ROADMAP.md`.

## 2. Frame types

The protocol multiplexes two channels over one WebSocket:

- **Binary frames** — audio data only. Hot path, zero parsing overhead.
- **Text frames** — JSON control messages. Cold path, human-debuggable.

A receiver distinguishes them by the WebSocket frame opcode, never by content
sniffing.

## 3. Binary audio frame

Every binary frame is exactly one audio packet: a 12-byte header followed by the
PCM payload. All multi-byte integers are **big-endian** (network byte order).

```
 offset  size  field         type    notes
 ------  ----  ------------  ------  ---------------------------------------
      0     2  magic         u16     0xECC0. Rejects stray/misrouted frames.
      2     1  version       u8      Protocol version. Currently 1.
      3     1  payloadType   u8      See §3.1.
      4     4  sequence      u32     Increments by 1 per packet, from 0.
      8     4  timestampMs   u32     Milliseconds since stream start. Wraps
                                     at ~49.7 days; receivers must treat
                                     comparisons as modular.
     12     N  payload       bytes   Format determined by payloadType.
```

Header size is a constant `ECHO_HEADER_BYTES = 12`.

### 3.1 Payload types

| Value | Name | Token | Payload |
| --- | --- | --- | --- |
| `0x01` | `PCM_S16LE` | `pcm` | Signed 16-bit little-endian, interleaved by channel |
| `0x02` | `OPUS` | `opus` | One raw Opus packet, no container |

Each `OPUS` frame carries exactly one 20 ms Opus packet — no Ogg pages, no
length prefixes, no TOC concatenation. The WebSocket frame boundary already
delimits the packet, so any additional framing would be redundant. This is the
same "raw packets" shape WebRTC uses, and it is what `EncodedAudioChunk` expects.

`PCM_S16LE` is little-endian even though the header is big-endian. This is
deliberate: the header is a network structure, while the payload is copied
byte-for-byte out of Android's `AudioRecord` (which is native-endian, i.e.
little-endian on every supported device) and read by the browser through
`DataView.getInt16(offset, /* littleEndian */ true)`. Avoiding a byte-swap on
both ends removes a per-sample operation from the hot path.

### 3.2 Sequence numbers

`sequence` lets the client detect loss and reordering. Over TCP neither should
occur within a connection, so a gap is a real signal — it means the server
dropped packets under back-pressure (§5). The client does not attempt
retransmission.

This makes gaps an unusually clean congestion signal, and clients are expected
to use them: unlike the aggregate `droppedPackets` in `stats`, a gap describes
*this* connection specifically, and on a reliable transport it cannot be
confused with reordering. Echo's browser client drives its automatic bitrate
adaptation from it (§4.2).

Because sequence restarts at 0 on every new stream, a receiver must treat an
implausibly large gap as a restart rather than as loss.

`sequence` and `timestampMs` both reset to 0 whenever a stream starts. They are
counted **per codec**: a PCM listener and an Opus listener on the same phone each
see their own sequence starting at 0, because the Opus encoder emits on its own
schedule and the two streams are not packet-aligned.

## 3.3 Codec negotiation

The server sends one codec per client, chosen at connect time. The client
declares what it can decode as a query parameter on the WebSocket URL:

```
ws://192.168.1.42:8080/audio?codecs=opus,pcm
```

`codecs` is a comma-separated list of payload-type tokens in **descending order
of preference**. The server picks the first one it can actually produce and
announces the result in `hello`.

Negotiation happens in the URL rather than in a control message because the
server must know the codec *before* it sends `hello` — and `hello` is the first
thing on the wire. A control-message handshake would mean either delaying the
stream by a round trip or switching format mid-stream, both of which cost more
than a query parameter.

Compatibility falls out of this for free:

- A client that sends no `codecs` parameter gets `pcm`. Older clients therefore
  keep working unchanged.
- A server that does not understand the parameter ignores it and sends `pcm`.
  The client learns the real format from `hello` and plays it.

Neither case needs a protocol version bump.

## 4. Control messages

JSON objects with a mandatory `"type"` discriminator. Unknown types MUST be
ignored rather than treated as errors, so that a newer peer can add message
types without breaking an older one.

### 4.1 Server → client

**`hello`** — sent once, immediately on connect, before any audio frame.
The client MUST wait for it before constructing its `AudioContext` graph,
because the sample rate is not known until this arrives.

```json
{
  "type": "hello",
  "protocolVersion": 1,
  "serverName": "Nothing Phone (3a)",
  "payloadType": 2,
  "codec": "opus",
  "sampleRate": 48000,
  "channelCount": 2,
  "bitsPerSample": 16,
  "framesPerPacket": 960,
  "packetDurationMs": 20,
  "nominalBitrateBps": 128000,
  "opusHead": "T3B1c0hlYWQBAoAB..."
}
```

`payloadType` is authoritative; `codec` is the same value as a token, included so
logs and the health endpoint are readable.

`opusHead` is present **only** when `payloadType` is `2`. It is the base64 of the
RFC 7845 Identification Header the encoder produced, and it carries the channel
mapping and — importantly — the encoder's pre-skip. A decoder given this header
discards the encoder's priming samples instead of playing them as a short
artefact at the start of the stream.

`nominalBitrateBps` is what the encoder was configured for. The `stats` message
still reports what is actually being sent.

**`stats`** — pushed about once per second while streaming.

```json
{
  "type": "stats",
  "packetsSent": 1523,
  "bytesSent": 5847552,
  "bitrateBps": 1536000,
  "droppedPackets": 0,
  "clientCount": 1
}
```

**`pong`** — reply to `ping`, echoing the client's clock verbatim.

```json
{ "type": "pong", "clientTimeMs": 1739712345678, "serverTimeMs": 8123 }
```

**`bye`** — sent before a graceful close so the client can distinguish an
intentional stop from a network failure and skip its reconnect backoff.

```json
{ "type": "bye", "reason": "stream-stopped" }
```

`reason` is one of `stream-stopped`, `server-shutdown`, `replaced`.

### 4.2 Client → server

**`ping`** — drives the latency estimate (§6). Sent every 2 s.

```json
{
  "type": "ping",
  "clientTimeMs": 1739712345678,
  "reportedLatencyMs": 46,
  "bufferMs": 40
}
```

`reportedLatencyMs` and `bufferMs` are the client's own most recent
measurements, piggybacked so the **phone** can display the same latency figure
the browser shows. Only the client can compute RTT — it is the side that owns
both ends of the round trip — so rather than run a second, redundant ping in the
opposite direction, the client simply tells the server what it measured. Both
fields are optional and absent on the first ping, before any RTT is known.

**`clientInfo`** — optional, sent once after `hello`, so the phone can display
a friendly device name instead of a bare IP address.

```json
{ "type": "clientInfo", "name": "MacBook Air", "userAgent": "..." }
```

**`setQuality`** — optional, sent whenever the user picks a quality preset.

```json
{ "type": "setQuality", "preset": "resilient", "opusBitrateBps": 64000 }
```

`preset` is a free-form label used only for logging and the phone's display.
`opusBitrateBps` is the request that actually has an effect.

Three properties of this message are worth stating explicitly, because they are
what keep it safe to add without a version bump:

1. **It is a request, not a command.** The server clamps it to a supported range
   and may ignore it entirely — a PCM client's request is meaningless, and a
   device with no Opus encoder has nothing to reconfigure. The effective value is
   reported back in `stats`.
2. **The lowest request wins.** Bitrate is a property of the *encoder*, which is
   shared by every Opus listener, so it cannot be set per client. When listeners
   disagree, the server takes the lowest requested value. That protects the
   worst-off listener, which is the right bias for a system whose failure mode is
   stuttering — a healthy listener loses a little fidelity, whereas the opposite
   policy would leave the struggling one broken.
3. **Codec is not part of it.** Switching between Opus and PCM changes the format
   the client already configured its decoder for, so it is done by reconnecting
   with a different `codecs` parameter (§3.3) rather than by mutating a live
   stream.

An older server ignores the message under the unknown-type rule, and simply
keeps streaming at its default bitrate.

**Automatic adaptation.** A client may send `setQuality` repeatedly to track
changing conditions — Echo's browser client re-evaluates every 3 seconds and
adjusts within the bounds of the user's chosen preset. Servers should therefore
treat the message as cheap and idempotent, and must apply hysteresis: on Android
each change restarts `MediaCodec`, so requests differing by less than
`OPUS_BITRATE_CHANGE_THRESHOLD_BPS` (8 kbps) are ignored rather than acted on.

### 4.3 Bitrate in `stats`

`stats` carries the effective encoder bitrate so clients can see what actually
took effect, as distinct from what they asked for:

```json
{ "type": "stats", "…": "…", "opusBitrateBps": 64000 }
```

Absent when the stream is PCM.

## 5. Back-pressure

The server holds a bounded queue per client (`OUTBOUND_QUEUE_PACKETS`, default
64 ≈ 1.3 s of audio). Audio capture must never block, so when a client's queue
is full the server **drops the oldest queued packet** and increments
`droppedPackets`.

Dropping the oldest rather than the newest is the correct choice for live audio:
the stale packet at the head is the one the listener has already fallen behind
on, so discarding it lets the stream catch up to real time instead of playing an
ever-growing delay. A slow client degrades only its own stream; capture and
other clients are unaffected.

## 6. Latency measurement

The phone's clock and the Mac's clock are not synchronised, so a one-way
timestamp comparison would measure clock skew, not latency. Echo therefore
measures **round-trip time** on the control channel and reports:

```
estimatedLatencyMs = rtt / 2 + jitterBufferFillMs
```

The first term is network delay; the second is the client's own buffering, which
in practice dominates. This is an estimate, and it is labelled as such in both
UIs. It deliberately excludes the phone's internal capture latency and the Mac's
output device latency, neither of which is observable from within the protocol.

## 7. Security model

Echo is a LAN appliance with **no authentication and no encryption**. Anyone on
the same Wi-Fi network who can reach the phone's port can listen to the audio.
This is an accepted, documented trade-off for a zero-configuration tool on a
trusted home network — see `docs/LIMITATIONS.md`. The server binds all
interfaces, so do not run Echo on public, guest, or captive-portal Wi-Fi.

Mitigations already in place:

- The server runs only while the user has explicitly started streaming, and
  stops with the foreground service.
- The HTTP surface is limited to three read-only routes; there are no writes,
  no filesystem traversal, and no user-supplied paths.

## 8. Versioning

`version` in the binary header and `protocolVersion` in `hello` must match. A
client receiving a `protocolVersion` it does not implement MUST close the socket
and show an upgrade message rather than attempt a partial parse.
