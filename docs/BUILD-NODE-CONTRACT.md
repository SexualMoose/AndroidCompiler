# Build node contract

How another app on the same device sends AndroidCompiler a Gradle project, has it built, and
collects the result. This describes interface version **1** (`apiVersion` in the `status` reply), as
implemented in AndroidCompiler 1.2.0.

Source of truth, in this repository:

- `app/src/main/kotlin/com/androidcompiler/fleet/BuildNodeProvider.kt` (the interface)
- `toolchain/src/main/kotlin/com/androidcompiler/toolchain/jobs/BuildJobManager.kt` (jobs, `toJson`)
- `toolchain/src/main/kotlin/com/androidcompiler/toolchain/pipeline/BuildRequest.kt` (what a build
  may ask for)

## Overview

| Item | Value |
|---|---|
| Content provider authority | `com.androidcompiler.buildnode` |
| Base address | `content://com.androidcompiler.buildnode` |
| Commands | `ContentResolver.call(uri, method, arg, extras)` |
| Files | `ContentResolver.openFileDescriptor(uri, mode)` or the stream equivalents |
| Keep-alive service | `com.androidcompiler.fleet.BuildNodeKeepAliveService` |
| Permission for that service | `com.androidcompiler.permission.BUILD_NODE` (signature level) |

`query`, `insert`, `update` and `delete` on the provider do nothing. Jobs are removed with the
`delete` **method** of `call`.

## Who may call

Every `call` and every file open checks the caller in code (`callerAllowed`). A caller is accepted
when any of these is true:

1. It is AndroidCompiler itself (same user identifier).
2. It is signed with the same certificate as the installed AndroidCompiler.
3. It is FleetGuardian: package name `com.sexualmoose.fleetguardian`, and every certificate it is
   signed with is in `FleetReporter.RECEIVER_CERT_SHA256`.
4. AndroidCompiler is a debuggable build **and** the caller is the adb (Android Debug Bridge) shell
   or root. A release build refuses both.

Anyone else gets a `SecurityException` ("Caller is not a fleet app"), not an error reply.

On Android 11 and later the caller must also declare that it wants to see the provider, in its own
manifest:

```xml
<uses-permission android:name="com.androidcompiler.permission.BUILD_NODE" />
<queries>
    <provider android:authorities="com.androidcompiler.buildnode" />
</queries>
```

The `<uses-permission>` line is needed only for the keep-alive service.

## The Settings switch

Settings ▸ Build node ▸ "Accept builds from FleetGuardian" (`remoteBuildsEnabled`, on by default).
When it is off:

- `prepare`, `create` and `start` answer with an error, and opening `input` for writing throws a
  `SecurityException`. The text of both is "Remote builds are switched off in Android Compiler's
  settings".
- `status` still answers, with `enabled` set to `false`.
- `poll`, `list`, `cancel` and `delete`, and reading logs and artifacts, still work for jobs that
  already exist. A build that is already queued or running is not stopped.

## Replies

Every `call` that passes the caller check returns a `Bundle`:

| Key | Type | Meaning |
|---|---|---|
| `ok` | boolean | Whether the call was accepted |
| `json` | string | The result as JSON (JavaScript Object Notation) text. On failure: `{"error": "…"}` |
| `error` | string | Only on failure: the reason, as readable text |

`ok` describes the call, not the build. A build that fails to compile is reported by `poll` with
`ok` = `true` and `state` = `FAILED`.

## Methods

`arg` is the job identifier for `start`, `poll`, `cancel` and `delete`. The other methods ignore it.

| Method | `arg` | Extras | `json` on success |
|---|---|---|---|
| `status` | none | none | Device and tool state, see below |
| `prepare` | none | none | `{"started": true or false}` |
| `create` | none | The build request, see below | A job object |
| `start` | job | `logTail` (optional) | A job object with `logSize` |
| `poll` | job | `logTail` (optional) | A job object with `logSize` |
| `cancel` | job | none | `{"cancelled": true or false}` |
| `delete` | job | none | `{"deleted": true or false}` |
| `list` | none | none | `{"jobs": [job objects, newest first]}` |

### `prepare`

Starts installing the build tools (Java 17, the resource packager and the Gradle wrapper) in the
background. `started` is `false` when they are already installed or an install is already running.
Follow it with `status`: `preparing`, `prepareError`, `toolchainReady`. Calling `prepare` is optional,
because a build installs missing tools itself. It does not install Java 21 or Android platforms;
those are downloaded by the first build that needs them.

