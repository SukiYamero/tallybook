# Stage 1 / Task 2 — SQL becomes the currency's source of truth (bridge)

Blocks: task3, task4. Blocked by: task1.

## Goal

The currency lives in SQL from this task on, while every existing consumer keeps working unchanged
through `AppPreferencesRepository`, so the app stays consistent between the consumer batches.

## Context

- `AppPreferencesRepositoryImpl` today stores `moneda_principal` in the APP DataStore next to theme,
  locale and the error-report switch; `LocalDataBootstrapper.initialize()` calls
  `preferencesRepository.initialize(monedaForRegion(region))` and `seedPrimaryCash` reads the
  DataStore value.

## Changes

- `LocalDataBootstrapper` takes `monedaPrincipal: MonedaPrincipalRepository` and
  `initialMoneda: suspend () -> Moneda`; it runs `monedaPrincipal.initialize(initialMoneda)` first and
  `seedPrimaryCash` reads the SQL value. DI: `initialMoneda = { legacy DataStore value ?:
  monedaForRegion(region) }` (task12 limits the legacy part to the guest dataset).
- Bridge in `AppPreferencesRepositoryImpl`: `preferences` combines the DataStore device preferences
  with `MonedaPrincipalRepository.monedaPrincipal` for the `monedaPrincipal` field, and
  `setMonedaPrincipal` delegates to `MonedaPrincipalRepository.set`. The DataStore key is no longer
  written (still read once, by the migration). `initialize(…)` on this repository becomes a no-op for
  the currency. Removed in task5.
- Tests: bootstrapper (legacy value → SQL; no legacy → region; existing row untouched); bridge
  (preferences emit the SQL value; set writes SQL with a stamp; a DataStore-only change no longer
  changes the currency).

## Checks

Full `:shared:testAndroidHostTest`, detekt, ktfmtCheck, `:androidApp:assembleDebug`,
`:shared:compileKotlinIosArm64`. The app is installable and behaves as before.
