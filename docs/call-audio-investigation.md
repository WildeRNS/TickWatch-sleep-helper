# Call audio routing: investigation log

Why this document exists: "answer on the phone → sound in the phone, answer on the watch → sound on
the watch" is the last unbuilt feature, and it has been attempted several times. Every attempt below
is recorded with the evidence that closed it, so nobody repeats a dead end. All of this was measured
on a Mi 9 Lite running LineageOS 22.2 (Android 15) paired with a TicWatch Pro 5.

## How the decision actually works

Telecom asks `BluetoothRouteManager#isWatch(BluetoothDevice)` whether the active Bluetooth device is
a watch:

- `true` → the call stays on the phone until the watch itself requests audio, so the answer location
  decides the route;
- `false` → the device is treated as an ordinary headset and all call audio goes to it as soon as it
  is the active HFP device, no matter where the call was answered.

On this firmware `isWatch()` answers `false` for the TicWatch, and that single verdict is the bug.

`isWatch()` returns `true` for a device whose Bluetooth class is `0x0740`
(`WEARABLE_WRIST_WATCH`), or whose `METADATA_DEVICE_TYPE` is `watch`. Nothing else is consulted.

## Attempts, and why each one is closed

| Attempt | Evidence | Verdict |
| --- | --- | --- |
| Patch `DevClass` in the Bluetooth database | Stack rewrites the value from the device's own class-of-device on every connect (`1856` → `7936`) | Closed |
| Write `METADATA_DEVICE_TYPE=watch` (correct BLOB `x'7761746368'`, no trailing NUL) | `dumpsys bluetooth_manager` shows `device_type=watch`, Telecom still logs `Routing to a non-watch device` | Closed |
| Enable the metadata API with `device_config` / `persist.device_config.aconfig_flags...` | `com.android.bluetooth.flags.support_metadata_device_types_apis` is read-only: `device_config put` keeps the old value, the property is ignored | Closed |
| In-app `CallAudioGuard` that forces the route after the call is answered | Runs only while the app is in front; on a locked phone it never got control, and `AudioManager.setCommunicationDevice` loses to the app owning `MODE_IN_CALL` | Closed |
| Hook `isWatch()` with an Xposed module (JingMatrix Vector 2.2) | Vector injects its framework into `system_server` and maps modules, but the module APK never appears in `/proc/<system_server>/maps`; no log line, no error, four attempts (2 zygote restarts, 2 full reboots) | Closed |
| Official LSPosed | Latest release is v1.9.2 (October 2023), supports Android 8.1–14 only | Closed |
| Patch `services.jar` | All three `classes*.dex` contain no `BluetoothRouteManager` | Closed |
| Patch `Telecom.apk` | Contains the class, but the APK has preopt `Telecom.odex`/`Telecom.vdex` and PackageManager rejects a modified system APK whose signature no longer matches | Closed |
| Rewrite `bluetooth.device.class_of_device` on the watch | Watch reports `10,7,4` (service, major=7 Wearable, minor=4, not 16 = wrist-watch), `setprop` is refused to `shell` by SELinux, the watch is not rooted, and the vendor stack advertises `0x1F00` regardless | Closed |

Useful side facts: `BluetoothRouteManager` ships in `/system/priv-app/Telecom/Telecom.apk` and that
APK is loaded into **system_server**, not into `com.android.phone`, so any hook needs the system
server scope.

## Decision

No automatic solution exists on this firmware without a working in-process Java hook in
`system_server`. The chosen behaviour is therefore manual and risk-free: keep stock Bluetooth, and
use the audio-route button in the in-call UI when the call must stay on the phone.

Deliberately rejected alternatives:

- **Disable the HFP profile for the watch** — call audio then never leaves the phone, but calls
  started or answered on the watch lose audio entirely.
- **Keep experimenting with Xposed forks** — every cycle requires reboots and has already
  destabilised the phone once (see below), with no evidence the system server hook can work here.

## Environment warning discovered during this work

A Magisk cache-cleaner module (`Cachesuke`, 300 s interval) coincided with the disappearance of
`/data/system/overlays`. Without that directory OverlayManager logs `failed to create fabricated
overlay`, theme and gesture navigation fall back to defaults, `navigation_mode` resets to `0`, and GMS
crash-loops on `Cannot modify resource loaders of ResourcesImpl`. Repair: recreate the directory as
`system:system 0771` with context `u:object_r:system_data_file:s0`, then reboot. The module stays
disabled on this phone.

## If this is ever reopened

Start by proving the framework can hook `system_server` at all — install it, enable a module that
only logs, and check `grep <package> /proc/$(pidof system_server)/maps` plus the framework's own log.
Do that before writing any routing logic, and disable other Zygisk modules while testing.
