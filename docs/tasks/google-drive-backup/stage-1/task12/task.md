# Stage 1 / Task 12 — Dataset-bound definitions into the scope

Blocks: stage 2. Blocked by: task10, task11.

## Goal

Nothing dataset-bound remains a global singleton; the task9 bridge is removed.

## Changes

- Move into the dataset scope: every repository, `MonedaPrincipalRepository`,
  `LocalDataBootstrapper`, `SeedLocalizer`, seed providers that read the database, the export source,
  and `seedDefaultCuenta`/`maxStoredChangeStamp` wiring. Remove the global
  `single<TallybookDatabase>` bridge.
- `LocalDataBootstrapper.initialMoneda` reads the legacy DataStore value only when the declared
  `Dataset` is `Guest`; other datasets use the region default.
- App-level stays: dispatchers, clocks, `ChangeClock`, DataStores, `AppPreferencesRepository` (device
  preferences), `InstallationIdRepository`, account link, Google client, reporting, locale, voice,
  `ActiveDatasetController`, `RetainedDatasetRepository`, `AppStartupViewModel`,
  `AppDisplayViewModel`.
- Grep: no `get<…Repository>()` or `koinInject` of a dataset-bound type outside the scope.
- Tests: scope test — every dataset-bound definition resolves inside a scope and fails from the root;
  a Google `Dataset` scope gets the region currency, the guest scope the legacy one.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`;
final stage-1 Xiaomi smoke ([tasks.md](../tasks.md#exit)).

## As built

- `repositoryModule` now declares every repository, `MonedaPrincipalRepository`, `SeedLocalizer`,
  `LocalDataBootstrapper` and `MovimientoExportSource` as `scoped` in `datasetScopeQualifier`; the
  `databaseModule` bridge and `ActiveDatasetController.currentScope()` (its only user) are gone.
- `CategorySeedProvider` and `CuentaSeedProvider` read no database and stay global, so tests keep
  swapping their resource lookup once.
- `LocalDataBootstrapper` reads and removes the legacy DataStore currency only when the scope's
  `Dataset` is `Guest`. `MonedaPrincipalRepository` no longer needs `DeferredDataFailureReporter`: it
  lives below the root graph that holds the reporter.
- `App.kt` resolves `SeedLocalizer` with `koinInject(scope = LocalDatasetScope.current)`.
- `DatasetBoundDefinitionsTest` (plain JVM, one database file per dataset) covers resolution inside
  the scope, failure from the root and the guest/Google currency rule.
