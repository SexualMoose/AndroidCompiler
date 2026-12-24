# AndroidCompiler — Project Documentation

An Android app that builds Gradle-based Android projects on the phone or tablet itself, with no
computer, and can act as a build node for another app on the same device. It downloads its build
tools when they are first needed.

_Updated 2026-12-24 for **1.2.1 (`versionCode` 17)**, the first published build of the 1.2 line, checked against the source._

## Overview / Purpose

AndroidCompiler turns an Android device into a self-contained Android build environment. The user
picks a project ZIP; the app unpacks it, installs whatever the build needs (a JDK (Java Development
Kit), AAPT2 (Android Asset Packaging Tool 2), the Gradle wrapper, the Android platform the project
compiles against), runs the project's own Gradle build, and hands the finished APK (Android Package)
to the system installer.

Since 1.2.0 the app is also a **build node**: another app of the owner's fleet can send it a project
ZIP, follow the build, and collect the result. The interface is in
[docs/BUILD-NODE-CONTRACT.md](docs/BUILD-NODE-CONTRACT.md).

The core technical problem: Android 10 and later do not let an app run a program file from its own
data folder, which is where downloaded tools have to live. The app ships one very small program,
`libacexec.so`, in the one folder an app may run programs from, and uses it to start the downloaded
tools through the system linker (see Architecture). Nothing in the app depends on the version of the
downloaded tools, so they can change without a new app release.

Only Gradle projects are supported. Any other ZIP is refused with a message saying what is missing.

## Status

**Working, in active development.** Evidence:

- **Current version: 1.2.1 (`versionCode` 17), published to the fleet store on 2026-12-24** for all
  four processor types. The fleet publish step adds one to the patch number and to `versionCode` each
  time it ships and commits that to `main`. The version before it was 1.1.14 (`versionCode` 16).
- 1.2.0 replaces the way tools are obtained and started. Earlier versions carried OpenJDK (Open Java
  Development Kit) launchers locked to one exact Java release and stopped working on new installs
  when Termux removed that release. That design is gone.
- 1.2.0 adds the build node, a job queue, cancellation, incremental repeat builds, Android platforms
  28 to 37, and packaging for all four Android processor types.
- 1.2.0 removes the single-file compile path for projects without Gradle, and the keystore controls.
- On-device results are in the table under Testing.
- **The other two halves of the build node were built on 2026-12-24** (FleetGuardian 0.5.72 and the
  fleet server routes), tested together on an emulator. The server routes still have to be deployed;
  see Known Issues / TODO.
- 22 unit tests. There is no automated build service: the repository has no `.github/workflows/`.

## Technical Requirements

To build the app itself:

- **JDK (Java Development Kit) 17.** `build-logic/convention` asks for a version 17 toolchain and
  nothing downloads one automatically; the app modules compile to Java 17 bytecode too. Gradle may
  itself run on a newer Java as long as a Java 17 is installed where Gradle can find it. The fleet
  server builds with Java 17, which is why the build logic no longer asks for 21.
- **Gradle 8.11.1** through the committed wrapper.
- **Android Gradle Plugin 8.7.3**, **Kotlin 2.1.0**, **Kotlin Symbol Processing 2.1.0-1.0.29**
  (`gradle/libs.versions.toml`).
- **Android SDK (Software Development Kit)** with platform **35** (`compileSdk` and `targetSdk` are
  35, `minSdk` is 28).
- Network access for Maven and Google dependencies.
- The Android NDK (Native Development Kit), r26 or newer, **only** to rebuild `libacexec.so`. The
  built files are committed, so a normal build does not need it.

To run it on a device:

- Android 9 or later, on `arm64-v8a`, `armeabi-v7a`, `x86_64` or `x86`. See Known Issues for what has
  not been run on real 32-bit hardware.
- Internet access for the first tool download and for Gradle builds.
- Free storage. The tool set is about 100 MB to download (the Setup screen shows its own estimate).
  Each Android platform is another 52 to 78 MB. Everything takes more room once unpacked, and Gradle
  adds its own distribution and the project's dependencies.
- The "Install unknown apps" permission, to install what it builds.
- No root and no Termux app.

A build gets 45 percent of the device's memory (`BuildSizing`), but no less than 768 MB and no more
than 6144 MB, and at most 1024 MB when the app runs as a 32-bit process. Settings ▸ Build node shows what
builds get on the device.

Accounts and keys: none.

## Dependencies

