# Echo

Stream your Android phone's audio to your Mac's browser, over your own Wi-Fi.

No cloud. No account. No backend. No internet. Nothing to install on the Mac —
it just opens a web page.

```
┌──────────────────────────────┐          ┌──────────────────────────────┐
│  Nothing Phone (3a)          │          │  MacBook Air                 │
│                              │          │                              │
│  Spotify / YouTube / games   │          │            Browser           │
│            ↓                 │          │              ↑               │
│  AudioPlaybackCapture        │          │       Web Audio API          │
│            ↓                 │   Wi-Fi  │              ↑               │
│  Opus (or PCM) 20 ms packets │ ───────► │      Jitter buffer           │
│            ↓                 │          │              ↑               │
│  Embedded HTTP + WebSocket   │          │        WebSocket             │
└──────────────────────────────┘          └──────────────────────────────┘
        the server                                 the client
```

The phone is the server. The Mac is the client. Nothing else is involved.

## How you use it

1. Open Echo on the phone and tap **Start streaming**.
2. Grant the screen-capture prompt (this is how Android exposes audio capture).
3. Scan the QR code with the Mac's camera, or type the shown address into a
   browser.
4. Click **Enable audio** once — browsers require a click before any page may
   make sound.

Audio starts playing. Typical end-to-end latency on a quiet home network is
**30–60 ms**.

## Audio quality

Pick a preset in the browser. Each bundles a codec, a bitrate and a buffer depth:

| Preset | Codec | Wire rate | Latency | For |
| --- | --- | --- | --- | --- |
| Low latency | Opus | ~133 kbps | ~35 ms | Watching video |
| **Balanced** | Opus | ~133 kbps | ~50 ms | The default |
| Resilient | Opus | ~69 kbps | ~130 ms | Weak or busy Wi-Fi |
| Lossless | PCM | 1.536 Mbps | ~50 ms | A strong network |

Switching between the Opus presets is gapless. Only Lossless reconnects, because
the codec is fixed when a connection opens.

Within whichever preset you pick, Echo **adapts automatically**: it watches for
packets the phone had to drop and quietly reduces the bitrate when the network
struggles, then climbs back when it recovers. It never exceeds the preset you
chose, and never changes codec — the preset is the ceiling, and the browser says
so when adaptation is active.

Opus is used whenever both ends support it — the phone needs a `MediaCodec` Opus
encoder, the browser needs WebCodecs — and it is 11.6× less data than PCM, which
matters more for the phone's radio power draw than for bandwidth on a home
network. Latency is unchanged by the codec: 20 ms is already Opus's frame size,
so the only new delay is the encoder's ~6.5 ms lookahead.

Every Opus failure path falls back to PCM rather than to silence. The browser
shows which one you got in its Quality tile; the phone shows it in the Codec row.

## Status

| Component | State |
| --- | --- |
| Wire protocol | Implemented, specified in [`shared/protocol/PROTOCOL.md`](shared/protocol/PROTOCOL.md) |
| Browser client | Implemented and tested — jitter buffer under unit test; PCM *and* Opus playback verified against a protocol-accurate mock server |
| Codec negotiation | Verified end to end, including backwards compatibility with clients that predate it |
| Automatic bitrate | Verified against a mock link capped at 64 kbps: converges and holds |
| Android app | **Runs.** Installed and driven on an Android 17 emulator: capture starts, the server binds, a browser plays Opus from it. |

```
Android   64 tests   AssetPath 8 · ClientRegistry 5 · ClientSession 8
                     AudioPacket 6 · ControlMessage 15 · PayloadCodec 8
                     QualityRequest 8 · OpusCodecConfig 6
Browser   23 tests   jitter buffer 11 · adaptive bitrate 12
                                                    87 passed, 0 failed
```

Verified on-device: MediaProjection consent, the foreground service and its
capture indicator, `AudioPlaybackCapture` starting at 48 kHz, the Ktor server
binding, interface selection preferring `wlan0`, QR rendering, mDNS registration,
and a real browser decoding Opus end to end from the real encoder.

> [!IMPORTANT]
> Still unverified: **real audio content**. The emulator captures silence, so the
> pipeline has been proven to carry packets but not yet to carry music, and
> nothing has run on physical hardware. Battery, thermals and Wi-Fi behaviour are
> all untested. Work through [docs/TESTING.md](docs/TESTING.md) on a real phone.

## Repository layout

```
Echo/
├── android/                 Android app (Kotlin, Compose, MVVM) — the server
│   └── app/src/main/
│       ├── java/com/echo/audio/
│       │   ├── audio/       AudioPlaybackCapture → PCM
│       │   ├── protocol/    Binary framing + JSON control messages
│       │   ├── net/         Ktor HTTP/WebSocket server, client registry
│       │   ├── streaming/   StreamingEngine — the pipeline and its state
│       │   ├── service/     Foreground service + notification
│       │   ├── ui/          Compose UI, theme, components
│       │   └── di/          Manual dependency container
│       └── assets/web/      Compiled browser client (generated — do not edit)
│
├── web/                     Browser client (TypeScript, no framework) — the client
│   ├── src/
│   │   ├── protocol.ts      Wire format decoding
│   │   ├── connection.ts    WebSocket lifecycle + reconnect + latency probe
│   │   ├── audio/           Jitter buffer, AudioWorklet, playback graph
│   │   ├── quality.ts       Presets — codec, bitrate and buffer depth
│   │   ├── adaptive-bitrate.ts  Automatic bitrate control loop
│   │   ├── ui.ts            DOM binding + canvas visualiser
│   │   └── main.ts          Composition root
│   ├── public/              index.html, styles.css
│   ├── test/                Jitter buffer + bitrate control tests
│   └── scripts/             Build script + mock phone for development
│
├── shared/protocol/         The wire contract both sides implement
└── docs/                    Architecture, development, testing, deployment
```

## Getting started

**Browser client** (works on its own, against a mock phone):

```bash
cd web && npm install && npm run mock
```

Then open <http://localhost:8080>. This runs a protocol-accurate fake phone that
streams a test tone, so the entire client can be developed without an Android
device.

**Android app**: open the `android/` directory in Android Studio and run. See
[docs/DEVELOPMENT.md](docs/DEVELOPMENT.md) for the first-build notes.

## Documentation

| Document | What it covers |
| --- | --- |
| [Architecture](docs/ARCHITECTURE.md) | Component design and the reasoning behind each decision |
| [Protocol](shared/protocol/PROTOCOL.md) | Wire format, packet layout, control messages, back-pressure |
| [Development](docs/DEVELOPMENT.md) | Building, the mock server, project conventions |
| [Testing](docs/TESTING.md) | Automated tests and the manual device checklist |
| [Deployment](docs/DEPLOYMENT.md) | Building a release APK and installing it |
| [Limitations](docs/LIMITATIONS.md) | What Echo cannot do, and the security model |
| [Roadmap](docs/ROADMAP.md) | What shipped, what is next, and what was rejected |

## Requirements

- **Phone**: Android 10 (API 29) or newer. `AudioPlaybackCapture` does not exist
  below this and cannot be worked around.
- **Mac**: any browser with AudioWorklet support — Chrome, Edge, Safari 14.1+,
  Firefox 76+.
- Both devices on the same local network.

## Licence

MIT.
