# Stage 1 / Task 3 — Currency consumers, batch 1

Blocks: task5. Blocked by: task2. Runs in the same wave as task4 (disjoint files; the
`di/ViewModelModule.kt` wiring edit is sequenced: task3 first).

## Goal

These ViewModels read the primary currency from `MonedaPrincipalRepository` instead of
`AppPreferencesRepository`: `HomeViewModel`, `HistoryViewModel`, `SearchViewModel` +
`SearchObservation`, `StatisticsViewModel`, `AddMovimientoViewModel`, `AccountsViewModel`.

## Rules

- Keep each ViewModel's existing loading/error handling and state shape; a missing (`null`) currency
  maps to the same state the old `Uninitialized` produced. No screen restructuring.
- Update their tests' fakes (a shared `FakeMonedaPrincipalRepository` in the test sources, created here
  and reused by task4) and their DI wiring.
- A ViewModel that also needs device preferences keeps `AppPreferencesRepository` for those only.

## Checks

The six ViewModels' tests, then the full host suite; detekt, ktfmtCheck, `:androidApp:assembleDebug`,
`:shared:compileKotlinIosArm64`.