Declared in `gradle/libs.versions.toml`:

| Library | Version | License |
|---|---|---|
| Jetpack Compose bill of materials (`ui`, `ui-graphics`, `ui-tooling`, `material3`, `material-icons-extended`) | 2024.12.01 | Apache License 2.0 |
| AndroidX activity-compose | 1.9.3 | Apache License 2.0 |
| AndroidX core-ktx | 1.15.0 | Apache License 2.0 |
| AndroidX lifecycle-runtime-compose, lifecycle-viewmodel-compose | 2.8.7 | Apache License 2.0 |
| AndroidX navigation-compose | 2.8.5 | Apache License 2.0 |
| AndroidX datastore-preferences | 1.1.1 | Apache License 2.0 |
| AndroidX documentfile | 1.0.1 | Apache License 2.0 |
| Hilt / Dagger (`hilt-android`, `hilt-compiler`) | 2.53.1 | Apache License 2.0 |
| AndroidX hilt-navigation-compose | 1.2.0 | Apache License 2.0 |
| kotlinx-coroutines (core, android) | 1.9.0 | Apache License 2.0 |
| kotlinx-serialization-json | 1.7.3 | Apache License 2.0 |
| OkHttp | 4.12.0 | Apache License 2.0 |
| `org.tukaani:xz` (unpacks Termux packages) | 1.10 | Zero-Clause Berkeley Software Distribution license |
| JUnit (tests only) | 4.13.2 | Eclipse Public License 1.0 |

Build-time only, all Apache License 2.0: Android Gradle Plugin 8.7.3, Kotlin Gradle plugin and
Compose compiler plugin 2.1.0, Kotlin Symbol Processing 2.1.0-1.0.29, the kotlinx-serialization
plugin, the Hilt Gradle plugin. The catalog also has version entries for `coil` and `material3` that
nothing uses.

Committed in the repository:

- `prebuilts/native-jniLibs/<processor type>/libacexec.so`: this project's own code, built from
  `native/acexec.c`.
- `gradle/wrapper/gradle-wrapper.jar`, `gradlew`, `gradlew.bat`: Gradle wrapper, Apache License 2.0.

Downloaded on the device at run time, not part of the APK (Android Package) (details in
[NOTICE](NOTICE)):

| What | From | When | Check |
|---|---|---|---|
| `openjdk-17` and its libraries | Termux | First setup or first build | Size and SHA-256 (Secure Hash Algorithm, 256-bit) from the Termux package index |
| `openjdk-21` and its libraries | Termux | When a project asks for a Java 21 toolchain, or a build request asks for Java 21 | Same |
| `aapt2` and its libraries | Termux | First setup or first build | Same |
| `gradle-wrapper.jar` | Gradle's GitHub repository, tag `v8.11.1`, then `v8.13.0` | First setup or first build | SHA-256 (Secure Hash Algorithm, 256-bit) built into `ToolchainRegistry.kt`, equal to the value Gradle publishes for that wrapper |
| Android platforms 28 to 36, 36.1 and 37.0 | Google | When a project compiles against one | Size and SHA-1 (Secure Hash Algorithm 1) listed in `AndroidPlatforms.kt` |
| Gradle distributions, plugins, project dependencies | Whatever the project names | During the build | Gradle's own checks |

Termux tools are not pinned: the app installs the version the index lists on that day. On 2026-12-24
that was `openjdk-17` 17.0.21.1, `openjdk-21` 21.0.13.1 and `aapt2` 16.0.0.4-4.

## Setup Instructions

```bash
# 1. Clone. gradlew is committed without the executable bit, so run it with sh.
gh repo clone SexualMoose/AndroidCompiler
cd AndroidCompiler

# 2. Install Java 17 and the Android platform 35. Point local.properties
#    (ignored by git) at your Android SDK if ANDROID_HOME is not set:
echo "sdk.dir=/path/to/Android/sdk" > local.properties

# 3. Only if you change native/acexec.c: rebuild the launcher for all four
#    processor types. Writes into prebuilts/native-jniLibs/; commit the result.
ANDROID_NDK_HOME=/path/to/ndk sh native/build.sh
```

## Build & Run

```bash
sh gradlew assembleDebug                  # app/build/outputs/apk/debug/app-debug.apk
sh gradlew installDebug                   # install on a connected device or emulator
sh gradlew :toolchain:testDebugUnitTest   # unit tests
sh gradlew assembleRelease                # shrunk; unsigned, see below
```

