# Stage 1 / Task 10 — Shell ViewModels in the session scope

Blocks: task12. Blocked by: task9. Parallel with task11 (disjoint files).

## Goal

Every shell ViewModel is declared in the session scope and resolved from it, while repositories are
still global (scope resolution falls back to the root), so the app stays runnable.

## Context

- `di/ViewModelModule.kt` declares ~20 `viewModel {}`; about 17 route files call `koinViewModel()`.
- Koin 4.2.2: `koinViewModel(…, scope: Scope = currentKoinScope(), …)` is stable; the `KoinScope`
  composables are `@KoinExperimentalAPI` (architecture review, javap). Confirm in the resolved sources.

## Changes

- Move the shell's `viewModel {}` declarations into the dataset scope in `di/DatasetScope.kt`.
  `AppStartupViewModel` and `AppDisplayViewModel` stay global.
- Every shell route resolves `koinViewModel(scope = LocalDatasetScope.current)` (keys and
  `parametersOf` unchanged).
- `RepositoryModulesTest` (or a new `DatasetScopeTest`): each scoped ViewModel resolves inside a
  created scope with a declared `Dataset` and does not resolve from the root.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`;
quick Xiaomi pass over each primary destination and one secondary screen per feature.

## As built

- Scoped: every shell ViewModel, including `DriveProbeViewModel`, `ManagementFeedbackViewModel` and
  the quick-create `QuickCategoryViewModel`/`QuickCuentaViewModel`. Global: `AppStartupViewModel`,
  `AppDisplayViewModel` and `OnboardingViewModel` (its route also renders before any session opens,
  where `LocalDatasetScope` has no value; it only needs the account link).
- `koinViewModel(…, scope = LocalDatasetScope.current)` and `ScopeDSL.viewModel` (both in
  `org.koin.core.module.dsl`) confirmed by `javap` on Koin 4.2.2.
- `DatasetScopeTest` opens the guest through the controller and resolves each scoped ViewModel in
  that scope (it must not resolve from the root). Host harnesses that build a `koinApplication`
  now include `datasetScopeModule` and provide `LocalDatasetScope` (`KoinDatasetContext`) or resolve
  with `testDatasetScope()`.
