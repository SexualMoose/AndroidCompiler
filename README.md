# AndroidCompiler

An Android app that builds Gradle-based Android projects on the phone or tablet itself: pick a
project ZIP, get an installable APK (Android Package). No computer, no root, no Termux app. It can
also act as a build node that builds projects for another app on the same device.

**Version 1.2.1 (versionCode 17).** Android 9 or later. The app contains only a small program
launcher. Java, AAPT2 (Android Asset Packaging Tool 2) and the Gradle wrapper are downloaded at first
use (about 100 MB), and Android platforms 28 to 37 when a project needs them.

Full documentation, including known issues: [PROJECT-DOCUMENTATION.md](PROJECT-DOCUMENTATION.md).

## Quickstart

To build the app you need JDK (Java Development Kit) 17 and Android platform 35.

```bash
gh repo clone SexualMoose/AndroidCompiler && cd AndroidCompiler
echo "sdk.dir=/path/to/Android/sdk" > local.properties   # ignored by git
sh gradlew assembleDebug                  # app/build/outputs/apk/debug/app-debug.apk
sh gradlew installDebug                   # install on a connected device or emulator
sh gradlew :toolchain:testDebugUnitTest   # unit tests
```

On the device: **Download All Components** on first start, then **Compiler ▸ Select ZIP ▸ Compile ▸
Install APK**. The ZIP must hold a Gradle project; anything else is refused.

A build runs the project's own scripts inside the app, with network access. Build only projects you
trust.

## Build node

Another app can send a project ZIP through the content provider `com.androidcompiler.buildnode`,
follow the build and read back the result. Only apps signed with the same key as this one, and
FleetGuardian signed with the fleet key, are accepted. Turn it off in Settings ▸ Build node ▸ "Accept
builds from FleetGuardian".

Interface: [docs/BUILD-NODE-CONTRACT.md](docs/BUILD-NODE-CONTRACT.md). The sending side is in FleetGuardian
(0.5.72 and later) and the fleet server; the server routes were written on 2026-12-24 and work only
once they are deployed there.

## Crash and error reports

The app keeps a crash and error log on the phone and sends redacted reports only to FleetGuardian on
the same phone. One switch controls both: Settings ▸ Crash and error log. Details are in
[PROJECT-DOCUMENTATION.md](PROJECT-DOCUMENTATION.md).

## License

[PolyForm Strict License 1.0.0](LICENSE.md). Third-party components, including the tools the app
downloads (OpenJDK (Open Java Development Kit) is under the GNU General Public License version 2 with
the Classpath Exception), are listed in [NOTICE](NOTICE).
