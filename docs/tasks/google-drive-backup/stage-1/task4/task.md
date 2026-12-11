# Stage 1 / Task 4 — Currency consumers, batch 2

Blocks: task5. Blocked by: task2 (and task3 for the shared fake and the `di/ViewModelModule.kt` edit).

## Goal

These read (and Profile writes) the primary currency through `MonedaPrincipalRepository`:
`BudgetsViewModel`, `CategoriesViewModel`, `TagsViewModel`, `ManageTransferenciaViewModel`,
`RecentTransferenciasViewModel`, `ProfileViewModel` + `ProfileScreen` (the currency option writes
through `set`).

## Rules

Same as task3: existing handling and state shapes kept, `null` maps to the old uninitialized state,
fakes from task3 reused, device preferences stay on `AppPreferencesRepository`.

## Checks

These ViewModels' tests, then the full host suite; detekt, ktfmtCheck, `:androidApp:assembleDebug`,
`:shared:compileKotlinIosArm64`. Xiaomi (optional here, mandatory in task9's smoke): change the
currency in Profile and see it in Home and Budgets.
