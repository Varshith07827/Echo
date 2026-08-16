# Testing

## Automated tests

### Browser client — `cd web && npm test`

Twenty-three tests covering the jitter buffer and the bitrate control loop, the one component whose correctness
cannot be judged from the UI (a bug there is an occasional click, not a visible
fault). They run on a synthetic clock, so packet arrival is exact and the
assertions can be sharp — a live server's own timing jitter would mask the
faults these are looking for.

| Test | What would break without it |
| --- | --- |
| fills to target before playing | Playback starts on the first packet and immediately underruns |
| steady arrival, no underruns | Latency creeps upward on a perfect network |
| fast sender corrected gradually | Sawtooth latency; each correction audibly discards audio |
| slow sender underruns and adapts | Buffer never grows to survive a bad network |
| bursty arrival absorbed | Drift correction eats normal Wi-Fi bursts, then starves the gap |
| reset re-arms the fill phase | Stale audio replays after a reconnect |
| overflow drops oldest | Buffered latency grows without bound |
| stalled consumer resynced | 300 ms of startup backlog taxes every stream for 30 s |
| deep buffering not mistaken for a stall | The Resilient preset is silently undone |
| raising the target refills | A deeper preset quietly does nothing |
| lowering the target keeps playing | Switching presets while listening causes a gap |
| starts and stays at the ceiling | Quality is taken away without cause |
| backs off on packet loss | Congestion is never acted on |
| one underrun tolerated, two not | Every buffer wobble drops quality |
| never sinks below the floor | Adaptation drifts toward zero |
| recovers to the ceiling, stops there | A blip permanently degrades the stream |
| recovery slower than back-off | Probing re-causes the congestion it is testing |
| finds a marginal link's capacity | Audible quality pumping |
| probes taper off on a capped link | A limited link is disturbed forever |
| climbs back when a link recovers | Backing off becomes a one-way door |
| ignores sub-threshold changes | Encoder restarts, and gaps, chasing noise |
| preset change resets adaptation | A new preset inherits the old one's degradation |

The tests import the **compiled** artifact from `assets/web/js/`, so what is
tested is exactly what ships in the APK.

### Android — `cd android && ./gradlew testDebugUnitTest`

64 tests across eight suites, all passing.

| Suite | Covers |
| --- | --- |
| `AudioPacketTest` | Byte-exact binary header layout, including uint32 wrap and short reads |
| `ControlMessageTest` | JSON control messages, `hello` per codec, base64 OpusHead; forgiving parse |
| `PayloadCodecTest` | Codec negotiation, including every backwards-compatibility path |
| `ClientSessionTest` | Drop-oldest back-pressure, drop accounting, client metadata |
| `ClientRegistryTest` | Per-codec fan-out, `hasClientsFor`, `hello`-before-audio ordering |
| `QualityRequestTest` | Bitrate clamping, lowest-request-wins across listeners |
| `OpusCodecConfigTest` | Unwrapping MediaCodec's `AOPUSHDR` container, from bytes captured on a device |
| `AssetPathTest` | Path-traversal rejection — the only untrusted-input boundary |

`AudioPacket` is asserted byte by byte rather than round-tripped through a Kotlin
decoder, because the real decoder is the TypeScript client. A round-trip test
would pass happily even if both ends agreed on a layout that differs from the
spec.

**If `./gradlew` is missing**, the wrapper JAR is not committed. Either let
Android Studio generate it, or run Gradle directly — Android Studio's bundled
JDK works and needs no separate install:

```bash
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" \
  ~/.gradle/wrapper/dists/gradle-8.13-bin/*/gradle-8.13/bin/gradle testDebugUnitTest
```

Gradle prints no counts on success. To see them:

```bash
grep -ho 'tests="[0-9]*"' android/app/build/test-results/testDebugUnitTest/*.xml
```

## Running on an emulator

Most of the checklist below can be worked through without a phone. Android
Studio's bundled tools are enough:

```bash
~/Library/Android/sdk/emulator/emulator -avd <your-avd> &
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.echo.audio.debug/com.echo.audio.MainActivity
```

To reach the emulator's server from a browser on the host, forward the port —
the emulator's own IP (10.0.2.x) is not routable from outside it:

```bash
adb forward tcp:8080 tcp:8080
```

Then open <http://localhost:8080>. `adb logcat | grep Echo/` shows the server
side. Note the emulator captures **silence**, so this proves the pipeline
carries packets, not that it carries music.

## Manual test checklist

Work through this on first bring-up. It is ordered so that each step's
prerequisites are already verified.

### Bring-up

