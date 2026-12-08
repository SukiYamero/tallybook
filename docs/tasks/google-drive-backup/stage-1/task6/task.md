# Stage 1 / Task 6 — Dataset Koin scope and ViewModel resolution

Blocks: task7. Blocked by: task2, task5.

## Goal

Every dataset-bound object is created inside the session scope and every shell ViewModel resolves its
dependencies from it; nothing dataset-bound remains a global singleton.

## Context

- Today `databaseModule` (`TallybookDatabase` single) and `repositoryModule` (14 repositories,
  bootstrapper, seed providers, export source) are global singles; `viewModelModule` declares ~20
  `viewModel {}`; about 17 route files call `koinViewModel()`; only `App.kt` and `GoogleAccessHost`
  call `koinInject()`.
- `AppDisplayViewModel` takes `CategoriaRepository` + `CategorySeedProvider` to run
  `localizeSeeded` on locale changes: it would fail to resolve once repositories are scoped.
- Koin 4.2.2: `koinViewModel(…, scope: Scope = currentKoinScope(), …)` is stable; the `KoinScope`
  composables are `@KoinExperimentalAPI` (architecture review, javap). Hence our own
  `LocalDatasetScope` and explicit `scope =` at call sites.

## Changes

- `di/DatasetScope.kt`: `scope(named("DatasetScope")) { … }` holding the database (with `onClose`
  closing the driver, created from the declared `Dataset` through `DatabaseDriverFactory`), every
  repository, `MonedaPrincipalRepository`, `LocalDataBootstrapper` (its `initialMoneda` reads the
  legacy DataStore value only for `Dataset.Guest`), seed providers that read the database, export
  source, and the shell's `viewModel {}` declarations.
- App-level (global) stays: dispatchers, clocks, `ChangeClock`, DataStores, `AppPreferencesRepository`
  (device preferences only), `InstallationIdRepository`, account link, Google client, reporting,
  locale, voice, `ActiveDatasetController`, `AppStartupViewModel`, `AppDisplayViewModel`.
- `core/ui/dataset/LocalDatasetScope.kt`: `staticCompositionLocalOf<Scope>` with an error default;
  every shell route resolves `koinViewModel(scope = LocalDatasetScope.current)`.
- `AppDisplayViewModel` keeps only display settings; `localizeSeeded` moves to a session-level effect
  wired in task7 (expose it as a small scoped `SeedLocalizer`).
- `RepositoryModulesTest`: every scoped definition resolves inside a created scope with a declared
  `Dataset`; none resolves from the root; `verify()` style checks where the repo already uses them.

## Checks

Full `:shared:testAndroidHostTest`, detekt, ktfmtCheck, `:androidApp:assembleDebug`,
`:shared:compileKotlinIosArm64`. The app is not runnable until task7 wires the shell; keep both tasks
on the same branch and do not install between them.
