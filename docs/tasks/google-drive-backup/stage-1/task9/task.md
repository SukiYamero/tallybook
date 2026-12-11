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
  Attach race (from task8): the controller's close wait sees only attached shells, so a shell that
  composed but has not run its `DisposableEffect` yet would be closed under. Render the session
  content only while `active` is `Open` for this key, and attach before anything resolves from the
  scope (e.g. attach in a `remember(key)` during composition and release in `onDispose`); a test
  covers close requested in the same frame the shell first composes.
- Controller API as built in task8: `open`, `bumpEpoch`, `close`, `attachShell`, `releaseShell`,
  `currentScope()`, `active: StateFlow<ActiveDataset>`; `LocalDataBootstrapper.initialize()` already
  prepares the `ChangeClock`.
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

## As built

- `attachShell(key)` returns `Boolean`: it counts first and then checks that the key is the `Open`
  session, so a close that already published `Closing` either sees the count or the shell is refused
  (a refused attach leaves nothing to release). `DatasetSessionShell` attaches in a `RememberObserver`
  during composition, before anything resolves from the scope; the observer releases on forget or
  abandon.
- `AppDisplayViewModel` takes `Lazy<CategoriaRepository>` and the locale localization effect runs inside
  the shell: global repositories resolve their database from the scope being opened, so none may be
  created before `open`.
- `AppStartupViewModel` reuses an already open guest session (a new Activity over a live process) and
  derives `Ready(sessionKey)` from `controller.active`, so a bump re-keys the shell.
- Bridge to remove in task12: `databaseModule`'s `single<TallybookDatabase>` resolving
  `ActiveDatasetController.currentScope()`.
