# Eardrum

Continuous background audio recorder for Android.

Fork of [`rjwc1/eardrum`](https://github.com/rjwc1/eardrum) (itself a fork of
[`miguelrochefort/eardrum`](https://github.com/miguelrochefort/eardrum)), rebuilt
for Android 14–16 and hardened against OEM battery managers. This fork keeps the
Compose settings UI, the multiple audio formats and the optional server upload,
and fixes the parts that stopped working on modern Android.

## What changed in this fork

### 1. Foreground service type (Android 14+ hard requirement)

Android 14 (API 34) requires every foreground service to declare a type, and a
microphone service additionally needs the `FOREGROUND_SERVICE_MICROPHONE`
permission. Upstream declared neither, so `startForeground()` threw
`MissingForegroundServiceTypeException` / `SecurityException` and recording died
on any current device. This fork declares
`android:foregroundServiceType="microphone"`, adds the permission, and promotes
the service with `ServiceCompat.startForeground(..., FOREGROUND_SERVICE_TYPE_MICROPHONE)`.

### 2. No microphone service from `BOOT_COMPLETED`

`RECORD_AUDIO` is a *while-in-use* permission. On Android 14+ an app cannot
create a `microphone` foreground service from the background — including from a
`BOOT_COMPLETED` receiver (§ *Restrictions on starting foreground services that
need while-in-use permissions*) — and Android 15 extends the boot ban to more
service types. Upstream's alarm-based restart ran straight into this.

This fork:

* starts the service from `MainActivity.onStart()` only, i.e. with a visible
  activity, which is the one path the platform always allows;
* lets `BootReceiver` set a `resume_pending` flag and post a notification instead
  of starting the service — the service then resumes on the next app launch;
* returns `START_STICKY` so a low-memory kill is followed by a restart with a
  null intent, which re-reads settings and resumes.

### 3. Continuous coverage without gaps

`MediaRecorder` cannot write one endless file. Upstream stopped at
`recording_length` and waited a whole `recording_interval` before starting again
(up to 10 minutes of silence per hour). This fork rotates segments back-to-back:
the next segment starts immediately, `SEGMENT_OVERLAP_MS` before the previous one
ends, and only the segment length remains a setting (1 minute to 2 hours).

### 3b. Automatic cleanup

Recordings are deleted once they are older than the retention window (default
**7 days**, selectable in Settings: 1, 3, 7, 14, 30, 90 days). Cleanup runs after
every finished segment and once whenever the service (re)starts, so shortening
the window applies immediately instead of waiting for the next segment. There is
no hidden file-count limit: cleanup is driven entirely by the setting you can see.

### 4. Reliability against OEM battery managers (dontkillmyapp.com)

Manufacturers such as Xiaomi, Huawei, OnePlus and Vivo kill background services
regardless of the Android rules (see <https://dontkillmyapp.com/> — Huawei,
Xiaomi and OnePlus top the list). No app can override that from code; the only
supported remedies are a battery-optimization exemption and the vendor's own
autostart screen. This fork adds:

* a "Background reliability" row on the settings screen that shows the detected
  manufacturer and whether the app is exempt from battery optimization;
* one tap to open the system exemption dialog
  (`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`), then the vendor's autostart
  screen when the device exposes one, falling back to the device's page on
  dontkillmyapp.com;
* a `PARTIAL_WAKE_LOCK` held only while recording, so the CPU does not sleep
  mid-segment. The `WAKE_LOCK` permission is declared — without it the request
  throws `SecurityException` and the lock is silently never held.

### 5. Crash and data-safety fixes

* `onBind` returned `TODO()` → `NullPointerException`; now returns `null`.
* `getStatus()` used `!!` on nullable GPS/battery values in the background
  service — a `NullPointerException` was one missing fix away. It is now
  null-safe, and the `getAllNetworkInfo()`-era provider checks are gone.
* Uploads no longer delete the recording on failure: the local file is removed
  only after a successful response, so a dead endpoint no longer destroys data.
* Disk usage is bounded by the retention window; `WRITE_EXTERNAL_STORAGE` and the
  app-private directory make it unnecessary.
* Fixed file naming: the timestamp used to be written as `.3gpp` regardless of
  format, so Opus recordings were unplayable.
* The stop path no longer crashes when `MediaRecorder.stop()` throws on a
  zero-length segment.

### 6. Build

`compileSdk`/`targetSdk` 35, minSdk 23, AGP 8.7.3, Kotlin 2.0.21 (Compose
compiler plugin), Java 17. Upstream's `targetSdk 29` was the reason all of the
above went unnoticed.

### 7. Upload to Telegram, opt-in

The inherited default endpoint was a dead university host, so uploads reported
nothing while silently failing. Upload is now Telegram (Bot API `sendDocument`),
off until a bot token and chat id are set; with them empty, recordings stay on
the device.

* Recordings are sent verbatim, as documents, so no container is transcoded or
  rejected for being unsupported.
* A recording larger than the upload ceiling is split at Ogg page boundaries —
  a byte copy, so nothing is re-encoded and no audio is lost. The cut is moved
  to the nearest silence, so a word is not torn in half.
* The ceiling is not hardcoded. If Telegram refuses a file as too large the app
  halves its working limit, splits further and retries, so it converges on
  whatever the server actually allows — including the 2000 MB of a self-hosted
  `telegram-bot-api` (set the API base URL in Settings).
* Uploading never deletes the recording: only temporary parts go, so Retry
  always has something to send and retention decides when audio is deleted.

## Behaviour

* Audio is written to `/storage/emulated/0/Android/data/com.miguelrochefort.eardrum/`
  as `<local ISO-8601 timestamp with offset>.<ext>` (`ogg` for Opus, `mp4`,
  `3gpp`). The timestamp uses the device's own timezone and carries its offset,
  e.g. `2026-12-07T12:42:17+06:00.ogg` — matching the phone's clock, not UTC.
* Segments are continuous while recording is enabled, including across screen-off.
* Recording stops only when you turn it off in the app (or when a manufacturer's
  battery manager kills the process — see §4).
* Recordings older than the retention setting are deleted automatically (default
  7 days), both when a segment ends and when the app opens.

## Limitations (what no app can fix)

* Android forbids starting the microphone service from boot or from the
  background. After a reboot, open the app once; a notification reminds you.
* Aggressive OEM task killers can still stop the process. Use the battery row on
  the settings screen; the vendor guide at <https://dontkillmyapp.com/> is the
  final word per device.
* Root/`specialUse`-style escapes are not implemented — Play policy disallows the
  microphone type for non-microphone use cases anyway.

## Settings

1. Enable recording — start/stop the recorder.
2. Segment length — 1 min to 2 hours per audio file.
3. Media format — `opus` (default, smallest), `mp4`, `3gpp`. Only `opus` can be
   split, so use it if recordings must exceed the upload ceiling.
4. Delete recordings after — 1 to 90 days.
5. Telegram bot token / chat id — empty disables upload.
6. Telegram API base URL — default `https://api.telegram.org`; point it at a
   self-hosted server to raise the 50 MB ceiling to 2000 MB.
7. Background reliability — battery-optimization exemption and vendor autostart.
8. Upload jobs — per-recording state, with Retry and Dismiss.

Changes apply immediately: the service re-reads settings on every start, so
retention takes effect at once and a new segment length on the next segment. No
restart is needed.

## Build

```bash
./gradlew :app:assembleDebug          # APK in app/build/outputs/apk/debug/
./gradlew :app:testDebugUnitTest      # unit tests
./gradlew :app:installDebug           # to a connected device
```

`local.properties` must point at an SDK with platform 35 installed
(`sdk.dir=...`).

## Repository layout

* `Constants.kt` — preferences keys, actions, retention and segment tuning.
* `UI.kt` — Compose settings screen.
* `MainActivity.kt` — permissions and the allowed service start path.
* `AudioRecorderService.kt` — segment recording, foreground service, retention.
* `AudioSplitter.kt` — Ogg page-boundary splitting, cut placed on silence.
* `TelegramClient.kt` — Bot API `sendDocument`, and recognising "too large".
* `UploadQueue.kt` — upload queue, retry, and learning the real size ceiling.
* `UploadJob.kt` — upload job records and their on-disk store.
* `BootReceiver.kt` — sets the resume marker; never starts the service.
* `DkmaHelper.kt` — dontkillmyapp.com vendor mapping and settings intents.

## Tested

Unit tests cover the vendor mapping, filename logic, the upload-limit and retry
decision, and the splitter — including a real Ogg recording that is split and
checked page by page for valid CRCs, header re-emission, rebased timestamps and
an exact partition of the original audio (`./gradlew :app:testDebugUnitTest`). The recording, boot and kill-resilience
paths need a physical device; they cannot be exercised in an emulator
(`adb shell am compat enable FGS_BOOT_COMPLETED_RESTRICTIONS <package>` simulates
the Android 15 boot restriction).

## License

Unlicense, inherited from upstream.