### `create`

Creates a job in state `CREATED` and returns it. Nothing runs until `start`.

| Extra | Type | Default | Rules |
|---|---|---|---|
| `tasks` | string array, or one string separated by spaces or commas | `assembleDebug` | 1 to 8 tasks, each at most 120 characters. Plain Gradle task paths only, such as `assembleDebug` or `:app:assembleRelease`. Anything starting with `-` is refused. A string array or a string list both work |
| `projectKey` | string | none | 1 to 64 characters: letters, digits, `.`, `_`, `-`, starting with a letter or digit. Builds with the same key share build outputs, so a repeat build only redoes what changed |
| `label` | string | `projectKey`, else "Remote build" | Shown in the notification. Cut to 80 characters |
| `gradleVersion` | string | the project's own | `major.minor` or `major.minor.patch`. Replaces the project's Gradle version for this build |
| `jdk` | integer or string | `17` | `17` or `21`: the Java version that runs Gradle |
| `includeUnsigned` | boolean or "true" | `false` | Also return unsigned packages when signed ones were built. When nothing signed was built, the unsigned ones are returned either way |
| `stacktrace` | boolean or "true" | `false` | Passes `--stacktrace` to Gradle |
| `compileSdk` | integer or string | the project's own | Replaces the project's `compileSdk` for this build. Must be a platform listed in `platformsAvailable` with a whole number (28 to 37). Needs Android Gradle Plugin 7 or later in the project |

Always send a `projectKey` for a project that will be built again. Without one, the job gets a work
folder of its own and starts cold (only the shared Gradle build cache is reused).

A job whose tasks produce no APK (Android Package) or app bundle, such as `test` or `lint`, ends
`FAILED` with a message saying so, even when Gradle reported success. Its log holds the task output.
The artifacts of a successful job are the files this run wrote plus the files of the variants asked
for that Gradle found up to date; packages left by earlier builds of other variants are not returned.

There is no extra for the Android platform. The platforms are read from the project's build files.

### `start`

Queues a job whose project ZIP has been written. Fails when the job is not in state `CREATED`, when
no ZIP was uploaded (or it is smaller than 22 bytes), or when it is larger than the input limit.

### `poll`

Returns the current job. With the extra `logTail` set to a number of bytes (capped at 65536), the
reply also has a `logTail` string: the end of the log. The cut is by bytes, so the first character
or line can be incomplete.

### `cancel`

Stops a queued or running job, or closes one that was never started. `cancelled` is `false` when the
job had already finished. For a queued or running job the reply only means that stopping has begun:
poll until `state` is `CANCELLED`. Stopping also ends the helper programs the build started.

### `delete`

Removes a job with its log and artifacts. Works for finished jobs and for jobs that were never
started. `deleted` is `false` for a queued or running job; cancel it first.

## The `status` reply

| Field | Type | Meaning |
|---|---|---|
| `apiVersion` | integer | Version of this interface, now `1` |
| `package`, `versionName`, `versionCode` | string, string, integer | The installed AndroidCompiler |
| `enabled` | boolean | The Settings switch |
| `androidSdk` | integer | The device's Android version number (API (Application Programming Interface) level) |
| `device` | string | Manufacturer and model |
| `abi`, `is64Bit` | string, boolean | The processor type the app runs as |
| `supported`, `unsupportedReason` | boolean, string or null | Whether this device can build at all, and why not |
| `toolchainReady` | boolean | Java 17, the resource packager and the Gradle wrapper are installed |
| `preparing` | number or null | 0 to 1 while a `prepare` runs |
| `prepareError` | string or null | Why the last `prepare` failed |
| `busy` | boolean | A build is running or queued, or a `prepare` is running |
| `activeJob` | string or null | Identifier of the running job |
| `queued` | integer | Number of queued jobs |
| `ramMb`, `cores` | integer | Device memory in megabytes, and processors |
| `heapMb`, `workers` | integer | Memory and parallel workers a build gets on this device |
| `freeBytes` | integer | Free storage |
| `backgroundReady` | boolean | Battery optimisation is off for the app, so a build may start while it is closed |
| `jdks` | integer array | Installed Java versions, out of 17 and 21 |
| `platformsInstalled`, `platformsAvailable` | string arrays | Android platforms on the device, and those it can download (`28` to `36`, `36.1`, `37.0`) |
| `maxInputBytes` | integer | The input limit, 536870912 (512 MB) |

