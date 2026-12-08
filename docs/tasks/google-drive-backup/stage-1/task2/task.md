# Stage 1 / Task 2 — SQL becomes the only source of the primary currency

Blocks: task6. Blocked by: task1.

## Goal

Every reader and writer of the primary currency uses `MonedaPrincipalRepository`; the APP DataStore
keeps only device preferences (theme, language, error reports).

## Context

- Today `AppPreferencesRepositoryImpl` stores `moneda_principal` with theme, locale and the
  error-report switch; `AppPreferencesState.Uninitialized` exists only because the currency may be
  missing; `LocalDataBootstrapper.initialize()` calls `preferencesRepository.initialize(region default)`
  before seeding categories and the default cash cuenta.
- Consumers (12 ViewModels + 1 screen): `AccountsViewModel`, `BudgetsViewModel`,
  `CategoriesViewModel`, `HistoryViewModel`, `HomeViewModel`, `AddMovimientoViewModel`,
  `ProfileViewModel` + `ProfileScreen`, `SearchViewModel` + `SearchObservation`,
  `StatisticsViewModel`, `TagsViewModel`, `ManageTransferenciaViewModel`,
  `RecentTransferenciasViewModel`; about 29 test files fake the preferences repository.

## Changes

- `LocalDataBootstrapper` takes `monedaPrincipal: MonedaPrincipalRepository` and
  `initialMoneda: suspend () -> Moneda`; it runs `monedaPrincipal.initialize(initialMoneda)` before
  seeding, and `seedPrimaryCash` reads the SQL value. DI provides
  `initialMoneda = { legacy DataStore value ?: monedaForRegion(region) }` (task6 makes the legacy part
  guest-only).
- After a successful `initialize`, the bootstrapper asks `AppPreferencesRepository` to remove the
  legacy key (`removeLegacyMonedaPrincipal()`, retried on later bootstraps until it succeeds; a failure
  does not fail startup).
- `AppPreferences` loses `monedaPrincipal`; `AppPreferencesState` loses `Uninitialized` (device
  preferences always have defaults) — adjust `AppDisplayViewModel` and `ErrorReporting` readers.
- Each consumer reads/writes `MonedaPrincipalRepository`, keeping its current loading/error handling;
  no screen restructuring.
- Tests: update fakes; bootstrapper tests for "legacy value migrated and removed", "no legacy → region",
  "row exists → untouched", "removal failure does not fail startup"; Profile writes through the new
  repository.

## Checks

Full `:shared:testAndroidHostTest` (many ViewModels change), detekt, ktfmtCheck,
`:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. Xiaomi: the upgraded install keeps its
primary currency and changing it still works (can be batched into task7's smoke if the device is busy).