The repository has no `signingConfig`, so the release output is unsigned and must be signed before
it can be installed.

`useLegacyPackaging = true` in `app/build.gradle.kts` must stay. It makes the installer unpack
`libacexec.so` into the app's native library folder. Left inside the package it could not be run, and
no build would start. `keepDebugSymbols` for the same file keeps the build from rewriting it.

## Usage

1. Install the app. The first start shows a **Setup** screen while any tool is missing. Tap
   **Download All Components**: OpenJDK 17 (Open Java Development Kit), AAPT2 (Android Asset
   Packaging Tool 2) and the Gradle wrapper. The other screens open when all three are installed.
   Devices updating from a version before 1.2.0 see Setup again, because the old tool layout is
   replaced.
2. There are four tabs: **Compiler**, **Monitor**, **Components**, **Settings**.
3. **Compiler**: **Select ZIP**, then **Compile**. The ZIP must hold a Gradle project at its top level
   or inside one top-level folder.
   - The first build asks for permission to show notifications (Android 13 and later). The build
     runs whatever the answer is.
   - **Cancel** stops the build and the programs it started. After a successful build the button
     reads **Build again**.
   - "Build versions" shows what was found in the project and lets you override the Gradle version
     (7.6.6 to 9.9.4) and the Android platform the project compiles against (28 to 36).
   - The log on screen keeps the last 4000 lines.
   - The app runs `assembleDebug`. Other tasks are available through the build node.
4. On success, **Install APK** opens the system installer. The file is also copied to the app's own
   `output/` folder in external storage, and to the output folder chosen in Settings through
   Android's document access. On failure, **Generate Claude Fix Prompt** copies the errors with source
   context to the clipboard; nothing is sent anywhere.