## The job object

| Field | Type | Meaning |
|---|---|---|
| `id` | string | Job identifier, 16 letters and digits |
| `label` | string | As given to `create` |
| `source` | string | `remote` for this interface, `app` for builds started on the Compile screen |
| `tasks`, `projectKey`, `includeUnsigned`, `stacktrace`, `jdk`, `gradleVersion` | as in `create` | The request. `projectKey` and `gradleVersion` can be null |
| `publishToUserOutput` | boolean | Always `false` for remote jobs |
| `compileSdk` | integer or null | The `compileSdk` extra, when sent |
| `state` | string | See Job states |
| `step` | string | Readable name of the current step, for example `Gradle build`. Empty before the first step |
| `progress` | number | 0 to 1. An estimate |
| `message` | string | Readable summary. For a failed job, the first error |
| `createdAt`, `startedAt`, `finishedAt` | integer | Milliseconds since 1970; 0 when it has not happened |
| `errors` | array | At most 100 of `{step, severity, message, file, line, column}`. `severity` is `ERROR`, `WARNING` or `INFO`; `file`, `line` and `column` can be null |
| `artifacts` | array | `{name, size, sha256}` for each file, best match first. Filled in when the build succeeds |
| `logSize` | integer | Bytes of log so far. Only from `start` and `poll` |
| `logTail` | string | Only from `start` and `poll`, when asked for |

Jobs from the Compile screen also appear in `list`, and can be polled, cancelled and deleted here.

## Job states

```
CREATED ──start──▶ QUEUED ──▶ RUNNING ──▶ SUCCEEDED
   │                  │           ├─────▶ FAILED
   └──────cancel──────┴───────────┴─────▶ CANCELLED
```

`SUCCEEDED`, `FAILED` and `CANCELLED` are final. One job runs at a time; the others wait as
`QUEUED`.

After the app's process ends and starts again, finished jobs are still there. A job that was queued
or running becomes `FAILED` with the message "Interrupted: the app was stopped while this build was
running". A job that was only `CREATED` is deleted, so a later call for it answers "No such job".

## Files

| Path below the base address | Mode | Content |
|---|---|---|
| `jobs/<id>/input` | write (`w`) | The project ZIP. Only while the job is `CREATED`. Writing again replaces it |
| `jobs/<id>/log` | read (`r`) | The build log, plain text. Exists once the job is running |
| `jobs/<id>/artifact/<name>` | read (`r`) | A built file: an APK (Android Package) or AAB (Android App Bundle). Use `name` from `artifacts` |

The ZIP must hold a Gradle project with its settings and build files at the top level, or inside one
single top-level folder. Close the output stream before calling `start`.

Failures are thrown as exceptions: `FileNotFoundException` (unknown path, no such job, no such
artifact, file not there yet), `SecurityException` (caller not allowed, wrong mode, switched off),
`IllegalStateException` (the job has already started, or not enough free storage).

Compare each artifact's size and `sha256` with the job object after copying it.

## Limits

| Limit | Value |
|---|---|
| Project ZIP | 512 MB, checked by `start` |
| Unpacked project | 4 GB and 200,000 entries; more fails the build |
| Free storage needed to open `input` | 1 GB (1024 × 1024 × 1024 bytes) |
| Tasks in a request | 8, each at most 120 characters |
| `logTail` | 65,536 bytes |
| Errors in a job object | 100 |
| Finished jobs kept | The newest 8, from the app and from remote callers together. Older ones are removed, with their files, when a new job is created |
| Jobs never started | Removed after 1 hour, when a new job is created |

There is no limit on the number of queued jobs and no time limit on a build. The app holds the
processor awake for at most 3 hours per build. The uploaded ZIP is deleted when the job ends.

## Keeping the app alive

Bind to the keep-alive service from `create` until the artifacts have been read. Being bound by a
running app keeps AndroidCompiler's process from being paused; the service does nothing else and
its binder has no methods.

```kotlin
val intent = Intent().setClassName(
    "com.androidcompiler", "com.androidcompiler.fleet.BuildNodeKeepAliveService"
)
context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
```

Android grants `com.androidcompiler.permission.BUILD_NODE` only to apps signed with the same key as
the installed AndroidCompiler. This is stricter than the provider's own check: FleetGuardian signed
with the fleet key can always use the provider, but can bind the service only when AndroidCompiler
is signed with that same key.

