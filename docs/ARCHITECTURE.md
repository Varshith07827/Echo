# Architecture

This document explains how Echo is put together and, more importantly, *why*.
Where a decision had plausible alternatives, the alternatives and the reason for
rejecting them are recorded.

## 1. The shape of the system

Echo inverts the usual arrangement: the **phone is the server** and the **laptop
is the client**. That single choice determines almost everything else.

The alternative — a laptop app that pulls from the phone — would need software
installed on the Mac. The brief requires the Mac to need nothing but a browser,
and a browser can only be a client. So the phone must serve, and it must serve
something a browser can consume: HTTP for the page, WebSocket for the audio.

A useful consequence: with the phone serving, there is no discovery problem to
solve for the *first* connection. The phone knows its own IP address and can
simply display it, as text and as a QR code.

## 2. End-to-end data flow

```
 ┌─ Android ──────────────────────────────────────────────────────────┐
 │                                                                    │
 │  Other apps play audio                                             │
 │        │                                                           │
 │        ▼                                                           │
 │  AudioPlaybackCapture ── MediaProjection token grants access       │
 │        │                                                           │
 │        ▼  20 ms of PCM_S16LE (3840 bytes)                          │
 │  PlaybackCaptureSource : Flow<ByteArray>          [Dispatchers.IO] │
 │        │                                                           │
 │        ▼                                                           │
 │  StreamingEngine                             [Dispatchers.Default] │
 │        │                                                           │
 │        ├─ if any PCM client:                                       │
 │        │     AudioPacket.encode(PCM)  → 12-byte header + 3840 B    │
 │        │                                                           │
 │        └─ if any Opus client:                                      │
 │              MediaCodec (audio/opus) → ~330 B                      │
 │              AudioPacket.encode(OPUS) → 12-byte header + payload   │
 │        │                                                           │
 │        ▼  ClientRegistry.broadcastAudio(codec, …) ── never suspends│
 │           bounded queue per client (64 packets, drop-oldest)       │
 │  ClientSession ──► writer coroutine ──► WebSocket frame            │
 └────────────────────────────────────────────────────────────────────┘
                                 │
                            Wi-Fi │ TCP
                                 ▼
 ┌─ Browser ──────────────────────────────────────────────────────────┐
 │  WebSocket (binaryType = 'arraybuffer')          [main thread]     │
 │        │                                                           │
 │        ├─ PCM  → decodePcmS16()          ── synchronous            │
 │        └─ Opus → AudioDecoder (WebCodecs) ── async, via callback   │
 │        │                                                           │
 │        ▼  planar Float32                                           │
 │  postMessage(channels, transfer)                                   │
 │        │                                                           │
 │        ▼                                                           │
 │  AudioWorklet: JitterBuffer                      [audio thread]    │
 │        │  128-frame render quantum                                 │
 │        ▼                                                           │
 │  GainNode (volume) → AudioContext.destination → speakers           │
 └────────────────────────────────────────────────────────────────────┘
```

## 3. Android design

### 3.1 Why the engine is not in the service or the ViewModel

`StreamingEngine` is a process-scoped singleton held by the `Application`, and
both the service and the ViewModel are thin observers of it.

- Putting it in the **ViewModel** would tie the stream to the UI's lifetime.
  Rotating the phone or backgrounding the app would churn it.
- Putting it in the **service** would tie it to the service's lifetime and force
  the UI to bind, adding a Binder, a connection lifecycle and death handling —
  all to reach state a singleton already exposes as a `StateFlow`.

With the engine outside both, there is one authoritative state, no IPC, and the
service reduces to what it is actually for: satisfying Android's foreground and
`mediaProjection` requirements.

### 3.2 Threading

| Work | Dispatcher | Why |
| --- | --- | --- |
| `AudioRecord.read` | `IO` | Blocking syscall; must not occupy a shared worker |
| Encode + fan-out | `Default` | CPU-bound; must not queue behind blocking IO |
| Ktor connections | Ktor's own pool | One writer coroutine per client |
| UI | `Main.immediate` | Compose collection |

