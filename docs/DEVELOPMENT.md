# Development guide

## Prerequisites

| Tool | Version | Needed for |
| --- | --- | --- |
| Node.js | 18+ | Browser client build, tests, mock server |
| JDK | 17 | Android build |
| Android Studio | Ladybug (2024.2) or newer | Android build |
| Android SDK | API 35 | `compileSdk` / `targetSdk` |

The two halves are independent: the browser client can be developed with no
Android toolchain at all, and the Android app builds without Node (it falls back
to the committed client in `assets/web`).

## Browser client

```bash
cd web
npm install
```

| Command | What it does |
| --- | --- |
| `npm run build` | Compiles TypeScript into `android/app/src/main/assets/web/` |
| `npm run typecheck` | Types only, no emit |
| `npm test` | Builds, then runs the jitter buffer tests |
| `npm run mock` | Builds, then serves a protocol-accurate fake phone on :8080 |
| `npm run clean` | Empties the generated assets directory |

### The mock phone

`npm run mock` is the main development loop. It implements the server half of
the protocol exactly — the same `hello`, the same 12-byte binary header, the same
20 ms cadence — and streams a 440 Hz/660 Hz stereo tone. A client that works
against it works against the phone.

It also implements **codec negotiation and real Opus encoding** (via
`opusscript`, a pure-JS libopus with no native build step), so the browser's
WebCodecs decode path can be exercised without an Android device. It reads the
`codecs` query parameter exactly as the phone does and constructs a real RFC 7845
OpusHead, so a client that decodes here decodes on the phone.

To force a codec while developing, connect by hand:

```
ws://localhost:8080/audio?codecs=pcm
ws://localhost:8080/audio?codecs=opus,pcm
```

Three details make it a trustworthy instrument rather than a toy:

- **Deadline-based pacing.** `setInterval(20)` on Node drifts and bunches, which
  a client sees as a burst followed by a gap — indistinguishable from a bad
  network. Tracking an absolute deadline keeps the long-run rate locked to real
  time, the way a hardware audio clock does. (An earlier `setInterval` version
  made the jitter buffer look like it was swinging between 24 ms and 124 ms; it
  was the mock, not the buffer.)
- **Distinct tones per channel** (440 Hz left, 660 Hz right), so a channel swap
  or an accidental mono downmix is immediately audible — and, because they are
  pure tones, a decode bug shows up as a measurably wrong frequency rather than
  as a vague "sounds off".
- **A hand-built OpusHead** with the standard 312-sample pre-skip, matching what
  MediaCodec's `csd-0` provides on the phone.

To test reconnection, stop and restart the mock while the page is open. The
client should show "Reconnecting…", back off, and resume by itself.

To exercise **loss handling and automatic bitrate**, which a healthy loopback
connection never triggers, give the mock a link model:

```bash
MOCK_DROP_PERCENT=4 MOCK_LINK_CAPACITY_BPS=64000 npm run mock
```

The mock then drops packets *while still advancing the sequence number* — exactly
what the phone does when a client's queue overflows — but only above the
configured capacity, so adaptation has a real level to find rather than a
uniformly broken path. Watch the console for `Echo: adapting bitrate to …`.

### Generated output is committed

`android/app/src/main/assets/web/` is build output, but it is checked in so that
`./gradlew assembleDebug` works on a machine with no Node toolchain. The Gradle
build regenerates it when Node *is* available, and warns and uses the committed
copy when it is not.

**Never edit files under `assets/web/` directly.** They are overwritten on every
build.

## Android app

Open the `android/` directory in Android Studio and run.

### First build

Some friction is expected — the project has never been compiled (see the
[README](../README.md)):

1. **No Gradle wrapper JAR.** `gradle/wrapper/gradle-wrapper.properties` is
   present but the binary JAR is not committed. Android Studio will offer to
   generate it, or run `gradle wrapper` if you have Gradle installed.
2. **Dependency versions** in `gradle/libs.versions.toml` were written from
   memory. If a version does not resolve, take the current stable release.
3. Ktor pulls in JVM-only optional classes that never execute on Android; the
   `-dontwarn` rules in `proguard-rules.pro` cover the known ones.

### Running without a device

`FakeAudioCaptureSource` (in the test source set) generates a tone with the same
packet shape as real capture, so the server, protocol and UI can be exercised on
an emulator with no MediaProjection dialog. Swap the factory in `EchoContainer`:

```kotlin
captureSourceFactory = { FakeAudioCaptureSource(paced = true) }
```

`paced = true` emits in real time, which is what you want when listening;
tests leave it off so they run instantly.

### Where things live

| Package | Responsibility |
| --- | --- |
| `core` | Configuration constants, logging facade, preferences |
| `audio` | Capture abstraction and its `AudioPlaybackCapture` implementation |
| `protocol` | Binary framing and JSON control messages |
| `net` | Ktor server, client registry and sessions, address resolution, mDNS |
| `streaming` | `StreamingEngine` — the pipeline and its observable state |
| `service` | Foreground service and notification |
| `ui` | Compose theme, components, home screen, ViewModel |
| `di` | Manual dependency container |

## Conventions

- **The protocol spec is the contract.** Changing the wire format means changing
  `shared/protocol/PROTOCOL.md`, the Kotlin `protocol` package, and
  `web/src/protocol.ts` together. `AudioPacketTest` asserts the byte layout
  against the spec specifically so a one-sided change fails loudly.
- **Comments explain *why*.** What the code does should be evident from its
  names; a comment earns its place by recording a decision, a constraint, or a
  bug it prevents.
- **Nothing suspends on the audio hot path.** If a change makes
  `broadcastAudio` able to block, it is wrong regardless of how it reads.
- **Layers stay separable.** `connection.ts` has no audio, `player.ts` has no
  network, `ui.ts` has neither; only `main.ts` sees all three.

## Changing the audio format

Sample rate, channel count and packet duration are all derived from
`EchoConfig`. The client learns them at runtime from `hello`, so changing them
on the phone needs no client change — but do update
`shared/protocol/version.json` and the mock server's constants to match, or the
mock stops being a faithful instrument.