AndroidCompiler also tries to show a progress notification with a Cancel button through its own
foreground service. Android refuses that from the background unless battery optimisation is off for
the app (`backgroundReady`). The build is then still attempted, but Android can pause or stop it.
The notification's Cancel button cancels the job that is running, a remote one included; jobs waiting
behind it are left alone.

## Error replies

`ok` is `false` and `error` is one of these. The text is for people and may change; do not build
logic on it.

| From | `error` |
|---|---|
| any method with a job | `No such job` (unknown, malformed or already removed identifier) |
| `prepare`, `create`, `start` | `Remote builds are switched off in Android Compiler's settings` |
| `create` | `No Gradle task given`, `Too many Gradle tasks (…)`, `Not a valid Gradle task name: …`, `Not a valid project key`, `Java … is not available (choose [17, 21])`, `Not a Gradle version: …` |
| `create` | `This device's processor type (…) is not supported.`, `This build of the app has no launcher for ….` |
| `start` | `Job is already …`, `The project ZIP has not been uploaded for this job`, `The project ZIP is larger than 512 MB` |
| any | `Unknown method: …`, or the name and message of an unexpected exception |

## Worked sequence

1. `status`. Stop if `supported` or `enabled` is `false`. Look at `freeBytes`, `busy` and
   `backgroundReady`.
2. Bind the keep-alive service.
3. If `toolchainReady` is `false`, call `prepare` and repeat `status` until `preparing` is null.
   Then check `prepareError`.
4. `create` with `projectKey`, `label` and `tasks`. Keep the `id`.
5. Open `jobs/<id>/input` for writing, copy the ZIP, close it.
6. `start` with the `id`.
7. `poll` every few seconds, with `logTail` if you show the log, until `state` is final.
8. On `SUCCEEDED`, read each `jobs/<id>/artifact/<name>` and compare its checksum. On `FAILED`, read
   `errors` and `jobs/<id>/log`.
9. `delete` the job and unbind the service.

```kotlin
val base = Uri.parse("content://com.androidcompiler.buildnode")
fun call(method: String, arg: String? = null, extras: Bundle? = null): JSONObject {
    val reply = resolver.call(base, method, arg, extras) ?: error("No reply")
    check(reply.getBoolean("ok")) { reply.getString("error").orEmpty() }
    return JSONObject(reply.getString("json")!!)
}

val id = call("create", extras = Bundle().apply {
    putString("projectKey", "my-app")
    putStringArray("tasks", arrayOf(":app:assembleDebug"))
}).getString("id")
resolver.openOutputStream(Uri.withAppendedPath(base, "jobs/$id/input"), "w")!!.use { out ->
    projectZip.inputStream().use { it.copyTo(out) }
}
call("start", id)
```

Run this off the main thread.

## Driving it over adb (Android Debug Bridge)

Only on a debuggable build of AndroidCompiler; a release build refuses the shell. Replace `<id>` with
the identifier that `create` returned.

`tools/buildnode.py` wraps these steps: `python3 tools/buildnode.py <device> build project.zip <key>
assembleDebug` uploads, starts, waits, checks each returned file against its SHA-256 and saves the packages and the log
to `buildnode-out/<device>/<key>/`.

```bash
URI=content://com.androidcompiler.buildnode

adb shell content call --uri $URI --method status
adb shell content call --uri $URI --method prepare
adb shell content call --uri $URI --method create \
    --extra projectKey:s:my-app --extra tasks:s:assembleDebug
adb shell content write --uri $URI/jobs/<id>/input < project.zip
adb shell content call --uri $URI --method start --arg <id>
adb shell content call --uri $URI --method poll --arg <id> --extra logTail:i:4000
adb shell content read --uri $URI/jobs/<id>/log
adb shell content read --uri $URI/jobs/<id>/artifact/app-debug.apk > out.apk
adb shell content call --uri $URI --method delete --arg <id>
```

## The sending side

The FleetGuardian side (sending a project and bringing the result back) is in FleetGuardian 0.5.72
and later: `docs/build-node/BUILD-NODE-SENDER.md` in that repository. The fleet server (Jarvis) side
(handing builds to a device) is in its repository: `jarvis-server/docs/build-node/CONTRACT.md`, the
routes under `/api/v1/buildnode` and the command-line sender `jarvis-server/tools/fleet-build.py`.
Both were written on 2026-12-24; the server routes work once they are deployed. Without them the
build node can be driven from this app itself or over adb (Android Debug Bridge) on a debuggable
build.