The capture thread also raises itself to `THREAD_PRIORITY_URGENT_AUDIO`, so a
busy UI cannot starve it.

### 3.3 The rule that shapes the hot path

**Audio capture must never block on the network.** A capture loop that waits on
a slow socket falls behind `AudioRecord`'s ring buffer, drops samples at the
source, and corrupts the stream for *every* listener — not just the slow one.

So `broadcastAudio` only ever calls `trySend`. Each client absorbs its own
slowness in a bounded queue, and overflow discards that client's oldest packet
(see [PROTOCOL.md §5](../shared/protocol/PROTOCOL.md)). The blast radius of a
struggling client is exactly that client.

### 3.4 Why Ktor CIO

Alternatives considered:

- **NanoHTTPD** — small, but thread-per-connection and its WebSocket support is
  a separate, less-maintained module.
- **Netty** — the usual Ktor engine, but it drags in JVM-server machinery that
  is awkward on Android and large after shrinking.
- **A hand-rolled RFC 6455 server** — about 200 lines, and every one of them a
  place to get framing or masking subtly wrong.

Ktor CIO is pure Kotlin, coroutine-native (so it shares the app's dispatchers
and cancellation), and small.

### 3.5 Why no DI framework and no serialization plugin

Echo has one long-lived object graph and one singleton. Hilt would add an
annotation processor and a build step to solve a problem that a 30-line
container solves more legibly. Likewise, the control channel is four small
message types on a cold path, so `org.json` — already in the platform — is used
instead of adding kotlinx.serialization. The hot path carries no JSON at all.

## 4. Browser design

### 4.1 Why WebSocket rather than WebRTC

WebRTC is the textbook answer for live audio, and it is the wrong one here.

| | WebSocket | WebRTC |
| --- | --- | --- |
| Signalling server | none | required |
| STUN/TURN | none | required for the general case |
| Certificate | none | required (getUserMedia/DTLS constraints) |
| Loss behaviour | TCP retransmit | packet loss concealment |
| Code to write | a few hundred lines | substantially more |

WebRTC's real advantage is tolerating packet loss on lossy paths. On a LAN, TCP
retransmission latency is a fraction of the jitter buffer's depth, so that
advantage buys little — while its signalling requirement directly contradicts
"no backend, no internet".

### 4.2 The jitter buffer is the design

Everything else in the client is plumbing. The buffer is where the quality/latency
trade-off actually lives, and it took three iterations to get right — the
[source](../web/src/audio/jitter-buffer.ts) records all three, because the two
wrong versions are instructive:

1. **Trim everything above a high threshold.** Produces a sawtooth: latency
   climbs, falls off a cliff, climbs again. Each cliff discards enough audio to
   be plainly audible. Measured: latency swinging between 24 ms and 124 ms.
2. **Trim a few ms whenever above a high-water mark.** Gentler, but it cannot
   distinguish a burst from a surplus. A normal Wi-Fi burst briefly fills the
   buffer, the trimmer eats the audio it was holding, and playback then
   *underruns* in the gap that follows — the buffer defeating its own purpose.
   Caught by the "bursty arrival" unit test.
3. **Trim on the window's low-water mark.** A burst raises the buffer's peak but
   not its trough. Real clock drift raises the trough too, because the buffer
   never fully drains back down. Measuring the trough over a one-second window
   separates the two cleanly, and only trough-excess is safe to discard — by
   definition it is audio the buffer never needed.

The buffer also adapts its target asymmetrically: an underrun raises the target
immediately (it is audible), while a clean run lowers it slowly (a few extra ms
of latency is not).

A fourth case turned up later, and it is worth separating from the other three:
a **stalled consumer** is not drift. An `AudioContext` can take a couple of
hundred milliseconds to begin pulling after `resume()`, and every packet that
arrives meanwhile piles up — measured at 298 ms of buffered audio immediately
after playback started. Grinding that away at 8 ms per second left every stream
sitting at needlessly high latency for its first half-minute.

