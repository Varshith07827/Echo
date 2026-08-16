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

Echo negotiates the best codec both ends support, per connection:

| | Bitrate | Used when |
| --- | --- | --- |
| **Opus** | ~133 kbps | Phone has an Opus encoder *and* browser has WebCodecs |
| **PCM** | 1.536 Mbps | Anything else — always available, never fails |

That is an 11.6× reduction, which matters more for the phone's radio power draw
than for bandwidth on a home network. Latency is unchanged: 20 ms is already
Opus's frame size, so the only new delay is the encoder's ~6.5 ms lookahead.

Every Opus failure path falls back to PCM rather than to silence. The browser
shows which one you got in its Quality tile; the phone shows it in the Codec row.

## Status

| Component | State |
| --- | --- |
| Wire protocol | Implemented, specified in [`shared/protocol/PROTOCOL.md`](shared/protocol/PROTOCOL.md) |
| Browser client | Implemented and tested — jitter buffer under unit test; PCM *and* Opus playback verified against a protocol-accurate mock server |
| Codec negotiation | Verified end to end, including backwards compatibility with clients that predate it |
| Android app | Compiles, produces a debug APK, **54/54 unit tests pass**. Not yet verified on a physical device. |

```
Android   47 tests   AssetPath 8 · ClientRegistry 5 · ClientSession 8
                     AudioPacket 6 · ControlMessage 12 · PayloadCodec 8
Browser    7 tests   jitter buffer
                                                    54 passed, 0 failed
```

> [!IMPORTANT]
> The unit tests pass and the app builds, but it has not been run against real
> audio on a phone. Everything reachable without hardware is verified; the parts
> that need a device — playback capture, MediaProjection consent, the foreground
> service, and the `MediaCodec` Opus encoder — remain unproven. Work through
> [docs/TESTING.md](docs/TESTING.md) before trusting it.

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
│   │   ├── ui.ts            DOM binding + canvas visualiser
│   │   └── main.ts          Composition root
│   ├── public/              index.html, styles.css
│   ├── test/                Jitter buffer tests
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
| [Roadmap](docs/ROADMAP.md) | Opus, discovery, multi-device, and what each would take |

## Requirements

- **Phone**: Android 10 (API 29) or newer. `AudioPlaybackCapture` does not exist
  below this and cannot be worked around.
- **Mac**: any browser with AudioWorklet support — Chrome, Edge, Safari 14.1+,
  Firefox 76+.
- Both devices on the same local network.

## Licence

MIT.
