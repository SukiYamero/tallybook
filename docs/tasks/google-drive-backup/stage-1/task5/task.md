# Stage 1 / Task 5 — Currency out of the device preferences

Blocks: task9. Blocked by: task3, task4.

## Goal

`AppPreferences` holds only device preferences (theme, language, error reports); the bridge and the
legacy DataStore key go away.

## Changes

- Remove `AppPreferences.monedaPrincipal`, `AppPreferencesRepository.setMonedaPrincipal`, the task2
  bridge and `AppPreferencesState.Uninitialized` (device preferences always have defaults); adjust
  `AppDisplayViewModel` and `ErrorReporting` readers.
- Keep one internal `legacyMonedaPrincipal(): Moneda?` read for the bootstrapper migration, plus
  `removeLegacyMonedaPrincipal()`: after a successful `monedaPrincipal.initialize`, the bootstrapper
  removes the key; a failure is reported, does not fail startup, and is retried on the next bootstrap.
  A guest dataset recreated later (after a move or erasure) therefore never inherits an old currency.
- Grep confirms no remaining reader of the currency outside `MonedaPrincipalRepository`.
- Tests: bootstrapper removal success/failure/retry; `AppPreferencesRepositoryTest` updated.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
