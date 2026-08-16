# Roadmap

Sequenced by value per unit of risk, not by how interesting each item is to
build.

## Done: Opus encoding

Shipped. `MediaCodec` with `MIMETYPE_AUDIO_OPUS` on the phone, WebCodecs
`AudioDecoder` in the browser, negotiated per client via the `codecs` query
parameter (PROTOCOL.md §3.3). Measured against the mock phone: **133 kbps versus
1541 kbps for PCM**, an 11.6× reduction, with latency unchanged at 33–46 ms.

Three things turned out differently from the plan sketched here originally:

- **No added latency.** The worry was Opus's ~20 ms algorithmic delay, but 20 ms
  is already Echo's packet size, so the frame delay was being paid anyway. Only
  the encoder's ~6.5 ms lookahead is new.
- **Negotiation went in the URL, not a control message.** The server must know
  the codec before it sends `hello`, and `hello` is the first thing on the wire.
- **No WASM fallback was needed.** Where WebCodecs is missing, the client simply
  negotiates PCM, which every browser can already play.

## Done: quality presets

Shipped. Four presets, each bundling a codec, an Opus bitrate and a jitter
buffer depth:

| Preset | Codec | Bitrate | Buffer target | For |
| --- | --- | --- | --- | --- |
| Low latency | Opus | 128 kbps | 20 ms | Watching video |
| Balanced | Opus | 128 kbps | 40 ms | The default |
| Resilient | Opus | 64 kbps | 120 ms | Weak or busy Wi-Fi |
| Lossless | PCM | 1.536 Mbps | 40 ms | A strong network |

Measured against the mock phone: Resilient really does drop the wire to 69 kbps
and deepen the buffer to ~126 ms; Lossless reconnects onto PCM at 1541 kbps.

Two things went differently from the plan sketched here originally:

- **Switching between Opus presets is gapless.** Only a codec change reconnects,
  because bitrate and buffer depth both apply to a live stream — and the switch
  a user makes while chasing a stutter is between Opus presets, so keeping that
  seamless mattered more than keeping the code uniform.
- **Runtime bitrate change needs an encoder restart.** `MediaCodec.setParameters`
  only adjusts bitrate for *video* encoders; the audio equivalent silently does
  nothing on many devices. Restarting through stop → configure → start is the
  documented path. Decoders need no reconfiguration, because Opus bitrate is a
  per-packet property.

The multi-client policy is as predicted: one encoder at the lowest requested
bitrate.

## Done: adaptive bitrate

Shipped, and it needed **no protocol change at all** — the client already
requested a bitrate with `setQuality` and the server already arbitrated between
listeners, so automatic control is a pure addition to one side.

The loop lives on the client, which was not the obvious choice. The phone owns
the encoder, so a server-side loop looks natural; but the signals that matter are
per listener, and only the listener observes them. Measured against a mock link
capped at 64 kbps, it converged from 128 kbps to ~57 kbps in about 20 seconds and
stayed there, with upward probes becoming steadily rarer.

Two things went differently from the plan sketched here:

- **The primary signal is sequence gaps, not underruns.** The roadmap argued for
  underruns because they are what the listener hears. In practice underruns have
  causes bitrate cannot fix — main-thread jank, a stalled sender — whereas over
  TCP a sequence gap can *only* mean the server discarded queued audio for this
  client. Underruns stayed as corroborating evidence, needing two in a window.
  Gap detection had been promised in the protocol spec since v1 and never
  implemented; this is what finally needed it.
- **Plain AIMD pumps, and had to be fixed.** On a link that is fine at 64 kbps
  and not at 80, textbook AIMD oscillated between 48 and 64 — a 25 % quality
  swing every twelve seconds, worse than simply sitting lower. Two changes fixed
  it: a failed probe reverts to the rate that was working rather than
  multiplying blindly downward, and each failed probe doubles the wait before the
  next. A unit test written to catch pumping caught it.

It settles slightly *below* capacity, which is deliberate — sitting exactly at
the limit means any fluctuation causes loss, so headroom is the point.

## Smaller, independent improvements

**QR-code pairing polish.** Already implemented for the address. Could carry a
one-time token in the URL fragment once authentication exists.

**mDNS discovery on the client.** Browsers cannot do mDNS lookups, so this only
helps if the user types `echo.local` and their OS resolves it. macOS does. Low
effort, unreliable payoff — see [LIMITATIONS.md](LIMITATIONS.md) §7.

**Recording.** The client already receives a clean PCM stream; writing it to a
WAV file via `showSaveFilePicker` is small. The reason it is not in v1 is legal,
not technical: it makes capturing other apps' audio to disk a one-click feature.

**Statistics page.** Underruns, overflows, jitter target over time, dropped
packets per client. The data already exists in `JitterBufferStats` and the
registry; it just needs somewhere to go.

**Multi-device volume sync.** Straightforward once there is a reason to want it.
Broadcast a `setVolume` control message and have clients follow it.

**Light theme.** Deliberately skipped: a second palette to maintain for a screen
that is glanced at rather than read. `EchoPalette` is already the single
swap point if this changes.

## Considered and rejected

**WebRTC transport.** Would improve behaviour on lossy networks, but needs
signalling infrastructure that contradicts "no backend, no internet." Revisit
only if LAN packet loss turns out to be a real problem in practice — on the
evidence so far it is not.

**Bidirectional audio (Mac → phone).** A different product.

**Casting to non-browser targets (Chromecast, AirPlay).** Both need protocol
work that dwarfs the rest of this project, and AirPlay's is proprietary.

**Bluetooth or USB transport.** Bluetooth re-encodes and adds latency, defeating
the purpose. USB would be lower latency than Wi-Fi but requires software on the
Mac, which the brief rules out.

## Version 2 protocol changes

Codec negotiation and Opus both shipped inside v1, so the list of things that
genuinely need a breaking change is now short:

- A shared clock estimate, so latency can be reported one-way instead of as
  RTT/2.
- Optional authentication: a pre-shared token from the QR code, sent in the
  WebSocket handshake.
- Forward error correction or in-band redundancy, if UDP transport is ever
  revisited.
