# Stage 1 / Task 9 — Startup through the controller and the session-scoped shell

Blocks: task10, task11. Blocked by: task5, task8.

## Goal

The app opens the guest dataset through `ActiveDatasetController` and renders the shell inside the
session, with everything else still global. From here on a switch or epoch bump disposes every screen,
ViewModel store, draft and Undo of the old session.

## Context

- `AppStartupViewModel` bootstraps, then observes the account link (`Initializing` → `Onboarding` |
  `Ready` | `Error`); `App.kt` renders `TallybookNavHost` for `Ready`.
- Primary navigation already nests per-entry stores (`PrimaryEntries.kt`:
  `rememberViewModelStoreProvider` + `ViewModelStoreNavEntryDecorator`), and
  `ManageMovimientoOwner.kt` shows `rememberViewModelStoreOwner`, which clears on dispose. Nested owners
  use the current `LocalViewModelStoreOwner` as parent.
- `HistoryViewModel`, `SearchViewModel`, `StatisticsViewModel` take a `SavedStateHandle`.

## Changes

- Session scope (`di/DatasetScope.kt`): declares `TallybookDatabase` (driver from
  `DatabaseDriverFactory.createDriver(dataset)`, `onClose` closes it). Transitional bridge, removed in
  task12: the global `single<TallybookDatabase>` resolves `controller.currentScope().get()` (the scope
  being opened is visible to the bootstrapper that `open` runs). In stage 1 only the guest exists and
  it is never closed while the app runs, so global repositories created once keep a valid database.
- `AppStartupViewModel`: observe the link; select `Dataset.Guest`; `controller.open(...)` (which runs
  the bootstrapper); states `Initializing`, `Onboarding`, `Ready(sessionKey)`, `Error` (Retry re-runs
  open).
- `core/ui/dataset/LocalDatasetScope.kt`: `staticCompositionLocalOf<Scope>` with an error default.
- `App.kt`, for `Ready(key)`: `key(key) { val owner = rememberViewModelStoreOwner(...);
  DisposableEffect(key) { controller.attachShell(key); onDispose { controller.releaseShell(key) } };
  CompositionLocalProvider(LocalViewModelStoreOwner provides owner, LocalDatasetScope provides
  session.scope) { TallybookNavHost(...) } }`. `Closing`/`None` render the loading state.
- Move any back stack or `rememberSaveable` route state holding entity IDs (check `PrimaryNavigator`)
  inside `key(sessionKey)`.
- A `LifecycleResumeEffect` and a `LifecycleEventEffect(ON_STOP)` in the shell call
  `session.onForeground()` / `session.onBackground()` (no-ops until stage 2).
- Tests: startup states and retry; a Compose host test (or ViewModel-store test) proving that after
  `bumpEpoch` a session ViewModel is cleared and its `SavedStateHandle` value is gone.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
Xiaomi (confirm the single device first): install over the existing app; run the stage-1 smoke in
[tasks.md](../tasks.md#exit) including rotation with a draft open; `tallybook.db` unchanged, no
`no_backup/tallybook-*.db` yet.
