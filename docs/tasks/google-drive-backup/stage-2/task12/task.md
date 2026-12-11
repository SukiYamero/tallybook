# Stage 2 / Task 12 — `NetworkMonitor`

Blocks: task18. Blocked by: stage 1.

## Goal

A connectivity hint the coordinator uses to retry pending backups when the network comes back.

## Files

- `core/data/platform/NetworkMonitor.kt`: `interface NetworkMonitor { val available: Flow<Boolean> }`
  (hint only; a Google response is the proof).
- `androidMain` `AndroidNetworkMonitor`: `callbackFlow` over
  `ConnectivityManager.registerDefaultNetworkCallback` (`onAvailable`/`onLost`/capabilities with
  `NET_CAPABILITY_VALIDATED`), unregistered in `awaitClose`; `distinctUntilChanged`. Add
  `ACCESS_NETWORK_STATE` to the manifest if missing.
- `iosMain`: a monitor that emits `true` (iOS has no Google datasets yet).
- Platform Koin bindings (app-level).
- Tests: the pure mapping from callback events to the emitted state; unregister on cancellation with a
  fake registrar seam.

## Checks

detekt, ktfmtCheck, targeted tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
