# Known limitations

Read this before filing a bug. Most of what follows is a platform constraint or
an accepted trade-off, not a defect.

## 1. Some apps cannot be captured — and this cannot be fixed

Android lets any app opt out of playback capture, and many do. An app is
capturable only when **all** of these hold:

- It sets `android:allowAudioPlaybackCapture="true"` in its manifest (the
  default is `true` for apps targeting API 29+, but many override it), and
- its playback does not use `ALLOW_CAPTURE_BY_NONE`, and
- its audio usage is one Echo matches: `USAGE_MEDIA`, `USAGE_GAME` or
  `USAGE_UNKNOWN`.

The platform mixer enforces this. There is **no workaround** — not root, not an
accessibility service, not a different API. Apps that block capture simply
produce silence.

Commonly blocked: subscription music services and anything playing DRM-protected
video. Commonly fine: browsers, podcast apps, most games, local media players.

**How to tell:** the waveform in the Android app is driven by real captured
amplitude. If a track is playing and the waveform is flat, that app has opted
out. This is the single most common support question, and the waveform is the
diagnostic.

Voice calls are never capturable, by policy.

## 2. There is no authentication or encryption

Echo serves plaintext HTTP and WebSocket on all interfaces, with no password.
**Anyone on the same network who can reach the phone's port can listen to the
audio.**

This is a deliberate trade-off for a zero-configuration tool on a trusted home
network. Adding TLS would require a certificate that a browser trusts, which on
a LAN means either a self-signed certificate (a full-page security warning every
time — fatal to the "open it and it works" goal) or a real certificate for a
real domain, which needs the internet.

**Do not run Echo on public, guest, café, hotel, or captive-portal Wi-Fi.**

Mitigations in place:

- The server runs only while streaming is explicitly started, and stops with the
  foreground service.
- The HTTP surface is three read-only routes. There are no writes, no
  user-supplied filesystem paths, and asset paths are validated against an
  allowlist (`AssetPath`, unit-tested).
- Cleartext traffic is restricted by `network_security_config.xml` to RFC 1918
  private ranges, so the app cannot make cleartext requests to the public
  internet even by mistake.

## 3. The reported latency is an estimate, and is optimistic

Echo reports `RTT/2 + jitter buffer depth`. It excludes:

- Android's internal capture latency (roughly 10–20 ms), and
- the Mac's audio output latency (roughly 5–15 ms).

Neither is observable from inside the protocol. True end-to-end latency is
therefore roughly 15–35 ms higher than the number displayed. Both UIs label the
figure as an estimate.

## 4. Opus needs both sides to support it

Echo prefers Opus (~133 kbps) and falls back to uncompressed PCM (1.536 Mbps).
The fallback engages when **either** end cannot do better:

- **The phone has no Opus encoder.** Not every Android build ships one, even
  though all of them ship a decoder. Echo checks `MediaCodecList` at runtime and
  simply stops advertising Opus if none is found.
- **The browser has no WebCodecs `AudioDecoder`.** Chrome and Edge are fine;
  Safari's support is more recent. The client probes before connecting and asks
  for PCM if the probe fails.

You can see which one you got in the Quality tile in the browser, and in the
Codec row on the phone. On PCM the sustained 1.536 Mbps is fine on modern Wi-Fi
but will drain the battery faster and is unlikely to behave well over a shared
hotspot.

One asymmetry worth knowing: capability detection is optimistic. A browser can
report Opus as supported, configure a decoder successfully, and *still* fail on
the first packet. Echo handles this by dropping Opus from its offer and
reconnecting on PCM, so the failure costs a brief gap rather than silence — but
the gap is real.

That path is not theoretical: it is exactly what happened the first time the app
ran on a device. Android's MediaCodec returns the Opus header wrapped in an
`AOPUSHDR` container, and `AudioDecoder` accepts the wrapper without complaint
before failing on every packet. Both ends now guard against it — the phone
unwraps the container, and the browser validates the magic before trusting a
header — but it is a good illustration of why the fallback exists.

## 5. Clock drift is corrected by discarding audio

The phone's and the Mac's audio clocks are independent crystals running at
imperceptibly different rates. Over a long session the buffer slowly fills or
drains. Echo corrects the filling case by discarding a few milliseconds at a
time (at most 8 ms per second, and only when the buffer's *trough* shows a real
surplus). The draining case surfaces as an occasional underrun.

In practice these corrections are inaudible. A resampler would be smoother but
is a great deal of machinery for something that fires rarely.

## 6. Only one phone, and IPv4 only

- Echo streams **from** one phone. Multiple browsers may listen to the same
  phone; streaming from two phones to one page is not supported.
- The address shown is IPv4 only. Link-local IPv6 needs a zone index that cannot
  usefully be typed into a browser or encoded in a QR code, and every home
  router hands out IPv4.

## 7. mDNS discovery is unreliable

Echo advertises `_echo-audio._tcp` via `NsdManager`, but many routers — mesh
systems and ISP-supplied boxes in particular — filter multicast or enable client
isolation. Discovery is therefore a convenience only. The QR code and the printed
IP address are the supported path, and a failure to advertise never prevents
streaming.

## 8. Streaming stops if the phone leaves the network

Changing Wi-Fi network, or turning Wi-Fi off, invalidates the address the browser
connected to. The browser will retry with backoff and reconnect automatically if
the phone returns to the *same* address; a new address means scanning the QR code
again.

## 9. Battery

Streaming holds a partial wake lock so capture survives the screen turning off.
Without it, doze throttles the capture loop and the stream stutters as soon as
the phone is put down. This is a real battery cost and is why the notification
carries a one-tap Stop.

## 10. The Android app has only been run on an emulator

It builds, installs, launches, captures, serves and streams — verified on an
Android 17 emulator, with a real browser decoding Opus from it. What that does
**not** cover:

- **Real audio content.** The emulator captures silence, so the pipeline is
  proven to carry packets, not music. Anything that only shows up with real
  signal — clipping, channel mapping, encoder quality — is untested.
- **Physical hardware.** Battery drain, thermal behaviour, Wi-Fi throughput and
  the actual latency over a real network are all unmeasured. The emulator's
  audio pipeline is slower than a real device's, so its latency figures are
  pessimistic rather than representative.
- **Nothing Phone (3a) specifically**, or any Snapdragon Opus encoder. The one
  exercised was the emulator's software `c2.android.opus.encoder`.

See the checklist in [TESTING.md](TESTING.md).