The distinguishing signal is the same one that separates a burst from drift: the
window's **trough**. A burst raises the peak but drains between bursts; a stall
leaves the *floor* itself above the buffer's declared ceiling. So a trough above
`maxTargetMs` is corrected in one step instead of gradually. Startup latency
went from 298 ms to a 61 ms peak. The first attempt put this check in `push()`,
where it sees the instantaneous peak — and it promptly ate legitimate bursts,
which the "bursty arrival" test caught.

### 4.3 Why an AudioWorklet, and why the fallback shares its code

`process()` runs on the real-time audio thread with a ~2.7 ms budget, so it
cannot be starved by main-thread jank. That is the whole point: a busy tab
should not cause a dropout.

The `ScriptProcessorNode` fallback is a *different scheduling strategy*, not a
second algorithm — both engines drive the same `JitterBuffer` class. Reimplementing
the buffering for the fallback would mean two subtly different behaviours to keep
in sync, and the fallback path is the one nobody would notice going stale.

### 4.4 Why no framework and no bundler

The client is served from a phone over a LAN. The round-trip cost that bundlers
exist to eliminate is a fraction of a millisecond here. Skipping the bundler
means the JavaScript running in the browser is the TypeScript source line for
line, which makes DevTools debugging trivial, and it keeps the toolchain to a
single dev dependency.

TypeScript's `NodeNext` module resolution makes explicit `.js` extensions
mandatory — which is exactly what a browser requires too, so what typechecks is
what runs.

## 5. Codecs

Echo carries either raw PCM or Opus, chosen **per client** at connect time. One
capture session can feed a PCM listener and an Opus listener simultaneously.

### 5.1 Why negotiation lives in the URL

The server must know a client's codec before it sends `hello`, because `hello`
declares the format — and it is the first thing on the wire. A control-message
handshake would mean either delaying the stream by a round trip or switching
format mid-stream. A query parameter (`?codecs=opus,pcm`) is known at the moment
the socket opens, costs nothing, and degrades correctly in both directions: a
client that omits it gets PCM, and a server that ignores it sends PCM.

That is why Opus shipped without a protocol version bump.

### 5.2 Preference order is the client's

The client lists codecs most-preferred-first and the server takes the first it
can produce. This is the right way round: only the client knows whether its
decoder is hardware-backed, and it is the side that suffers a bad choice. The
server's only veto is capability — it drops Opus from the available set when the
device has no encoder.

### 5.3 Two encoders, one capture stream

The capture loop checks `registry.hasClientsFor(codec)` before doing each
codec's work, so a stream with only Opus listeners never builds PCM frames, and
vice versa. Sequence numbers are counted per codec, because `MediaCodec` emits
on its own schedule and the two streams are not packet-aligned.

The Opus encoder is started at stream start rather than lazily on the first Opus
client, because `hello` must carry the OpusHead and that only exists once the
encoder has produced its configuration output. Priming it with one packet of
silence is what makes the header available before anyone connects.

### 5.4 Quality presets

A preset bundles the three knobs that actually determine how a stream feels —
codec, Opus bitrate, and jitter buffer depth — so the user picks an outcome
rather than tuning parameters they would have to understand first.

They are split across the two sides by where each knob lives:

| Knob | Where it applies | Cost of changing it |
| --- | --- | --- |
| Buffer depth | Client only | Free, unless deepening (brief refill) |
| Opus bitrate | Server, shared by all Opus clients | Encoder restart; a gap of a few packets |
| Codec | Negotiated at connect | Reconnect |

Only the codec change reconnects. That is deliberate rather than incidental: the
switch a user makes while chasing a stutter is between Opus presets, so keeping
that path gapless matters more than making all four behave uniformly.

Bitrate requests are routed through a volatile field and applied by the capture
coroutine at a packet boundary, because `setQuality` arrives on a Ktor
connection coroutine and `MediaCodec` must only be touched by the coroutine that
owns it. Recomputing once per second in the stats loop debounces a burst of
requests into at most one encoder restart, for free.

### 5.5 Automatic bitrate

