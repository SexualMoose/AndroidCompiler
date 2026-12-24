# AndroidCompiler

On-device Android APK compiler: an Android app that builds Gradle-based Android projects directly
on a phone or tablet, with no PC, by bundling the OpenJDK 17 launcher and AAPT2 in its APK and
downloading the rest of the toolchain at runtime. No root and no Termux install required.

**Status:** **broken for new installs.** Termux replaced `openjdk-17` 17.0.19 with 17.0.20 (the
pinned 17.0.19 `.deb` returned 404 when checked on 2026-10-10), so a fresh install cannot finish
first-run setup. Devices that already downloaded 17.0.19 still work. Otherwise maintenance-only:
**v1.1.11 (versionCode 13)**, which adds FleetReporter crash, freeze and error reports (below); the
on-device Gradle (`assembleDebug`) path is the one that has been exercised. No tests, no CI.
Details and the fix steps: [PROJECT-DOCUMENTATION.md](PROJECT-DOCUMENTATION.md).

## Quickstart

Requirements: JDK 21, Android SDK platform 35. Target device: arm64-v8a or x86_64 running
Android 12+ (API 31+). `minSdk` is 28, but Android 9–11 has not
been tested (see Known Issues in [PROJECT-DOCUMENTATION.md](PROJECT-DOCUMENTATION.md)).

```bash
gh repo clone SexualMoose/AndroidCompiler && cd AndroidCompiler
chmod +x gradlew               # gradlew is committed without the executable bit (or use: sh gradlew …)
echo "sdk.dir=/path/to/Android/sdk" > local.properties   # gitignored
./gradlew assembleDebug        # → app/build/outputs/apk/debug/app-debug.apk
./gradlew installDebug         # install on a connected device/emulator
```

On the device: first launch → **Download All Components** (the Setup screen says ~250 MB;
≈263 MB decimal) → **Compiler** tab → **Select ZIP** → **Compile** → **Install APK**.
**Currently broken on a fresh install:** the OpenJDK download fails with HTTP 404, so the app never
gets past the Setup screen until the JDK pin is bumped and the APK is rebuilt (see Known Issues
in [PROJECT-DOCUMENTATION.md](PROJECT-DOCUMENTATION.md)).

## Crash and error reports (FleetReporter)

**FleetReporter 1.2** (2026-12-23): follows the app's "Crash and error log" switch (Settings > Crash and error log); off = nothing captured, queued or sent. That log stays on the phone.

**FleetReporter 1.1** (1.1.12, versionCode 14, 2026-10-20): The freeze watchdog runs only while the app is on screen; on Android 11+ the freezes and native crashes it misses arrive from Android's exit records at the next start; reports go only to FleetGuardian signed with the fleet release key; UUIDs and MAC addresses are redacted; and each queued report is sent by exactly one process. Details: FleetGuardian `docs/fleet-reporter/README.md`.

Since 1.1.11, `app/src/main/kotlin/com/androidcompiler/fleet/FleetReporter.kt` (installed in
`AndroidCompilerApplication.onCreate()`) reports crashes, freezes (ANR: the main thread blocked
for more than 5 s) and the errors and warnings the app logs on purpose to FleetGuardian, the fleet
manager app on the same phone. FleetGuardian forwards them to the Jarvis server's Reports, and a
fatal one can start an automatic fix. Emails, tokens and other secrets are redacted before a report
leaves the app. Without FleetGuardian 0.3.0+ on the phone, reports wait in a queue of at most 50
and nothing else changes. Details: [PROJECT-DOCUMENTATION.md](PROJECT-DOCUMENTATION.md).

## License

No license has been chosen yet (no LICENSE file), so all rights are reserved by default. The
repository and APK bundle third-party binaries under their own licenses — including OpenJDK
launcher binaries under **GPLv2 with Classpath Exception** — see [NOTICE](NOTICE). The license
texts and source offer those licenses require are not yet included (see NOTICE).
