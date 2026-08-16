# Deployment

Echo is a personal-use LAN tool, so "deployment" means building an APK and
putting it on your own phone. There is no server to deploy — that is the point.

## Debug build

```bash
cd android
./gradlew installDebug
```

Installs as **Echo (debug)** with the application ID `com.echo.audio.debug`, so
it can sit alongside a release build without conflict.

## Release build

Release builds are minified and resource-shrunk, which is where the ProGuard
rules in `app/proguard-rules.pro` matter — Ktor resolves engines reflectively
through `ServiceLoader` and will fail at runtime if stripped.

### 1. Create a signing key

```bash
keytool -genkey -v -keystore echo-release.jks \
  -keyalg RSA -keysize 2048 -validity 10000 -alias echo
```

Keep this file and its password out of the repository. `.gitignore` already
excludes `*.jks` and `keystore.properties`.

### 2. Point the build at it

Create `android/keystore.properties`:

```properties
storeFile=/absolute/path/to/echo-release.jks
storePassword=…
keyAlias=echo
keyPassword=…
```

Then add to `app/build.gradle.kts`, above the `android { }` block:

```kotlin
val keystoreProperties = java.util.Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
```

and inside `android { }`:

```kotlin
signingConfigs {
    create("release") {
        if (keystoreProperties.containsKey("storeFile")) {
            storeFile = file(keystoreProperties.getProperty("storeFile"))
            storePassword = keystoreProperties.getProperty("storePassword")
            keyAlias = keystoreProperties.getProperty("keyAlias")
            keyPassword = keystoreProperties.getProperty("keyPassword")
        }
    }
}
```

and reference it from the release build type:

```kotlin
release {
    signingConfig = signingConfigs.getByName("release")
    // …existing minify settings
}
```

This is left out of the committed build file on purpose: a build that silently
falls back to the debug key produces an APK that looks releasable and is not.

### 3. Build and install

```bash
cd android
./gradlew assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

### 4. Verify the shrunk build

Minification is where a working debug build most often breaks. After installing
a release APK, re-run at minimum:

- Start streaming — catches stripped Ktor engine classes.
- Connect a browser — catches stripped WebSocket handling.
- Confirm the QR code renders — catches stripped ZXing.

If any fail, check `app/build/outputs/mapping/release/` and add the missing
`-keep` rule.

## Before you build a release

- [ ] `cd web && npm test` passes
- [ ] `cd android && ./gradlew test` passes
- [ ] The web client is freshly compiled into `assets/web` (the Gradle build does
      this automatically when Node is present)
- [ ] `versionCode` and `versionName` bumped in `app/build.gradle.kts`
- [ ] The manual checklist in [TESTING.md](TESTING.md) has been run on a device

## Distributing to other people

Echo is not built for store distribution, and Google Play would likely reject it:
it requests `RECORD_AUDIO` and MediaProjection to capture other apps' audio,
which is a sensitive combination requiring justification Play is unlikely to
accept for a personal tool.

For sharing with a few people, distribute the APK directly. They will need to
allow installation from unknown sources, and should read
[LIMITATIONS.md](LIMITATIONS.md) — particularly §2, on the absence of
authentication.

## Uninstalling

```bash
adb uninstall com.echo.audio
```

Echo stores only a single accent-colour preference and writes nothing else to
disk. There is no data to clean up.
