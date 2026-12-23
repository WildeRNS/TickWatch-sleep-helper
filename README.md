# TicWatch sleep helper

[![build](https://github.com/WildeRNS/TickWatch-sleep-helper/actions/workflows/build.yml/badge.svg)](https://github.com/WildeRNS/TickWatch-sleep-helper/actions/workflows/build.yml)

Sleep tracking on Wear OS (TicWatch Pro 5) with sessions delivered to the phone.

- `applicationId` (both apps): `io.github.wilderns.sleepsync`
- License: MIT
- Languages: English (default), Ukrainian

Two apps in one Gradle project:

- `:wear` — Wear OS app for the **TicWatch Pro 5** (Android 13, API 33). Reads the accelerometer and
  the firmware's own sleep sensors, decides whether the wearer is asleep (no stage classification),
  sends the finished session to the phone.
- `:mobile` — phone app (verified on Android 15 / LineageOS 22.2). Receives sessions over the BLE
  bridge and shows sleep history.
- `:shared` — shared models and the wire contract: sessions (`/sleep/session`) and the schedule
  (`/sleep/schedule/set`, `/sleep/schedule/request`, `/sleep/schedule/state`).

## How it works

1. On the watch, **Start sleep** launches the `SleepTrackingService` foreground service
   (`health` type, partial wake lock, ongoing notification).
2. `SensorCollector` does not stream sensors all night: a significant-motion trigger arms the burst,
   the accelerometer is read for 45 s at ~1 Hz per stirring, and the firmware's sleep sensors are
   registered as non-wakeup listeners. There is **no PPG at all** — the pulse only decorated the
   stored session, no decision ever used it, while the optical sensor plus its wake lock cost power
   and needed a permission whose `foreground` app-op refuses background registrations.
3. `SleepDetector` (plain Kotlin, no Android API) answers one question — *asleep or not* — once per
   closed 1-minute slice:

   | Condition | Verdict |
   |---|---|
   | 10 minutes of continuous quiet (movement std < 0.30 m/s²) | sleep confirmed, onset = confirmation − 2 min (not the start of the 10-min window); nothing is reported asleep before the confirmation |
   | 3 minutes of continuous movement | awake again; shorter stirrings do not split the night |
   | 12 steps in 3 minutes (`TYPE_STEP_DETECTOR`), the watch screen or **phone screen on** | awake: quiet after steps or a screen no longer confirms sleep; while the phone screen stays on (heartbeat every 5 min, 10-min staleness) quiet minutes never accumulate |
   | 25 steps in 5 minutes and 10 minutes awake with fresh activity, **or phone screen use after waking + 10 minutes awake** | "got out of bed": the rise time is recorded in the session, the night ends at once even inside the window |
   | the night = first sleep block ≥ 90 min (if all are shorter, the first) | short early still blocks before the real sleep are not the night's start: they become awake time, `wakeCount` counts only wakes after the main block |
   | a slice without samples (doze, sensor hiccup) | counts as quiet — an unmoving watch is not evidence of being awake |

   Two independent wake signals feed the same conclusion: significant-motion events from the sensor hub
   and the vendor's own sleep sensor reporting the awake state. A single trigger is only a stir — the
   night continues; either two triggers or about 10 minutes of continuous movement finishes the
   session. Steps come from the wakeup `mobvoi_fit_algo_pedometer` sensor, so they fire after Doze too,
   and `ACTION_SCREEN_ON` catches a watch woken by hand. Getting up is more than waking: after a
   confirmed wake the detector needs 25 steps in 5 minutes and then 10 minutes awake with activity
   (a step or the screen) in the last 4 minutes. Ten minutes and not five: a 3 a.m. bathroom trip
   produces a step burst and a few awake minutes, but ten minutes later the wearer is asleep again
   (3 minutes of activity hold + 10 quiet minutes), so the rise candidate is cleared and the night
   continues. A morning rise stays active and is recorded as `gotUpUtcMs`; if the session closes later,
   the rise time stays in the session. Once a confirmed night ends, auto start stays down for 20 minutes
   instead of restarting a second later, so turning over does not open a second session.

   Stages are deliberately not reported: wrist accelerometer data cannot honestly support them, and
   "did I sleep, and for how long" is the question the app answers.
4. After **Stop**, a `SleepSession` is built (start/end, detected sleep bounds, total sleep time) and
   queued in the bridge outbox (`BridgeOutbox`, on disk, committed synchronously when the process is
   dying). It leaves the queue only when the phone acknowledges it, so **Retry sending** and the
   pending counter are the same mechanism. Phone away means a night waits, not a night lost.
5. On the phone, `BleBridgeService` receives the JSON over GATT, `SleepRepository` stores it in
   `filesDir/sleep_sessions.json`, and a Compose screen shows time in bed and detected sleep time with
   its start/end. Sessions recorded by older builds still carry stages and are shown with their stage
   bars.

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
  up, stopping the session, the "I'm awake" button or leaving the window restores the previous filter.
  DND belongs to the sleep session: the watch tells the phone only about the DND it enabled for sleep
  and drops it as soon as waking is confirmed, without waiting for the formal end of the session. The
  system bedtime schedules — "During sleep" on the watch (22:00–07:00) and on the phone (23:00–07:00) —
  and the user's manual DND are not mirrored between the devices and are not treated as the app's sleep
  DND, so they cannot hold a foreign DND on or bring it back after waking. The phone's own DND is
  left completely untouched when the watch reports "off" — re-applying it together with the watch's
  ringer made Android drop DND via `ringerModeExternal` and both sides toggled several times a second
  on 23 Dec. Ownership is now stored *before* the filter is applied, transitions are serialized, and
  the first launch of this build clears a latch left by the old bookkeeping (`ownership_schema`).
  This needs the notification-policy access (`ACCESS_NOTIFICATION_POLICY`), and **Wear OS has no
  settings screen for it** — `Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS` resolves to
  nothing on the watch. Grant it over adb:

  ```bash
  adb shell cmd notification allow_dnd io.github.wilderns.sleepsync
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
  - **a wake-up is recorded, not obeyed**: while the sleep window is open, a wake-up only adds an
    awake span to the session that keeps running (`awakeMs`, `wakeCount`), so one night stays one
    session. The first build stopped the night on the first wake-up and turned 12–13 December into
    four sessions — 6, 35, 68 and 412 minutes — which is exactly what this rule removes. The night
    ends when the window closes, the wearer stops it, the watch goes on the charger, a rise is
    confirmed (see the detector table), or — outside a schedule, or after the window — the wearer stays
    awake for 15 minutes in a row;
  - **the phone sees the night live**: every start, stop and asleep/awake transition is pushed over the
    BLE bridge as a `state` message and rendered as a "Right now" card — sleeping since 21:14 — without
    waiting for the finished session;
  - a `sleep_trace.log` in `/sdcard/Android/data/io.github.wilderns.sleepsync/files/` (512 KB rotation + `.1`) records the start (with the sensor mode), every detector epoch (samples/std/quiet/restless), the quiet start and sleep confirmation with backdate, every phone screen transition, the vendor sleep state, steps, each wake with its reason, `gotUp` and the battery every 30 minutes — logcat is a RAM ring buffer that an unreachable watch may recycle before anyone reads it. On 22→23 Dec the phone's own `dumpsys usagestats` proved the app still called itself asleep at 23:08 while the phone was in use until 23:29.

- **The watch has its own sleep sensors, and they are readable.** `dumpsys sensorservice` lists
  `mobvoi_sleep` (type `33171123`) and `mobvoi_ticmotion_sleep` (`33171126`) from the pixart hub:
  `perm: n/a`, `reportingMode=on-change`, FIFO 715. Both deliver sixteen floats whose first value is a
  state code (`6` observed while awake). The app registers them and records every state change in
  `sleep_trace.log`; their meaning is being established from real nights before anything depends on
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

## Call audio: whoever answers keeps the sound

Answering on the phone should keep the voice in the phone, and answering on the watch should keep it
on the watch. Android already has that policy: `CallAudioRouteController` defaults to "the most recently
active BT route (except a watch)", and `BluetoothRouteManager.isWatch()` decides what a watch is. It
accepts two signals:

* `BluetoothClass == WEARABLE_WRIST_WATCH` (`0x0740`) — the TicWatch Pro 5 advertises `0x1F00` (MISC),
  and the Bluetooth stack rewrites `DevClass` from the remote device on every reconnect, so editing
  `bt_config.conf` lasts only until the next connection;
* the metadata key `METADATA_DEVICE_TYPE == "watch"`, i.e. the `device_type` column of the `metadata`
  table in `/data/user_de/0/com.android.bluetooth/databases/bluetooth_db`.

On this phone only the metadata row works, and only with root: the Bluetooth process keeps its model in
memory and writes it back over any edit made while it is alive, so the write has to happen between
"Bluetooth off → process killed" and "Bluetooth on". `tools/mark-watch-metadata.sh` does exactly that:

```bash
tools/mark-watch-metadata.sh 30:95:E3:E8:9F:42 --serial 192.168.2.22:37009          # mark as watch
tools/mark-watch-metadata.sh 30:95:E3:E8:9F:42 --serial 192.168.2.22:37009 --clear # revert
```

Verified on a rooted Mi 9 Lite (LineageOS 22.2): with `device_type = 'watch'`, answering a call on a
locked phone keeps the voice in the earpiece, while answering on the watch keeps it on the watch. The
A/B test settles cause and effect — clearing the column brings the old behaviour back, the voice jumps
to the watch again. The affected calls log `Routing to a non-watch device - null` and `Audio routing
defaulting to available non-BT route`; the `isWatch: bluetooth device type is DEVICE_TYPE_WATCH` line
never appears on this build because the Bluetooth module ships with `support_metadata_device_types_apis`
disabled (the flag is read-only, `device_config put` does not change it), so the decision does not log
itself.

Two caveats: this is a device-side hack outside the app (without root the app cannot do it, and an
earlier `AudioManager.setCommunicationDevice()` attempt was rolled back — Telecom re-asserts its own
route), and the row must be re-applied after re-pairing the watch or after a ROM update.

## Home Assistant

The **watch** publishes sleep straight to Home Assistant over the REST API. No Wear OS companion on the
phone is involved, so automations work even when the phone has no Wear OS app at all.

Two publish modes, switched in the `Home Assistant` card on the watch or the phone:

| Mode | What is written | Needs in Home Assistant |
| --- | --- | --- |
| `Helpers` | `input_boolean`, `input_datetime`, `input_number` | the three helpers below must exist |
| `State` | one `binary_sensor` through `POST /api/states` | nothing at all |

Helpers are registry entities: they survive a Home Assistant restart and can back a template sensor.
A `states` push lives in memory only — it is recreated by the next publish, and the app republishes at
most every 15 minutes while asleep, but a restart drops it until then. `State` mode exists because it
needs zero Home Assistant configuration; `Helpers` mode is what a long-lived setup should use.

Helpers used here: `input_boolean.watch_sleep` (sleeping now), `input_datetime.watch_sleep_since`
(when this sleep started; after waking up it keeps the last onset), `input_number.watch_sleep_minutes` (minutes slept). Home Assistant 2026.12
cannot create them from its own REST/WebSocket API (the `input_*` integrations report
`config_flow: None`, so `POST /api/config/config_entries/flow` answers `404 Invalid handler specified`);
they were created out of band with the `hass` profile's `ha_config_set_helper`, which writes the storage
collection directly — no YAML edit and no restart. A template sensor in `packages/watch_sleep.yaml`
exposes all three as one entity for automations:

```yaml
template:
  - binary_sensor:
      - name: "Watch sleep"
        unique_id: watch_sleep_sensor
        device_class: occupancy
        icon: mdi:sleep
        state: "{{ is_state('input_boolean.watch_sleep', 'on') }}"
        attributes:
          since: "{{ states('input_datetime.watch_sleep_since') }}"
          asleep_minutes: "{{ states('input_number.watch_sleep_minutes') | int(0) }}"
```

Apart from the live state the phone writes the last finished night into Home Assistant — permanently,
into helpers (registry entities that survive a Home Assistant restart; created in the UI and editable
there):

| Helper (written by the app) | Holds |
| --- | --- |
| `input_datetime.watch_sleep_night_start` | when sleep started (first moment detected, local time) |
| `input_datetime.watch_sleep_night_end` | when the wearer finally got up (last moment of sleep) |
| `input_number.watch_sleep_night_total` | total detected sleep of that night, minutes |

Template helpers (UI) expose them under the usual ids:

| Entity | State | What it is |
| --- | --- | --- |
| `sensor.watch_sleep_night` | `22:00 – 07:06` | the whole night as one span: from falling asleep to finally waking up, not split by wake-ups |
| `sensor.watch_sleep_fell_asleep` | `2026-12-18T22:00:37+02:00` | when sleep started (timestamp) |
| `sensor.watch_sleep_woke_up` | `2026-12-19T07:06:37+02:00` | when the wearer finally got up (timestamp) |
| `sensor.watch_sleep_total` | `545` (`min`, `duration`) | total detected sleep of that night |

The phone does the accounting: the watch hands it the session with `asleepStartUtcMs`/`asleepEndUtcMs`/
`asleepMs` over BLE right after the night ends, and the helper write happens when the session arrives,
on app start and when the settings are saved; a failed write is retried on the next live change. If
the helpers do not exist, the publish fails with `… does not exist in Home Assistant`. The phone's
"Last night (from Home Assistant)" card reads the helpers (falling back to the old `sensor.*` states).

Settings live on the watch (and on the phone, same card): address, a long-lived access token of an
admin user, the entity ids and the mode switch. The token is kept in private preferences, masked in the
UI and never logged. `Check connection` calls `GET /api/`, which separates a wrong token from a network
problem.

### The BLE bridge: the watch does not need Wi-Fi at all

The watch no longer reaches Home Assistant itself. It advertises a BLE peripheral and the phone
connects as the central, so **everything travels over Bluetooth**: live sleep state, finished sessions,
and the DND / silent-mode state in both directions. The phone keeps the internet connection and does
the Home Assistant writes, which removes the Wi-Fi toggle from the equation entirely — the watch does
not need Wi-Fi on, and a night is stored even if the watch never sees a network.

- Transport: one GATT service (`7a1e0000-…`) with two characteristics, watch→phone (notify) and
  phone→watch (write). Messages are JSON, split into `MTU - 9` byte frames by `BleFrames` and
  reassembled on the other side; the framing has unit tests for out-of-order, duplicated and
  interleaved frames.
- Reliability: both ends keep a persistent outbox on disk and drop a message only when the peer
  acknowledges it. "The phone was charging in another room" therefore delays a night instead of
  losing it; the outbox is bounded to 32 messages and the watch keeps at most three sessions with the
  accelerometer series reduced to 360 points.
- Watch→phone notifications carry **one frame per 150 ms**, and a frame body is capped at **500
  bytes**. That is not extra caution: on this pair the phone accepted single-frame Settings, Quiet,
  State and Schedule messages, but a 514-byte frame (exactly the ATT maximum at MTU 517) never
  arrived — a two-frame session stayed in the outbox forever because `seq=1` came through and
  `seq=0` did not. `onNotificationSent` is never called on this watch at all, so pacing is a timer
  rather than a callback; after subscribing the bridge waits 300 ms for the phone client to enable
  notifications. Verified by reading it back on the phone: `Incoming frame 500B id=… seq=0 total=2`,
  `63B seq=1`, `Stored the night …`.
- Quiet sync has a switch of its own, on both devices, and the switch value travels the same bridge
  (`BridgeMessage.Settings`), so it reads the same wherever it is opened. Each side watches
  `ACTION_INTERRUPTION_FILTER_CHANGED` and `RINGER_MODE_CHANGED`, sends its state with an `origin`,
  and applies the other side's state without echoing it back. With the switch off nothing is sent nor
  applied, and the mode that is already set stays exactly as it is — the bridge never flips DND behind
  the user's back. The timestamp of the last deliberate change travels with the value, so a stale copy
  sitting in a queue cannot undo a newer press, and snapshots are not queued on disk at all: the current
  state is re-sent whenever the link comes back.
- The quiet receiver is registered `RECEIVER_EXPORTED`: on targetSdk 33+ a `NOT_EXPORTED` receiver
  silently drops the system's `RINGER_MODE_CHANGED` (the log shows `Exported Denial`), which would make
  the mirroring look like it works only at connect time.
- The peripheral has a watchdog: if the phone aborts a GATT connect (status 133/147) the watch never gets
  a disconnect callback and would stay non-advertising, so every 60 s the real
  `getConnectedDevices(GATT_SERVER)` list is compared with the remembered central and advertising
  resumes when the link exists only in memory.
- A peripheral can also be dead while it advertises perfectly. Seen live: the phone found the watch,
  connected, and gave up with status 147 in a loop while the watch logged nothing at all — the GATT
  server existed, the service was listed, and connects were dropped below the app. Three things keep
  that from costing a night: the service registration is verified in `onServiceAdded` (a refused
  service tears the server down instead of leaving a watch nobody can use); the peripheral is rebuilt
  after three connects in a row that never reach a subscription; and, because Android never reports a
  connect that dies at the controller level, a subscription that does not arrive within two minutes
  also triggers a rebuild, doubling the window up to thirty minutes so a watch far from its phone is
  not rebuilt for ever. The rebuild after Bluetooth returns waits eight seconds: a GATT server opened
  three seconds after `STATE_ON` registered its service and then ignored every connect until Bluetooth
  was cycled by hand. Verified live: Bluetooth off → on, `Restarting the bridge: bluetooth is back`,
  `Bridge service registered`, `Phone subscribed` — 12 seconds, no app restart, no hand-holding.
- The phone side cannot rely on being launched by the UI: Android 12+ refuses to start a foreground
  service from a background process start (`ForegroundServiceStartNotAllowedException`, seen live when
  the phone process was created by the boot/home cycle), and the bridge then simply never runs while
  the watch advertises to nobody. A self-rescheduling 15-minute alarm carries the start instead (an
  alarm firing is its own allowlist) and a `BOOT_COMPLETED` receiver re-arms it, so a reboot or a kill
  costs minutes, not a night.
- The bridge notification is a status line while the **Detailed status** switch is on: one row with
  `🔋 83% · 🔗 Synced · ⏸ Idle` (or `⚡ 98% · …` while the watch charges), where the link reads "Synced" only when the link is up *and* the
  quiet-sync switch is on ("Linked, sync off" otherwise, "No link" when the watch is away). The
  watch's charge comes over the bridge in every `State`; the phone has no other way to read it, and a
  value that only travels with a session is a value that freezes — so the watch publishes the charge
  when it actually changes (at most once per 30 s, with the last change still going out) and refreshes
  it every 15 minutes as a backstop. While
  a session runs, the notification also carries an **I'm awake** action that asks the watch to finish
  the night — the watch owns the session, so the phone only sends `WakeRequest` and waits for the
  next `State` to clear the button. Switch it off and the notification falls back to the plain
  description.
- Sleep history on the phone is deletable: a per-record bin icon and a **Clear all history** button,
  each behind a confirmation dialog that names what disappears.
- The schedule travels the bridge in both directions (`BridgeMessage.Schedule`): an edit on the phone
  reaches the watch and the other way round, without either side overwriting the other for no reason.
  The newer edit wins: a copy is applied only when its stamp is not older than the local one
  (`ScheduleStamp.shouldApply`), so the two devices cannot bounce one value back and forth. On start
  both sides send their copy and the fresher stamp decides.
- Permissions: `BLUETOOTH_ADVERTISE` + `BLUETOOTH_CONNECT` on the watch, `BLUETOOTH_SCAN` +
  `BLUETOOTH_CONNECT` on the phone, granted once with `adb shell pm grant <package> <permission>`;
  `ACCESS_NOTIFICATION_POLICY` (DND access) is still needed on both sides to apply a remote state.
- Cost on the watch: advertising runs in `LOW_POWER` while the phone is away (roughly 0.3-0.8 % of a
  night), the phone asks for a 100-200 ms connection interval on connect (the initial 30-50 ms interval
  is what actually costs power), and the watch stops advertising while the link is up. Nothing on the
  watch touches Wi-Fi any more. Measured reference for the whole night before the bridge was
  1.3 %/hour; the bridge is expected to stay inside that order of magnitude, and the battery line in
  `sleep_trace.txt` plus `dumpsys batterystats` is what will prove it.
- Status: the framing and protocol are unit-tested **and the radio link is verified on hardware**;
  the quiet switch was verified live as well (switch value mirrored both ways, DND on/off mirrored
  phone → watch with `changed=true` and the echo suppressed, and with the switch off a real
  `zen_mode=2` produced no message at all)
  (advertising → scan → connect → MTU 517 → subscribe → acknowledged messages both ways, queues
  draining to zero). What has not been seen end to end yet is a full night travelling from the watch
  through the phone into Home Assistant.

The direct Wi-Fi path is still in the code as a fallback (a `binary_sensor` or helper writes), and
`Wear OS drops Wi-Fi while the screen is off, so every publish first asks for a Wi-Fi network
(`ConnectivityManager.requestNetwork`) and waits up to 25 s for one; without that the request would sit
until the watch felt like waking the radio. What the app cannot do is turn the Wi-Fi **toggle** back
on — Android forbids apps from enabling the radio — so with Wi-Fi switched off in quick settings,
publishing fails and the state stays in the pending slot until the next attempt.

Verified live on the watch (TicWatch Pro 5, real LAN address and port kept out of the repository) against a
local `http://homeassistant.local:8123`:

| Step | Log line | Home Assistant state |
| --- | --- | --- |
| asleep=true | `Published: asleep=true minutes=0` | `input_boolean.watch_sleep` `on`, template `on` |
| asleep=true, 42 min, since 08:35 | `Published: asleep=true minutes=42` | `input_datetime` `2026-12-11 08:35:31`, `input_number` `42.0`, attributes `since`/`asleep_minutes` on the sensor |
| asleep=false | `Published: asleep=false minutes=0` | boolean `off`, template `off` |

Two device-side traps found while wiring this up on a LineageOS phone:

- an app that Android treats as "restricted" (unused app / restricted network access) gets every
  packet rejected by `netd` (`UID policy=REJECT_ALL`). Then DNS fails and TCP times out while `ping`
  from `adb shell` still works — the fix is to stop restricting the app, not to touch the code;
- `INTERNET` and, for plain `http://` on a LAN, cleartext traffic must be allowed in the manifest
  (both are), but a published `https://` endpoint avoids the cleartext exception entirely.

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
| Play services | not used: the Wearable Data Layer was removed, BLE is the only transport |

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
adb shell pm grant io.github.wilderns.sleepsync android.permission.BODY_SENSORS
adb shell pm grant io.github.wilderns.sleepsync android.permission.ACTIVITY_RECOGNITION
adb shell pm grant io.github.wilderns.sleepsync android.permission.POST_NOTIFICATIONS
```

Phone:

```bash
adb install -r mobile/build/outputs/apk/debug/mobile-debug.apk
```

Both apps share the `io.github.wilderns.sleepsync` applicationId, which is normal for a wear+phone
pair but means they cannot be installed on the same device at the same time.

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
- Batched data arrives in batches, so sleep onset and waking are reported with up to ~5 minutes of lag.
- Sleep is confirmed after ~10 minutes of quiet, so a session needs that long before it reports sleep;
  a restless night can legitimately report no sleep at all. Sitting still for 10 minutes inside the
  window also counts as sleep — wrist movement cannot tell a sofa from a bed.
- The silent-mode window is verified in both directions on the watch (see the table above). Note that
  it cannot be driven from adb for testing: `settings put global mode_ringer` writes the setting
  without moving `AudioManager`, and `cmd audio` has no setter — the watch has to be in ringing mode
  for the switch to have anything to do.
- Real sleep data can only be collected on a physical watch: the Wear OS emulator has no
  accelerometer or PPG (the project does not use the emulator).
- No pulse is recorded any more: the field stays in the model for sessions written by older builds,
  new sessions leave it empty and the phone hides the row.
- Sensor permission: `BODY_SENSORS` is no longer requested at all. It carries the `foreground` app-op
  (`cmd appops get <pkg> BODY_SENSORS` → `Uid mode: BODY_SENSORS: foreground`), so a registration from
  anything but a visible activity or foreground service is refused with
  `Tried enabling a sensor ... without holding android.permission.BODY_SENSORS` — an error that looks
  exactly like a missing grant.
- A session is finished by **Stop** or by process death: the service's `onDestroy` saves a partial
  session if it is already longer than 10 minutes.

## Verified on real devices (2026-12-10)

| What | Result |
|---|---|
| `./gradlew assembleDebug testDebugUnitTest` | BUILD SUCCESSFUL, 69 unit tests green (detector, schedule window, silent-mode state machine, bridge protocol, schedule stamps, status-line forms) |
| Install on TicWatch Pro 5 (API 33) | `install -r` success, permissions granted via `pm grant`, `DND access granted: true` |
| Sensor mode | `Significant-motion trigger armed=true; accelerometer only inside 45 s bursts`; vendor sleep sensors registered **non-wake-up** (they cannot wake the AP) |
| Sleep confirmed with no accelerometer samples at all | session 11:11:23 → `11:25:16 detected asleep=true` from a heartbeat `poll()` (`epochs=10`): the 10-minute quiet rule needs no sample stream |
| DND follows detection, not the schedule | `zen_mode` stayed `0` while awake inside an open window, became `2` on the heartbeat that reported `asleep=true`, and returned to `0` when the session stopped |
| Heartbeat deferral (Doze) | `origWhen 11:16:23` delivered `11:17:06`, a later firing ~9 min late — hence the 10–20 min DND lag |
| Vendor sleep sensors | `mobvoi_sleep` (33171123) reports state `6` awake, `0`/`99` transient; every change lands in `sleep_trace.txt` |
| Power, measured | control window with the app force-stopped: 71 → 70 % in 9.5 min (≈6 %/h with adb + Wi-Fi up); with tracking running: 74 → 72 % in 14.4 min (≈8 %/h) — inside the noise of the watch's own idle drain in that state |
| Delivery (earlier build) | `SleepSender: … sent to Yura: 38564` → `SleepRepository: Stored session …, 2 total` on the Android 15 phone |
| Alarm auto start/stop (earlier build) | `ScheduleReceiver: Received …ALARM_START` → `Tracking started (auto=true)`; the STOP alarm ended the session and DND restored to filter `1` |
| Charging block (earlier build) | `plugged=1, status=3` → the service refused to start; `ACTION_POWER_CONNECTED` finished a running session |
| Silent mode switch/restore (earlier build) | ringer `NORMAL → VIBRATE → NORMAL` driven by its own window; the app refuses to claim a mode it did not set |
| Schedule sync (earlier build) | phone → watch `Schedule received from the phone`; watch → phone `Schedule synced` |

Rows marked *earlier build* were verified before the sensor redesign and still hold for the parts
they cover (scheduling, charging, delivery, ringer). A full night on the current build is the next
measurement: `sleep_trace.txt` records the battery every 30 minutes, so the overnight number comes
from the watch itself rather than from an adb-polluted window.

## Verified on real devices (2026-12-12)

| What | Result |
|---|---|
| Alarm auto start | window opened 07:30 → `07:31:17 Tracking started (auto=true), accelerometer=true, heartRate=true`, `battery=37%` in the trace |
| Sleep confirmed without a full sample stream | `08:12:05 detected asleep=true`, `asleep so far 480s`, heartbeat `epochs=17` |
| One stir does not end the night | injected trigger `08:13:59` → no state change, service still foreground |
| Second trigger finishes the session | `08:15:49 sleep finished by wake-up, slept 13 min` → `stop reason=сон завершено`; DND restored |
| Cooldown instead of an instant restart | scheduler logged `Auto start in 19 min after a wake-up`, `ALARM_START origWhen=08:55:24` while the clock was `08:36:41`, and **no** new session started |
| Live state reaches the phone | `BleBridge: Watch state: asleep=false minutes=0` on connect and on session start; phone `live_state.xml` updated in the same minute |
| Phone bridge start denial | `ForegroundServiceStartNotAllowedException: startForegroundService() not allowed … BleBridgeService` → fixed with the alarm keep-alive + `BOOT_COMPLETED` receiver |
| Schedule restored after the test | `Next start in 744 min`, `sleep_schedule.xml` = 21:00→08:00, silent 21:00→09:00, no session running |
| Notification status line | `🔋 75% · 🔗 Синхронізовано · ⏸ Не відслідковується`; with the watch bridge stopped it became `📴 Немає зв'язку` and the charge was still the last reported one |
| Pulse without a permission | `SensorService: Tried enabling a sensor (psp_hr Wakeup) without holding android.permission.BODY_SENSORS`, in the app `Heart-rate window opened: registered=false`; after `pm grant` on both permissions — `registered=true, wakeup=true` |
| An alarm that survives Doze | `dumpsys alarm` → `tag=*walarm*:.../.wear.ble.StatusRefreshReceiver`, `device_idle=--`, `+29m35s` to the next firing |
| Charge that stays fresh | phone showed `⚡ 100%` while the watch really had 96%; after the fix the first connect published `🔋 94%` with no bolt, `dumpsys battery set level 88` went out as `Status published after the throttle: 88%` and the phone showed `🔋 88%`, `dumpsys battery reset` brought back `🔋 94%` |
| Stale state after a watch restart | the phone kept showing "tracking" for a session that had ended; the bridge now re-publishes the live truth on connect, and the row flipped to `⏸` with a fresh `🔋 83%` |
| Notification wake action | the action intent reached the service (`Asked the watch to finish the session`), the queued `WakeRequest` was delivered on reconnect and the watch logged `Wake requested, but no session is running` — correct, the watch was charging |
| Delete one record | trash icon → `Delete this record?` → Cancel kept 8 records, Delete left 7 |
| Charging icon | watch on the charger → `⚡ 98% · 🔗 Synced · ⏸ Idle`; off the charger it returned to `🔋` |
| Schedule over the bridge, watch → phone | `Schedule applied from the watch: 21:00-08:00` on the phone, `sleep_schedule_cache.xml` updated in the same second |
| Schedule over the bridge, phone → watch | phone `Sent the phone schedule: 21:00-08:00`, watch `Ignoring an older schedule from the phone` (its own stamp was fresher); the rule lives in `ScheduleStamp.shouldApply` with four unit tests |
| Clear all history | `Delete every sleep record?` with the count → Cancel kept 7, Delete left 0 (`Cleared the sleep history: 7 record(s)`); the file was then restored from a host copy and the list came back with 8 |

## Known defects fixed during verification

- **A finished night restarted five seconds later.** The wake-up path called
  `scheduleRecheck()`, but the schedule decision itself was taken again immediately (a service start, a
  heartbeat, the UI) and the window was still open, so a brand-new session began at `08:15:55` — six
  seconds after the previous one ended. A finish now writes a cooldown (`StopState.suppressAutoStartUntil`,
  20 minutes) that the scheduler honours before it considers a start, and the cooldown, unlike the
  manual-stop marker, does not block the rest of the window.
- **The phone bridge never ran when its process was created in the background.** Android 12+ refuses a
  foreground-service start from a background process start, and nothing on the phone retried, so the
  watch advertised to nobody and a night stayed in its outbox. The bridge is now re-armed by a
  self-rescheduling 15-minute alarm and by `BOOT_COMPLETED`.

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

- **A night without pulse and without stirrings was a revoked permission, not the detector.** After the
  package rename `BODY_SENSORS` and `ACTIVITY_RECOGNITION` were never granted again: the sensors exist, so
  `hasHeartRate=true`, yet `registerListener` returned `false`, every PPG window closed with `0 beats` and
  the significant-motion trigger never armed — nine hours recorded `wakeCount=0`. A session now writes
  `missingPerms=...` into the trace, and a failed registration is logged with the permission it needs.
- **The charge froze because neither a coroutine nor a broadcast runs in Doze.** `delay()` counts uptime,
  not wall time, and `ACTION_BATTERY_CHANGED` does not wake the CPU either; the phone showed a twenty-minute
  old value under the word "synced". The watch now has a `setAndAllowWhileIdle` alarm every 30 minutes (the
  one timer Android honours while idle) and the phone prints the reading time: `🔋 39% · as of 08:56`. The
  phrasing decision lives in `BridgeStatus` with seven unit tests.

## Localisation

| File | Language |
|---|---|
| `*/src/main/res/values/strings.xml` | English (default) |
| `*/src/main/res/values-uk/strings.xml` | Ukrainian |

Code comments, log messages and the README are English; Ukrainian lives only in `values-uk` and
[README.uk.md](README.uk.md).

## License

MIT — see [LICENSE](LICENSE). Copyright (c) 2026 WildeRNS.