5. **Components**: status and download per tool, Download All, Refresh, and **Gradle Build Cache ▸
   Clear** (removes Gradle's caches and downloaded distributions, not the tools).
6. **Monitor**: processor, memory and network use. When Android does not let the app read the
   device-wide processor figure, it shows the app's own use, builds included.
7. **Settings**:
   - Appearance: Light, Dark or OLED (Organic Light-Emitting Diode) black.
   - Build node: "Accept builds from FleetGuardian" (on by default); "Builds while the app is
     closed", with **Allow** to turn off battery optimisation for the app; and what a build gets on
     this device.
   - Storage: default input folder (where the ZIP picker opens), default output folder, incremental
     file names (keeps earlier files instead of replacing them).
   - Updates: compares the installed Java 17 and AAPT2 (Android Asset Packaging Tool 2) with the
     Termux repository and reinstalls them on request.
   - Diagnostics: crash and error log. About: the installed version.

Builds started on the screen run as jobs: they keep going when the screen is left, and show a
notification with progress and a **Cancel** action. That action cancels every unfinished job, queued
and remote ones included.

Diagnostics: logcat tag `ACBuild`; `files/last_compile.log` (rotated at about 1 MB); one
`build.log` per job.

## Architecture

Multi-module Gradle project, with Hilt for dependency injection and Jetpack Compose for the screens.

- `app/`: application class, main activity, navigation, `fleet/BuildNodeProvider` and
  `BuildNodeKeepAliveService` (the build node), `fleet/FleetReporter` (reports), `applog/` (crash and
  error log).
- `core/common/`: models, `ErrorLog`, `UriPathResolver`. `core/data/`: settings, stored with
  AndroidX DataStore. `core/ui/`: theme.
- `feature/compiler/`: Compile screen and `CompilationService`. `feature/components/`: Setup and
  Components screens. `feature/monitor/`, `feature/settings/`: those tabs.
- `network/`: `ChunkedDownloader`. Despite its name it downloads in one stream. It writes to a
  `.part` file, resumes, retries up to four times, and only puts the finished file in place after
  the size and checksum match.
- `toolchain/`: the build engine.
  - `termux/`: `TermuxIndex` (reads the package index, resolves dependencies), `DebExtractor`
    (unpacks a Termux package), `TermuxPackageInstaller` (downloads, checks, unpacks, links programs).
  - `install/ToolchainInstaller`: installs Java, AAPT2 (Android Asset Packaging Tool 2) and the
    Gradle wrapper. Java and the packaging tool are marked installed only after a real run succeeds.
  - `registry/`: `ToolchainRegistry` (what is needed, where it lives, versions offered),
    `AndroidPlatforms` (platform downloads with sizes and checksums).
  - `sdk/AndroidSdkProvisioner`: builds the Android SDK (Software Development Kit) folder Gradle is
    pointed at.
  - `pipeline/`: `BuildRequest` and `BuildSizing`, `ProjectExtractor`, `ProjectAnalyzer`,
    `CompilationPipeline`, `GradleCompiler`, `BuildDiagnostics`.
  - `jobs/BuildJobManager`: queue, job state, logs, artifacts.
  - `update/ComponentUpdateChecker`, `download/ComponentDownloadManager`, `compute/`.
- `native/`: source and build script of `libacexec.so`. `prebuilts/native-jniLibs/`: its four builds.
- `build-logic/convention/`: shared module settings.

### How a downloaded program is started

1. A Termux package is unpacked into `files/toolchain/jdk17/`, `jdk21/` or `aapt2-prefix/`. Links
   that point into Termux's own folder are redirected to the new place.
2. Each program `bin/x` is renamed `bin/x.real`, and `bin/x` becomes a symbolic link to
   `libacexec.so` in the app's native library folder.
3. When `bin/x` is run, the launcher adds `.real` to the path it was called by, puts the tool's
   `lib` folder at the front of `LD_LIBRARY_PATH`, and starts `x.real`: through `/system/bin/linker64`
   (or `linker` for 32-bit) on Android 10 and later, directly on Android 9.
4. An app update moves the native library folder, so the links are checked and repaired before every
   build.

### A build, step by step

1. **Job.** The Compile screen or the build node creates a job. Its files are in `files/jobs/<id>/`:
   `input.zip`, `build.log`, `artifacts/`, `job.json`. Jobs run one at a time and hold a wake lock (up
   to 3 hours). Finished jobs survive a restart of the app; a job that was queued or running is
   marked failed. The newest 8 finished jobs are kept.
2. **Unpack** into `files/work/<project key>/src/`, replacing the old sources. Build outputs live
   beside them in `files/work/<project key>/out/`, so a repeat build only redoes what changed. The 6
   most recently used work folders are kept, for at most 21 days.
3. **Read the project**: plain text matching on its build files finds the platforms, Java toolchains,
   Build-Tools version and Android Gradle Plugin version (`ProjectScan`).
4. **Prepare**: install missing tools, Java 17 or 21 toolchains the project asks for, and its Android
   platforms. Write `local.properties` in the unpacked copy. Google has no Build-Tools for
   phones, so the Build-Tools folders hold a link to the downloaded AAPT2 (Android Asset Packaging
   Tool 2) and placeholders for tools a normal build does not run.
5. **Run Gradle** with the project's own Gradle version. A version is chosen only when the project
   names none or the request overrides it. Memory, workers, build cache and tool paths go in the app's
   own Gradle home (`files/gradle_home/gradle.properties`), which wins over the project's settings,
   so the project's `gradle.properties` is not edited. An init script moves build folders into the
   work folder. The build cache is shared by all projects.
6. **Retry** when it can help, up to 4 runs in total: a missing Android platform is installed, Java
   that does not start is reinstalled once, a failed download is tried once more.
7. **Collect** the APK (Android Package) and AAB (Android App Bundle) files, signed ones first, and
   copy them to the job's `artifacts/` folder.

Cancelling stops the Gradle process, waits up to 8 seconds, then forces it, and ends leftover
processes of this app that run from the tool folder.

`CompilationService` does no work itself. It holds the app in the foreground while a job or a tool
install runs and shows the notification.

## Integrations & Interconnects

- **Termux package repository** (`packages.termux.dev`, with `packages-cf.termux.dev` as second
  source): Java and AAPT2 (Android Asset Packaging Tool 2), built for Android. The package index is
  kept for 6 hours. The Termux app is not needed or used.
- **Google** (`dl.google.com`): Android platforms.
- **Gradle** (`raw.githubusercontent.com/gradle/gradle`, `services.gradle.org`): the wrapper and
  Gradle distributions.
- **The project's own repositories**: a build fetches whatever plugins and dependencies the project
  names.
- **Other apps on the device, through the build node** (`com.androidcompiler.buildnode`):
  FleetGuardian, and apps signed with the same key as this one. See
  [docs/BUILD-NODE-CONTRACT.md](docs/BUILD-NODE-CONTRACT.md). The sending side is in FleetGuardian
  (0.5.72 and later, `docs/build-node/BUILD-NODE-SENDER.md` there); the dispatching side is in the
  fleet server (Jarvis) repository (`jarvis-server/docs/build-node/CONTRACT.md`, routes under
  `/api/v1/buildnode`, sender `jarvis-server/tools/fleet-build.py`).
- **FleetGuardian's health provider**: receives this app's crash and error reports (next section).
- **Android system**: package installer (through `FileProvider`), document pickers and document
  access, clipboard, foreground service, battery optimisation setting, `PerformanceHintManager`.

The app has no fleet-server client and no self-update code. Release builds for the owner's devices
are made and signed by separate tooling outside this repository. No cloud artificial intelligence
service is called; "Generate Claude Fix Prompt" only copies text.

## Crash and error reports (FleetReporter)

**FleetReporter 1.2** (2026-12-23): follows the Crash and error log switch (next section); off = nothing captured, queued or sent. Everything from 1.1 below still applies.

**FleetReporter 1.1** (1.1.12, versionCode 14, 2026-10-20): The freeze watchdog runs only while the app is on screen; on Android 11+ the freezes and native crashes it misses arrive from Android's exit records at the next start; reports go only to FleetGuardian signed with the fleet release key; UUIDs and MAC addresses are redacted; and each queued report is sent by exactly one process. Details: FleetGuardian `docs/fleet-reporter/README.md`.

`app/src/main/kotlin/com/androidcompiler/fleet/FleetReporter.kt`, installed in
`AndroidCompilerApplication.onCreate()` since 1.1.11 (versionCode 13), reports problems to
FleetGuardian on the same phone:

- **What:** crashes (uncaught exceptions), freezes (ANR: the main thread blocked for more than
  5 s), and errors and warnings the app logs on purpose (`FleetReporter.error` / `warn` /
  `report`).
- **Where:** FleetGuardian's health provider (`content://com.sexualmoose.fleetguardian.health`,
  method `report_issue`; the manifest's `<queries>` entry makes it visible on Android 11+). No
  network call is made. FleetGuardian forwards the reports to the Jarvis server's Reports, and a
  fatal one (a crash or a freeze) can start an automatic fix.
- **Redaction:** emails, tokens and secrets (`password=`-style values, cookie headers, long
  hex/base64 runs) are redacted in the title, message, stack and logcat tail before a report
  leaves the app.
- **Without FleetGuardian 0.3.0+** on the phone, reports wait in `filesDir/fleetreporter/queue/`
  (at most 50, oldest dropped) and are resent at the next start; nothing else changes.
- Spec: FleetGuardian's `docs/fleet-reporter/README.md` (dev hub contract section 6).

### Crash and error log
- **What:** AppLog 1.0 (`applog/`; canonical copy and full description in the FleetGuardian repo, `docs/app-log/`): crashes with their stack trace, handled errors, and the freezes, native crashes and resource kills Android recorded for earlier runs. Strict mode: exception messages that could carry file paths, credentials or build output are left out.
- **Where:** `no_backup/applog/log.txt` and `log.older.txt` in the app's private storage, at most 128 KB each. It never leaves the phone on its own.
- **Switch it on or off:** Settings > Crash and error log (also on the Setup screen, for phones where Setup cannot finish) > "Keep a crash and error log". On by default, takes effect at once, no app update needed. The same screen shows, copies, shares and clears the log.

## Configuration & Secrets

- **No secrets are needed or committed.** `.gitignore` excludes `local.properties`, `*.jks`,
  `*.keystore` and build outputs.
- `local.properties` (`sdk.dir`) or `ANDROID_HOME`: where the Android SDK (Software Development Kit) is
  when building the app itself.
- `ANDROID_NDK_HOME`: only for `native/build.sh`.
- App settings are kept in AndroidX DataStore, private to the app: theme, input and output folder,
  incremental file names, `remoteBuildsEnabled` (default on).
- Folder choices are stored with Android's lasting permission for that folder.
- **Signing of built projects:** debug builds are signed by Gradle with a debug key it keeps in the
  app's private `files/android-user-home/`, the same key every time on that device. Release builds
  are signed only when the project sets up signing itself; otherwise they come out unsigned. The app
  has no keystore of its own.
- **Signing of AndroidCompiler itself** is set up outside this repository. For the build node it
  matters which key that is: apps signed with the same key are trusted.
- `FleetReporter.RECEIVER_CERT_SHA256` lists the certificate fingerprints FleetGuardian may be signed
  with. They are public identifiers, not secrets.

## Testing

**Unit tests.** 22 tests in
`toolchain/src/test/kotlin/com/androidcompiler/toolchain/ToolchainLogicTest.kt`. They run on the
development computer, without a device or network:

```bash
sh gradlew :toolchain:testDebugUnitTest
```

| Class | Tests | Covers |
|---|---|---|
| `TermuxIndexTest` | 6 | Reading the package index, dependency resolution and exclusions, processor type names |
| `DebExtractorTest` | 2 | Package paths cannot leave the install folder; links into Termux are redirected |
| `BuildRequestTest` | 3 | Task names, project keys, refusal of anything Gradle would read as an option |
| `BuildSizingTest` | 4 | Memory and workers for large, small and 32-bit devices |
| `ProjectScanTest` | 4 | Finding versions in Kotlin, Groovy and version catalog build files |
| `AndroidPlatformsTest` | 3 | Every platform has a checksum; name lookup; Build-Tools versions |

The build node, job manager, tool installation and Gradle runs have no automated tests. There are no
instrumentation tests.

**On-device results:**

Measured on 2026-12-24 with a debuggable build of this source, on Android emulators (64-bit ARM
system images on an Apple Silicon Mac), one fresh emulator per Android version.
Each run installed the app, let it download its tools, then sent four builds through the build node
over adb (Android Debug Bridge) and compared every returned file's SHA-256 checksum with the one the
node reported. Times are whole builds as the sender sees them, upload and download included.

| Android | API level | Tool setup | First build | Repeat build | Gradle 9 project | Release build (R8) | App crashes |
|---|---|---|---|---|---|---|---|
| 9 | 28 | 31 s | 140 s | 13 s | 88 s | 55 s | 0 |
| 10 | 29 | 36 s | 142 s | 17 s | 99 s | 68 s | 0 |
| 11 | 30 | 18 s | 86 s | 14 s | 78 s | 69 s | 0 |
| 12 | 31 | 32 s | 131 s | 16 s | 102 s | 61 s | 0 |
| 12L | 32 | 37 s | 115 s | 21 s | 124 s | 81 s | 0 |
| 13 | 33 | 32 s | 126 s | 17 s | 124 s | 66 s | 0 |
| 14 | 34 | 66 s | 167 s | 21 s | 114 s | 61 s | 0 |
| 15 | 35 | 26 s | 105 s | 11 s | 80 s | 56 s | 0 |
| 16 | 36 | 32 s | 116 s | 11 s | 80 s | 50 s | 0 |
| 17 (preview) | 37.2 | 49 s | 136 s | 26 s | 96 s | 76 s | 0 |

- **First build / Repeat build:** a small Kotlin app (Android Gradle Plugin 8.7.3, Gradle 8.11.1,
  compileSdk 35), `assembleDebug`, sent twice under the same project key. The first run downloads
  Gradle, the Android platform and the project's libraries; the repeat run reuses them.
- **Gradle 9 project:** the same app on Android Gradle Plugin 9.4.1, Gradle 9.7.1, compileSdk 36.
- **Release build (R8):** `assembleRelease` of the first project, with code shrinking.
- **App crashes:** `FATAL EXCEPTION` lines in the device log for the whole run.

Every returned file matched its checksum on every version. Android 9 uses the direct start path for
the tools; Android 10 and later use the system linker path. Both are covered above.

Further checks, run on Android 14 and Android 15:

| Check | Result |
|---|---|
| Project with two product flavors: `assembleFreeDebug` | 1 package returned (the free one) |
| Same project: `assembleDebug` | 2 packages returned (free and paid) |
| Task that produces no package (`help`) | Reported as failed, with the reason |
| Project with `buildSrc` and an included build | Builds; each nested build gets its own output folder |
| Platform override to 36 on a compileSdk 35 project | Returned package reports compileSdk 36 |
| Platform override to 34 on the same project | Fails in Gradle (its libraries need 35): expected, the reason is in the build log |
| Build without a project key | Succeeds in a folder of its own |
| `start` sent twice for one job | One accepted, one refused |
| Cancel at once, and cancel 6 seconds in | Cancelled both times, no tool programs left running |
| Build straight after a cancel | Succeeds |
| Install over the published 1.1.14 (Android 14) | Installs, opens, builds; no crash |

Earlier in the same work, on Android 16: bad input (not a ZIP, no Gradle project, bad task name) is
refused with a reason; a second job waits in the queue; cancelling a waiting job leaves the running
one alone; a build sent while the app was closed and without the battery exemption still finished.

**Not tested:** any real phone or tablet (emulators only); 32-bit processors (see Known Issues);
x86 processors; a FleetGuardian caller signed with the fleet key (the test caller was the adb
shell, which only a debuggable build accepts); saving to a picked folder, the notification prompt and
the refusal to update tools during a build (these were compiled and reviewed, not driven by hand).

**By hand.** On a debuggable build, `tools/buildnode.py` sends a project over adb (Android Debug
Bridge), waits and fetches the result:

```bash
python3 tools/buildnode.py <device> build project.zip my-project assembleDebug
```

The single commands behind it are in [docs/BUILD-NODE-CONTRACT.md](docs/BUILD-NODE-CONTRACT.md).
Watch a build with `adb logcat -s ACBuild`.

## Known Issues / TODO

- **The sender is built but not in service yet.** FleetGuardian 0.5.72 sends a project to this app
  and brings the result back, and the fleet server (Jarvis) has the routes that hand builds to a
  device. On 2026-12-24 the server routes were on its default branch but not deployed, so until that
  deploy the build node can be driven only from this app or over adb (Android Debug Bridge) on a
  debuggable build, with `tools/buildnode.py`. The pair was tested on an emulator with debug-signed
  builds; fleet-signed builds on a real phone were not.
- **32-bit is not proven on a device.** The `armeabi-v7a` launcher is built and packaged but
  could not be run on the development Mac, whose emulators run `arm64-v8a` only. 32-bit support is
  verified by build and static checks only.
- **Builds while the app is closed.** Android can pause or refuse a build that arrives then, unless
  battery optimisation is turned off for the app (Settings ▸ Build node ▸ Allow).
- **Android 12 and later may end child processes of background apps** ("phantom process" limits),
  which can kill a build.
- **The platform override needs Android Gradle Plugin 7 or later.** Choosing a platform under "Build
  versions" (or sending `compileSdk` to the build node) replaces the project's `compileSdk` through the
  plugin's `finalizeDsl` hook; older plugin versions have no such hook and keep their own value.
- **Build-node jobs without a `projectKey` start cold.** Each gets a work folder of its own
  (`files/work/job-<id>`), so nothing is reused except the shared Gradle build cache. Callers should
  send a key for a project that will be built again.
- **A build that produces no package is reported as failed.** Tasks such as `test` or `lint` run, but
  the job ends `FAILED` with "these tasks produce no APK or app bundle"; read the log for their result.
- **Tools cannot be updated while a build runs.** Settings refuses with a message; try again after.
- **Placeholder Build-Tools.** `aidl`, `zipalign`, `apksigner`, `dexdump` and others are stand-ins that
  fail when run. Projects that need them, such as those with `.aidl` files, cannot be built. There is
  also no NDK (Native Development Kit) on the device, so projects with C or C++ code cannot be built.
- **Java 17 and 21 only.** A project asking for another toolchain gets a warning and may fail.
- **Projects are read by text matching.** A platform or toolchain set in an unusual way can be
  missed. A missing platform is then installed after the first failed run.
- **Tool versions are whatever Termux has that day.** A bad upstream release would reach new
  installs. The run check after installing catches a tool that does not start, not one that
  misbehaves.
- Incremental file names are `name-2.apk` when saved through document access and `name_v2.apk` when
  saved through a plain path.
- Unused code: `MultiNetworkManager`, `GpuHasher` (so the Monitor tab's graphics status never
  changes), `executeProcess`, `ComponentStatus.UpdateAvailable` (so the Update button on the
  Components screen never appears; updates are in Settings), the stored core-type and network-type
  settings.
- `gradlew` is committed without the executable bit. Use `sh gradlew`.

## Third-party & Licensing

- **Project license:** PolyForm Strict License 1.0.0, in [LICENSE.md](LICENSE.md).
- **Shipped in the APK (Android Package):** `libacexec.so` is this project's own code. The libraries
  in Dependencies are under the Apache License 2.0, except `xz` (Zero-Clause Berkeley Software
  Distribution license). No copyleft component is shipped since 1.2.0. Versions up to 1.1.14 did contain
  OpenJDK launchers, and those files are still in the repository's git history.
- **Copyleft, downloaded and not redistributed:** OpenJDK 17 and 21 (Open Java Development Kit) from
  Termux are under the GNU General Public License version 2 with the Classpath Exception. The device
  fetches them from Termux and runs them as separate programs. Bundling them again would bring back
  the duty to supply the license text and source.
- **Also downloaded at run time:** AAPT2 (Android Asset Packaging Tool 2), the Gradle wrapper and
  Gradle (Apache License 2.0), Termux libraries (various licenses, not verified here), Android
  platforms (Android Software Development Kit License). The full list is in [NOTICE](NOTICE).
- **Android Software Development Kit License:** the app writes the license-acceptance files into its
  own SDK (Software Development Kit) folder, because Gradle requires them. It does not show the
  license text to the user, who is the one accepting it. Decide on this before wider distribution.
- **Trademarks:** the app name and package name lead with "Android", a trademark of Google LLC, whose
  brand rules limit that in app names. "Claude" is a trademark of Anthropic. Termux, Gradle, Kotlin
  and OpenJDK are named only to describe where things come from.
- **Own assets:** the launcher icon and `splash.png` are generated art made for this project.

## Security notes

- **A build is code execution.** A project's Gradle scripts and plugins run as programs inside the
  app's sandbox, with its permissions and with network access. They can read and change everything
  the app stores: other projects' sources and outputs, jobs, the debug signing key, the installed
  tools and the shared build cache. They cannot read other apps' private data. Projects are not isolated
  from each other. Build only projects you trust, and treat anyone who may use the build node as able
  to run code in this app.
- **Who may use the build node.** The provider is exported, and every call and file open checks the
  caller in code: this app itself, apps signed with the same certificate, and FleetGuardian by
  package name plus signing certificate (`FleetReporter.RECEIVER_CERT_SHA256`). The adb (Android
  Debug Bridge) shell and root are accepted only on a debuggable build. **The build the fleet store
  publishes is a debuggable one** (the fleet builds `assembleDebug` and signs it with the fleet key),
  so on fleet devices anyone with adb access to the device can send builds; adb access to a
  debuggable app already allows reading its data. Everyone else gets a `SecurityException`. The keep-alive service is guarded by the signature permission
  `com.androidcompiler.permission.BUILD_NODE`.
- **Off switch.** Settings ▸ Build node. Off refuses new jobs; existing ones can still be read,
  cancelled and deleted. It is on by default.
- **Input limits.** The project ZIP may be 512 MB, checked when the job starts, not while it is being
  written. Opening it for writing needs 1 GB of free storage. Unpacking stops at 200,000 entries or
  4 GB, and refuses entries that point outside the project folder.
- **Names from callers.** Job identifiers must be 8 to 32 letters and digits. Artifact names may not
  contain a path. Project keys may not contain `/` or be `.` or `..`. Gradle versions must be plain
  numbers.
- **Task names** must be plain Gradle task paths: letters, digits, `_`, `-` and `:`, at most 8 tasks of
  120 characters. Anything starting with `-` is refused, because Gradle would read it as an option
  such as `--init-script`. The command is passed as separate arguments, never as shell text. This
  keeps a caller from adding options; it does not limit what the project's own scripts do.
- **Downloaded tools.** Tools are fetched at run time over HTTPS (Hypertext Transfer Protocol Secure).
  - Termux packages are checked against the size and SHA-256 (Secure Hash Algorithm, 256-bit) in the
    Termux package index before unpacking. The index comes from the same servers, and its signature
    is not checked, so this catches damaged files, not a compromised repository. A package whose
    index entry has no checksum is refused. Every package of a tool is downloaded and checked before
    the installed copy is replaced, so a failed update leaves the working tools in place.
  - Android platforms are checked against sizes and SHA-1 (Secure Hash Algorithm 1) values built into
    the app.
  - The Gradle wrapper is checked against a SHA-256 (Secure Hash Algorithm, 256-bit) built into the
    app, the value Gradle publishes; a stored copy that does not match is downloaded again. A project
    that brings its own wrapper runs that one.
  - Gradle distributions are checked only if the project's wrapper settings name a checksum.
- **Exported parts:** the launcher activity, the build-node provider and the keep-alive service.
  `FileProvider` is not exported and is limited to `toolchain/`, `compiled/` and `output/`.
- **Backup:** `android:allowBackup` is `false`.
- **Crash reports:** FleetReporter sends reports (title, message, stack, signature, version and this
  process's own log tail, redacted first) only to FleetGuardian on the same phone. No files or device
  identifiers are sent.
- **Secrets:** none in the repository. Release signing keys are kept outside it.
