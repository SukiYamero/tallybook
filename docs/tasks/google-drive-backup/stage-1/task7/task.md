# Stage 1 / Task 7 — Startup and session-scoped shell

Blocks: stage 2. Blocked by: task6.

## Goal

The app opens the guest dataset through the controller and renders the shell inside the session, so a
later switch or epoch bump disposes every screen, ViewModel, draft and Undo of the old session.

## Context

- `AppStartupViewModel` today bootstraps, then observes the account link (`Initializing` →
  `Onboarding` | `Ready` | `Error`). `App.kt` renders `TallybookNavHost` for `Ready`.
- Primary navigation already uses `rememberViewModelStoreProvider` + `ViewModelStoreNavEntryDecorator`
  (`PrimaryEntries.kt`), and `ManageMovimientoOwner.kt` builds a nested owner with
  `rememberViewModelStoreOwner` that clears on dispose. Nested owners use the current
  `LocalViewModelStoreOwner` as parent.
- `HistoryViewModel`, `SearchViewModel` and `StatisticsViewModel` take a `SavedStateHandle`; saved
  filter state must not cross sessions.

## Changes

- `AppStartupViewModel`: observe the account link; select the dataset (stage 1: always
  `Dataset.Guest`); `controller.open(dataset)`; states `Initializing`, `Onboarding`,
  `Ready(sessionKey)`, `Error` (Retry re-runs open). Bootstrap now happens inside `open`.
- `App.kt`: for `Ready(key)`, `key(key) { val owner = rememberViewModelStoreOwner(...);
  CompositionLocalProvider(LocalViewModelStoreOwner provides owner, LocalDatasetScope provides
  session.scope) { Shell } }` with `DisposableEffect(key) { controller.onShellAttached(key);
  onDispose { controller.onShellReleased(key) } }`. `Closing` renders the loading state.
- Shell-level `LaunchedEffect(appLocale, key)` runs the scoped `SeedLocalizer` (replaces the old
  `AppDisplayViewModel.onLocaleApplied`), and a `LifecycleResumeEffect` hook
  `session.onForeground()` (no-op until stage 2).
- Check where `PrimaryNavigator` state and any `rememberSaveable` route IDs live; they must be inside
  `key(sessionKey)`.
- Tests: startup selection and retry; a Compose host test (or ViewModel-store test) proving a
  session ViewModel is cleared and its `SavedStateHandle` value is gone after an epoch bump.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
Xiaomi (confirm the single device first): install over the existing app and run the stage-1 smoke in
[tasks.md](../tasks.md#exit); confirm `tallybook.db` is unchanged and no `no_backup/tallybook-*.db`
exists yet.
