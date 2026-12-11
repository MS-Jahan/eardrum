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

* three rows on the settings screen, each opening its own page:
  * **Battery: allow background use** — shows whether the app is exempt, and opens
    the system exemption dialog (`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`);
  * **Autostart / protected apps** — opens the vendor's screen (see below), or the
    app's details page when no vendor screen resolves on this device;
  * **Device guide** — the step-by-step page for this manufacturer on
    dontkillmyapp.com.
* Vendor screens come from the component paths used by the AutoStarter library
  (judemanutd/AutoStarter) and dontkillmyapp.com. Each one is tried in order and
  checked with `resolveActivity`, so a missing screen is skipped. They are not
  verified on physical devices here. Android has no API to turn autostart on:
  the user flips the switch on that screen.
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
* **Wi-Fi only by default.** "Upload on mobile data" is off. Recordings then wait
  in the queue (status "Waiting for Wi-Fi") and go out as soon as an unmetered
  network is available. A phone hotspot counts as mobile data. Turning the switch
  on sends the queue over mobile data at once. Retry obeys the same rule.
  The queue survives restarts; a job interrupted mid-upload is sent again.
  A recording still waiting to upload is kept past the retention window, so
  storage grows while you are off Wi-Fi with mobile uploads off.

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
* Aggressive OEM task killers can still stop the process. Use the three
  background rows on the settings screen. The vendor guide at
  <https://dontkillmyapp.com/> is the final word per device.
* Auto-start after a reboot is not possible on Android 14 and later: the microphone
  service may not start from `BOOT_COMPLETED`. Tapping the resume notification
  starts it again. The app also restarts itself after a system kill if the process
  is still alive.
* Root/`specialUse`-style escapes are not implemented — Play policy disallows the
  microphone type for non-microphone use cases anyway.

## Settings

1. Enable recording — start/stop the recorder.
2. Upload on mobile data — off by default; uploads wait for Wi-Fi.
3. Segment length — 1 min to 2 hours per audio file (default 30 min).
4. Channels — `mono` (default, lowest storage, upload data and battery use) or
   `stereo` (2x storage and upload data, slightly more battery). `3gpp` is
   always mono. If a device refuses stereo, that segment falls back to mono
   without changing the media format. The change applies from the next segment.
   Battery difference is not measured; the always-on microphone and wake lock
   cost the same in both modes.
5. Media format — `opus` (default, smallest), `mp4`, `3gpp`. Only `opus` can be
   split, so use it if recordings must exceed the upload ceiling.
6. Delete recordings after — 1 to 90 days.
7. Telegram bot token / chat id — empty disables upload.
8. Telegram API base URL — default `https://api.telegram.org`; point it at a
   self-hosted server to raise the 50 MB ceiling to 2000 MB.
9. Background — battery exemption, vendor autostart / protected apps, and the device guide.
10. Upload jobs — per-recording state, with Retry and Dismiss.

## Power and memory

Recording defaults to mono Opus at 32 kbps (about 14 MB an hour). Stereo is
optional and doubles the bitrate to 64 kbps (about 29 MB an hour). A 2-hour
stereo segment is about 58 MB, so it is split before upload. Known limits:

* Opus splitting reads the whole segment into memory, peaking near 3x its size.
  Keep stereo segments at 90 minutes or less.
* An mp4 segment over the upload ceiling cannot be split, so its upload fails.
  Use Opus for long stereo segments, or a self-hosted API with a 2000 MB limit.
* Many phones deliver the microphone as mono copied to both channels. Stereo then
  doubles the data without adding audio. Check one recording before relying on it.

Lower-cost choices:

* Longer segments mean fewer recorder restarts, notifications and upload wake-ups.
* Uploads run only when allowed by the network rule, in one drain loop, over one
  shared HTTP client.
* Retention scans only recording files, and the upload job list drops rows whose
  recording is gone and keeps the last 50 completed uploads.
* Release builds are minified and shrink unused resources.

Measure on a device rather than trusting these numbers:
`adb shell dumpsys batterystats --reset`, then after a day
`adb shell dumpsys batterystats com.miguelrochefort.eardrum`, and
`adb shell dumpsys meminfo com.miguelrochefort.eardrum`.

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
* `UploadPolicy.kt` — the Wi-Fi-only rule, and resuming interrupted jobs.
* `UploadJob.kt` — upload job records and their on-disk store.
* `BootReceiver.kt` — sets the resume marker; never starts the service.
* `DkmaHelper.kt` — dontkillmyapp.com vendor mapping and settings intents.

## Tested

Unit tests cover the vendor mapping, filename logic, the upload-limit and retry
decision, the Wi-Fi-only rule and resumption of interrupted jobs, and the splitter — including a real Ogg recording that is split and
checked page by page for valid CRCs, header re-emission, rebased timestamps and
an exact partition of the original audio (`./gradlew :app:testDebugUnitTest`). The recording, boot and kill-resilience
paths need a physical device; they cannot be exercised in an emulator
(`adb shell am compat enable FGS_BOOT_COMPLETED_RESTRICTIONS <package>` simulates
the Android 15 boot restriction).

## License

Unlicense, inherited from upstream.