The control loop lives on the **client**, which is not the obvious side — the
phone owns the encoder. But the signals are per listener and only the listener
observes them, and the client already had a way to request a bitrate. The result
is that automatic adaptation needed no protocol change whatsoever.

Its input is **sequence gaps**. Echo runs over TCP, so nothing is lost in
transit; a gap can only mean the server discarded queued audio for this client
under back-pressure. That is a far cleaner signal than the aggregate
`droppedPackets` in `stats`, which mixes in other listeners. Underruns count as
corroborating evidence only, because they have causes bitrate cannot fix.

The loop is AIMD with two corrections, both from keeping information plain AIMD
throws away:

| Situation | Response |
| --- | --- |
| Loss with no probe outstanding | Multiply down by 0.75; be willing to probe again soon |
| Loss just after probing up | Revert to the rate that was working; double the probe wait |
| A probe survives a full cooldown | Accept it; halve the wait so recovery accelerates |

Without those, a link that is fine at 64 kbps and not at 80 pumps between 48 and
64 — a 25 % swing every twelve seconds, more irritating than simply sitting
lower. The unit test written to catch pumping is what caught it.

Adaptation is bounded by the preset in both directions: it may never exceed the
chosen bitrate, and never changes codec. Automation that overrides a deliberate
choice is worse than no automation.

### 5.6 Failure is always downward

Every Opus failure path lands on PCM, never on silence:

| Failure | Response |
| --- | --- |
| Device has no Opus encoder | Opus never advertised; clients negotiate PCM |
| Encoder dies mid-stream | Dropped from the available set; new clients get PCM |
| Browser lacks WebCodecs | Client asks for PCM |
| Decoder configures but then fails | Client drops Opus from its offer and reconnects |
| OpusHead rejected | Decoder configured without it; costs only the pre-skip |

## 6. Latency budget

| Stage | Typical | Notes |
| --- | --- | --- |
| Android capture buffer | 10–20 ms | Platform minimum; not observable from the protocol |
| Packetisation | 20 ms | One packet |
| Opus encode lookahead | ~6.5 ms | Opus only; the frame delay is already paid by packetisation |
| Network (LAN) | 2–15 ms | Measured as RTT/2 |
| Jitter buffer | 20–40 ms | Adaptive; the dominant tunable term |
| Browser output | 5–15 ms | `AudioContext.outputLatency` |
| **Total** | **~40–95 ms** | Against a 40–60 ms target |

Opus costs less latency than expected. Its ~20 ms algorithmic delay is a
consequence of the 20 ms frame — which Echo was already paying as its packet
size — so the only new term is the encoder's lookahead. Measured end-to-end
against the mock phone, latency was 33–46 ms on Opus and 15–33 ms on PCM over
loopback, where the network term is ~0.

The figure Echo *reports* is `RTT/2 + jitter buffer depth` — the two terms it can
actually measure. It excludes the capture and output stages, which are invisible
from inside the protocol, so the true end-to-end latency is somewhat higher than
the number shown. Both UIs label it as an estimate.

## 7. Testing strategy

The jitter buffer is the one component whose correctness cannot be judged by
looking at the UI — a bug is an occasional click. So it is driven on a synthetic
clock where the arrival pattern is exact, rather than against a live server whose
own timing jitter would mask the fault. The tests import the *compiled* artifact,
so what is tested is what ships in the APK.

On the Android side, `AudioPacket` is asserted byte by byte rather than
round-tripped, because the real decoder is the TypeScript client: a round-trip
test would pass happily even if both ends agreed on the wrong layout.

## 8. Known architectural debt

- **No Opus.** v1 sends uncompressed PCM at 1.536 Mbps. Fine on Wi-Fi, wasteful
  in principle. See [ROADMAP.md](ROADMAP.md).
- **No authentication.** Anyone on the network who can reach the port can listen.
  See [LIMITATIONS.md](LIMITATIONS.md).
- **Drift is corrected by discarding samples**, not by resampling. Correct and
  simple; a resampler would be smoother but is a large amount of machinery for a
  correction that fires rarely.
