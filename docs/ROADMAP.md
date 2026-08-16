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

## Next: adaptive bitrate

The server already knows each client's dropped-packet count and the latency each
one reports, and the client now reports its underrun and resync counts to itself.
Feed those into the encoder's bitrate rather than making the user pick — a
listener wants "it sounds right", not a knob.

The presets are the right foundation for this, and the right fallback: automatic
behaviour that guesses wrong is worse than no automation, so the manual choice
should stay. The natural shape is for adaptation to move *within* the chosen
preset's range rather than across presets, so the user's intent is never
overridden.

The signal to drive it from is the client's underrun rate, not the server's
dropped-packet count. Server-side drops mean the *network* is saturated, which is
already rare on a LAN; underruns mean the listener is actually hearing gaps,
which is the thing worth fixing.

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
