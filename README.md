# TicWatch sleep helper

[![build](https://github.com/WildeRNS/TickWatch-sleep-helper/actions/workflows/build.yml/badge.svg)](https://github.com/WildeRNS/TickWatch-sleep-helper/actions/workflows/build.yml)

Sleep tracking on Wear OS (TicWatch Pro 5) with sessions delivered to the phone.

- `applicationId` (both apps): `io.github.wilderens.sleepsync`
- License: MIT
- Languages: English (default), Ukrainian

Two apps in one Gradle project:

- `:wear` — Wear OS app for the **TicWatch Pro 5** (Android 13, API 33). Reads the accelerometer and
  heart-rate sensor, decides whether the wearer is asleep (no stage classification), sends the
  finished session to the phone.
- `:mobile` — phone app (verified on Android 15 / LineageOS 22.2). Receives sessions over the
  Wearable Data Layer and shows sleep history.
- `:shared` — shared models and the wire contract: sessions (`/sleep/session`) and the schedule
  (`/sleep/schedule/set`, `/sleep/schedule/request`, `/sleep/schedule/state`).

## How it works

1. On the watch, **Start sleep** launches the `SleepTrackingService` foreground service
   (`health` type, partial wake lock, ongoing notification).
2. `SensorCollector` listens to the accelerometer continuously (`SENSOR_DELAY_NORMAL`, ~5 Hz) and to
   the heart-rate sensor in **60 s windows every 5 minutes** — continuous PPG drains the battery
   overnight, and one window per 5-minute epoch is enough for a heart-rate estimate.
3. `SleepDetector` (plain Kotlin, no Android API) answers one question — *asleep or not* — once per
   closed 1-minute slice:

   | Condition | Verdict |
   |---|---|
   | 10 minutes of continuous quiet (movement std < 0.30 m/s²) | sleep confirmed, onset = start of that quiet stretch |
   | 3 minutes of continuous movement | awake again; shorter stirrings do not split the night |
   | a slice without samples (doze, sensor hiccup) | counts as quiet — an unmoving watch is not evidence of being awake |

   Stages are deliberately not reported: wrist accelerometer data cannot honestly support them, and
   "did I sleep, and for how long" is the question the app answers.
4. After **Stop**, a `SleepSession` is built (start/end, detected sleep bounds, total sleep time,
   heart rate) and put into `PendingQueue` (SharedPreferences). `SleepSender` then sends it through
   `MessageClient` to every connected node. If the phone is away, the session stays queued and
   **Retry sending** delivers it later.
5. On the phone, `SleepWearListenerService` (a system-bound `WearableListenerService`) receives the
   JSON, `SleepRepository` stores it in `filesDir/sleep_sessions.json`, and a Compose screen shows
   time in bed, detected sleep time with its start/end, and average heart rate. Sessions recorded by
   older builds still carry stages and are shown with their stage bars.

Sessions shorter than 10 minutes are not stored (protection against accidental taps).

## Automatic mode, charging and Do not disturb

- The schedule is editable from **both** apps: a "Track sleep on schedule" switch plus start and end
  times (default 21:00 → 08:00). The window may cross midnight.
- The watch is the source of truth. The phone pushes a change to the watch and shows the sync state;
  if the watch is offline the change stays local and is flagged as not synced. After its own edits
  the watch publishes the current state back to the phone.
- On the watch the schedule uses `AlarmManager.setExactAndAllowWhileIdle` (falling back to
  `setAndAllowWhileIdle` when exact alarms are not allowed): separate alarms for the start and the
  end of the window. `ScheduleReceiver` also reschedules them after a reboot, time change, time-zone
  change and app update.
- **Charging is a hard block.** Tracking does not start while the watch charges; if the charger is
  plugged in mid-session, the session is finished and sent right away. Removing the watch from the
  charger re-evaluates the schedule.
- **Do not disturb follows detected sleep, not the clock.** The switch in the schedule means "turn
  DND on when sleep is detected": the service keeps DND off at the scheduled start and enables
  `INTERRUPTION_FILTER_NONE` only after `SleepDetector` confirms sleep (~10 minutes of quiet). Waking
  up, stopping the session or leaving the window restores the previous filter.
  This needs the notification-policy access (`ACCESS_NOTIFICATION_POLICY`), and **Wear OS has no
  settings screen for it** — `Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS` resolves to
  nothing on the watch. Grant it over adb:

  ```bash
  adb shell cmd notification allow_dnd io.github.wilderens.sleepsync
  ```

  The same access is needed by the silent-mode window (see below).

  Writing `settings put secure enabled_notification_policy_access_packages <pkg>` is **not** enough:
  the list looks correct but `isNotificationPolicyAccessGranted` keeps returning false, and the app
  silently cannot switch DND. When access is missing the watch UI explains this instead of showing a
  button that cannot work; the app re-checks the permission on every resume.

- **Power budget.** Sleep tracking must survive a night on a 628 mAh watch, so:
  - the accelerometer is **not streamed at all**. This firmware reports `maxDelay = 1 s` for the
    accelerometer, so sensor-hub batching never engages (`selected batching = 0 ms`) and every sample
    wakes the CPU — measured **12–14 %/hour**, a flat watch by morning. Instead `TYPE_SIGNIFICANT_MOTION`
    is armed as a one-shot hardware trigger (practically free while still) and each trigger opens a
    45-second measurement burst at 1 Hz, after which the sensor is unregistered and the trigger
    re-armed;
  - **no wake lock is held while tracking** — the motion trigger and an inexact 5-minute alarm are the
    wake sources. A `PARTIAL_WAKE_LOCK` is taken only for the few seconds needed to build and deliver a
    finished session (3-minute cap);
  - a service heartbeat every **5 minutes** (`setAndAllowWhileIdle`) advances the detector, keeps DND in
    step, notices the charger and logs the battery; PPG opens a 60 s window every **30 minutes**;
  - Doze defers that heartbeat by up to ~9 minutes, so with the 10-minute quiet rule DND can engage
    10–20 minutes after you lie down. That lag is the price of not streaming sensors; it is measured,
    not guesswork (`origWhen 10:53:20` delivered at `10:55:35`, one firing skipped when a stop alarm
    arrived first);
  - a small `sleep_trace.txt` in the app's private storage records the start (with the sensor mode),
    every asleep/awake transition, the vendor sleep state and the battery every 30 minutes — logcat is
    a RAM ring buffer that an unreachable watch may recycle before anyone reads it.

- **The watch has its own sleep sensors, and they are readable.** `dumpsys sensorservice` lists
  `mobvoi_sleep` (type `33171123`) and `mobvoi_ticmotion_sleep` (`33171126`) from the pixart hub:
  `perm: n/a`, `reportingMode=on-change`, FIFO 715. Both deliver sixteen floats whose first value is a
  state code (`6` observed while awake). The app registers them and records every state change in
  `sleep_trace.txt`; their meaning is being established from real nights before anything depends on
  it. Note this is still a *sensor*, not an event API: there is no `SleepClassifyClient` on this
  firmware (GMS has no sleep service or module, Health Services has no sleep API, Mobvoi's content
  providers cover steps/heart rate/fitness only).

- **Silent mode on its own schedule.** A separate switch with its own window (default 21:00 → 09:00,
  independent of the tracking window — sleep tracking may end at 08:00 while the watch stays quiet
  until 09:00). Inside the window the ringer goes to `RINGER_MODE_VIBRATE`; when the window ends the
  mode the user had before is restored. If the watch is *already* in vibrate or silent mode the app
  changes nothing and claims nothing, so the user's own choice is never overwritten. Implemented as
  `SilentModeStateMachine` (unit-tested) plus a thin `SilentModeController` wrapper, with its own
  pair of alarms.

## Toolchain

| Component | Version |
|---|---|
| JDK | Temurin 17.0.21.1 (`~/.local/opt/jdk17`) |
| Android SDK | `~/Android/Sdk`, platform `android-37.2`, build-tools `37.0.0` |
| Gradle | 9.9.3 (wrapper in the repo) |
| AGP | 9.5.3 |
| Kotlin | 2.5.0 (applied by AGP built-in Kotlin — no separate `kotlin-android` plugin) |
| Compose for Wear OS | 1.7.2 |
| Health Services client | 1.1.0 (`com.google.android.wearable.healthservices` is present on the watch firmware) |

`local.properties` holds `sdk.dir` and is not committed.

## Clone and build

```bash
git clone git@github.com:WildeRNS/TickWatch-sleep-helper.git
cd TickWatch-sleep-helper
echo "sdk.dir=$HOME/Android/Sdk" > local.properties   # your own Android SDK path
./gradlew assembleDebug testDebugUnitTest
```

Requires JDK 17 and an Android SDK with `platforms;android-37.2` and `build-tools;37.0.0`.
`local.properties` is not part of the repository (everyone has a different SDK path).

Artifacts:

- `wear/build/outputs/apk/debug/wear-debug.apk`
- `mobile/build/outputs/apk/debug/mobile-debug.apk`

## Install

Watch (wireless debugging already paired, `adb devices` should list
`adb-...-xPaWqH._adb-tls-connect._tcp`):

```bash
adb install -r wear/build/outputs/apk/debug/wear-debug.apk
adb shell pm grant io.github.wilderens.sleepsync android.permission.BODY_SENSORS
adb shell pm grant io.github.wilderens.sleepsync android.permission.ACTIVITY_RECOGNITION
adb shell pm grant io.github.wilderens.sleepsync android.permission.POST_NOTIFICATIONS
```

Phone:

```bash
adb install -r mobile/build/outputs/apk/debug/mobile-debug.apk
```

Both apps share the `io.github.wilderens.sleepsync` applicationId, which is normal for a wear+phone
pair (same signature, Data Layer compatibility) but means they cannot be installed on the same
device at the same time.

## Limitations

- If the watch process is killed overnight, DND may stay on — the previous filter is stored in
  `SharedPreferences` and restored on the next app start.
- The schedule fires to the minute; aggressive power management (Mobvoi) may delay the alarm by a
  few minutes.
- Sleep detection is a **heuristic** based on wrist movement, not a medical device, and it reports
  the fact and duration of sleep — not stages.
- **There is no system sleep API to read on this firmware.** Checked on the watch:
  `com.google.android.gms` exposes no sleep service or module (no Sleep API), Health Services has no
  sleep API, and Mobvoi keeps its own sleep data behind signature-protected providers
  (`com.mobvoi.ticwear.steps`, `com.mobvoi.heartrate.db.provider`, `com.mobvoi.fitness.db.provider`
  — none for sleep). Google Fit on Wear has no provider either and its API needs OAuth + cloud.
- Batched data arrives in batches, so sleep onset and waking are reported with up to ~5 minutes of lag;
  the heart-rate average is built from one 60-second window per 15 minutes.
- Sleep is confirmed after ~10 minutes of quiet, so a session needs that long before it reports sleep;
  a restless night can legitimately report no sleep at all. Sitting still for 10 minutes inside the
  window also counts as sleep — wrist movement cannot tell a sofa from a bed.
- The silent-mode window is verified in both directions on the watch (see the table above). Note that
  it cannot be driven from adb for testing: `settings put global mode_ringer` writes the setting
  without moving `AudioManager`, and `cmd audio` has no setter — the watch has to be in ringing mode
  for the switch to have anything to do.
- Real sleep data can only be collected on a physical watch: the Wear OS emulator has no
  accelerometer or PPG (the project does not use the emulator).
- The TicWatch Pro 5 reports heart rate in chunks, so `avgHeartRate` is an average over windows, not
  a continuous recording.
- A session is finished by **Stop** or by process death: the service's `onDestroy` saves a partial
  session if it is already longer than 10 minutes.

## Verified on real devices (2026-12-09)

| What | Result |
|---|---|
| `./gradlew assembleDebug testDebugUnitTest` | BUILD SUCCESSFUL, 4/4 detector unit tests green |
| Install on TicWatch Pro 5 (API 33) | success, permissions granted via `pm grant` |
| Sensor collection | `SensorCollector: Accelerometer registered`, PPG windows 60 s every 5 min |
| Session 11:11–11:22 | 3453 motion samples, 169 heart-rate samples, 2 segments |
| Session 11:29–11:39 | 3312 motion samples, 143 heart-rate samples, 2 segments, avg 61 bpm |
| Delivery | `SleepSender: Session … sent to Yura: 38564` |
| Receiving on the phone (Android 15) | `SleepRepository: Stored session …, 2 total`, 13.7 KB file |
| Phone UI | cards for 9 December 11:29 and 11:11 with duration, heart rate and stage bars |
| `aapt2 dump badging` | `application-label:'TicWatch sleep helper'`, icon `mipmap-anydpi-v26/ic_launcher.xml` in both APKs |
| Alarm auto start | `ScheduleReceiver: Received …ALARM_START` → `Tracking started (auto=true)`, `ActivityManager: Background started FGS: Allowed … reasonCode:ALARM_MANAGER_WHILE_IDLE` |
| Auto stop | STOP alarm at 13:22:20 (`exactAllowReason=permission`); session 13:11–13:22 (180 heart-rate samples) delivered: `SleepRepository: Stored session ededebb4…, 3 total` |
| DND during sleep | `settings get global zen_mode` = 2 during the session, 0 after auto stop |
| Charging block | `plugged=1, status=3` → "Window is open, but the watch is charging", service did not start; mid-session `ACTION_POWER_CONNECTED` → session finished, no restart |
| Sleep detection (2026-12-09 22:32) | `Sleep state changed: asleep=true` after 10 min of quiet, then `DND during sleep: true`, `settings get global zen_mode` = 2 |
| DND is not schedule-driven | window open from 21:00, detector reporting awake at 22:22 → `zen_mode` stayed 0 |
| Manual stop inside the window | `DND restored to filter 1`, `zen_mode` = 0, `Auto start suppressed: stopped manually in this window`, service not restarted |
| Session without stages | 22:22–22:35, `asleep=4 min of 13 min`, `segments=0`, `SleepSender: … sent to Yura: 38591`, phone stored 4 sessions with `asleepStartUtcMs/asleepMs` |
| Silent mode switch (22:51) | ringer `NORMAL → VIBRATE`: `Vibrate mode active=true`, `mode (external) = VIBRATE`, window `22:50-22:52` |
| Silent mode restore (22:52) | the window-end alarm restored it: `Ringer mode restore requested`, `mode (external) = NORMAL` |
| Silent mode, already quiet | `active=false` with the watch in vibrate — the app correctly refused to claim/restore a mode it did not set |
| Schedule sync | phone → watch: `ScheduleListener: Schedule received from the phone` → alarms recomputed; watch → phone: `ScheduleSync: Schedule sent to Yura`, UI shows "Synced with the watch" |

The first full night is in progress (session started 22:39 after the detection tests). Everything up
to the ringer switch has been seen on the device; the ringer change itself is the one step that needs
the watch to be in ringing mode, which it was not during testing (see the silent-mode limitation
below).

## Known defects fixed during verification

- **"Grant DND access" button did nothing.** `Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS` has
  no handler on Wear OS, the `ActivityNotFoundException` was swallowed by `runCatching`, and the
  permission flag was re-read before the user could grant anything. The screen is now resolved before
  it is offered (fallbacks: app notification settings, app details), the state refreshes on every
  `ON_RESUME`, and when no screen exists the UI shows an explanation instead of a dead button.

- `stopSelf()` right after starting the send cancelled `lifecycleScope`, so the session stayed queued
  (`JobCancellationException`). Finishing now runs in its own `CoroutineScope`, and the service shuts
  down only after delivery.
- The queue counter in the UI started from zero in a new process, so **Retry sending** never
  appeared. It is now read from disk on start.
- **Charging did not block the start when the battery status stayed `DISCHARGING`.**
  `BatteryManager.isCharging` looks at `EXTRA_STATUS`, while power is reported by `EXTRA_PLUGGED`.
  After a system restart the service started on the charger. Now "on charger" means
  `EXTRA_PLUGGED != 0` (AC/USB/Wireless/Dock) or status `CHARGING`/`FULL`, plus a once-a-minute check
  during the session in case an event was missed.

## Localization

| File | Language |
|---|---|
| `*/src/main/res/values/strings.xml` | English (default) |
| `*/src/main/res/values-uk/strings.xml` | Ukrainian |

Code comments, log messages and the README are English; Ukrainian lives only in `values-uk` and
[README.uk.md](README.uk.md).

## License

MIT — see [LICENSE](LICENSE). Copyright (c) 2026 WildeRNS.
