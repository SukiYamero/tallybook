# Stage 4 / Task 20 — `DeviceModel`: the name of this device (Android and iOS)

Blocks: task25. Blocked by: task19 (it owns `sanitizeDeviceName`). Redesign: [erasure-redesign.md](../erasure-redesign.md#11-devicemodel).

## Goal

The app can say which device it runs on, in a short, sanitized, never-logged string, so the erase marker can carry it and the
other devices can name it in their notice. Nothing uses it yet.

## Context

- Pattern to follow: `NetworkMonitor` in `commonMain` with `internal expect val networkMonitorModule: Module` and its
  `actual` in `androidMain` and `iosMain` (`di/NetworkMonitorModule*.kt`).
- minSdk 31, so `Settings.Global.DEVICE_NAME` (the name in Settings → About phone) is a public constant and reading it needs
  no permission.
- The privacy rule: the name is shown only to the account's other devices through the account's own hidden Drive; it is never
  written to a log, a report, telemetry or a `toString`.

## Behavior

- `core/data/platform/DeviceModel.kt` (commonMain): `interface DeviceModel { fun name(): String? }`. Each implementation
  returns the result of task19's `sanitizeDeviceName`, so the marker writer and the notice never sanitize again.
- Android actual (`DeviceModel.android.kt`): read `Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME)`;
  a blank, `null` or thrown (`SecurityException`) result falls back to `Build.MANUFACTURER + " " + Build.MODEL` (the
  manufacturer is not repeated when the model already starts with it, case-insensitively: "Xiaomi Xiaomi 14" is wrong);
  sanitize; a blank result is `null`. The `ContentResolver` comes from `androidContext()`.
- iOS actual (`DeviceModel.ios.kt`): `UIDevice.currentDevice.model` ("iPhone", "iPad"), sanitized. The user-assigned name is
  not read (it needs an entitlement since iOS 16).
- `deviceModelModule` (`expect`/`actual`, one `single<DeviceModel>`), added to `AppModules` by the orchestrator.
- No call site and no UI.

## Tests

- commonTest/androidHostTest with a fake `ContentResolver` source behind a constructor seam (`AndroidDeviceModel(readName:
  () -> String?, manufacturer: String, model: String)`): the setting wins; blank, `null` and a throwing read fall back; the
  duplicate-manufacturer rule; names of 40, 41 and a multi-byte 100-byte-plus length are cut; control characters removed; a
  blank result is `null`.
- A privacy assertion: `toString` of the implementations contains no name.
- `:shared:compileKotlinIosArm64` and the iOS test-source compile (the iOS actual is only compiled, not run).

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. Device (with task25's exit
step 1): the name on the Xiaomi and on the tablet matches About phone.