- [ ] Project builds: `./gradlew assembleDebug`
- [ ] Unit tests pass: `./gradlew test`
- [ ] App installs and launches without crashing
- [ ] Home screen renders: wordmark, dot matrix, status card, Start button

### Permissions and consent

- [ ] Tapping **Start streaming** requests `RECORD_AUDIO` (and, on Android 13+,
      `POST_NOTIFICATIONS`)
- [ ] Denying `RECORD_AUDIO` shows the explanatory notice and does not proceed
- [ ] Denying notifications warns but still starts
- [ ] The screen-capture consent dialog appears after permissions are granted
- [ ] Cancelling consent shows the "declined" notice and leaves the app idle
- [ ] Granting consent starts the stream

### Codec negotiation and presets

Verified against the mock phone already; these confirm the *device* half.

- [ ] Chrome connects and the browser's Quality tile reads **Opus**
- [ ] The phone's Codec row reads **Opus · 128 kbps**
- [ ] Bitrate reads ~130 kbps, not ~1536
- [ ] Audio sounds clean — no warbling, metallic edge, or dropouts
- [ ] Logcat shows `Echo/Opus: Opus encoder started`
- [ ] If the device has no Opus encoder, logcat says so and PCM is used instead
- [ ] Force PCM by opening `http://phone-ip:8080/?` in a browser with WebCodecs
      disabled, or temporarily return `['pcm']` from `detectSupportedCodecs` —
      the stream should still play, at ~1536 kbps
- [ ] Two browsers at once, one on each codec: both play correctly
- [ ] Switching between Low latency / Balanced / Resilient is **gapless** — no
      dropout, and the phone's Preset row follows
- [ ] Resilient drops the bitrate to ~69 kbps and deepens the buffer to ~130 ms
- [ ] Switching to Lossless reconnects and lands on PCM at ~1541 kbps
- [ ] The preset survives a page reload
- [ ] Two browsers on different Opus presets: the phone encodes at the *lower*
      bitrate, and the browser asking for more shows the "another device asked
      for…" note

### Streaming

- [ ] Foreground notification appears, showing the `http://ip:port` address
- [ ] IP address shown matches the phone's Wi-Fi address
- [ ] QR code renders and scans from the Mac's camera
- [ ] Opening the address in Chrome loads the Echo page
- [ ] Page shows "Connected to \<phone name\>"
- [ ] Clicking **Enable audio** starts playback
- [ ] **Audio is actually audible and undistorted**
- [ ] Left and right channels are correct and not swapped
- [ ] Phone's status card switches to "Connected" and names the Mac
- [ ] Waveform on the phone moves with the audio
- [ ] Waveform in the browser moves with the audio
- [ ] Latency reads in the 30–90 ms range
- [ ] Bitrate matches the chosen preset (~133 kbps Opus, ~1541 kbps PCM)
- [ ] Volume slider changes loudness smoothly, with no clicks

### Robustness

- [ ] Screen off: audio continues (wake lock)
- [ ] App backgrounded: audio continues
- [ ] Rotating the phone: stream is unaffected, no consent re-prompt
- [ ] Turning the Mac's Wi-Fi off and on: browser reconnects by itself
- [ ] Stopping from the notification: stream ends, notification clears
- [ ] Stopping from the app: browser shows "stopped streaming", then reconnects
      when streaming restarts
- [ ] Revoking capture from the system UI: app returns to idle cleanly
- [ ] Second browser tab: both play; phone reports 2 devices
- [ ] Leaving it running 30+ minutes: no drift, no growing latency, no leak

### Browsers

- [ ] Chrome
- [ ] Edge
- [ ] Safari (worth extra attention — it is the strictest about AudioContext gestures)
- [ ] Firefox, if you care about it

### Negative cases

- [ ] Airplane mode on the phone: Start shows the "not connected to Wi-Fi" error
- [ ] Another app already on port 8080: shows the port-in-use error
- [ ] Playing audio from a capture-blocked app (e.g. a subscription music
      service): waveform stays flat — expected, see [LIMITATIONS.md](LIMITATIONS.md)
- [ ] `http://phone-ip:8080/../AndroidManifest.xml` returns 404, not a file

## What is *not* covered

- No instrumented (on-device) tests. The parts worth testing on a device —
  MediaProjection consent, foreground service lifecycle, real capture — are
  exactly the parts that need manual verification anyway.
- No UI tests. The Compose surface is a thin projection of `StreamingState`;
  testing it would mostly assert that Compose works.
- The `ScriptProcessorNode` fallback is only exercised if a browser lacks
  AudioWorklet. To test it deliberately, temporarily force the fallback in
  `EchoPlayer.createEngine`.
