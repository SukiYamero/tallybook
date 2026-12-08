# Stage 1 — Dataset boundary

Objective: make "which dataset is open" an explicit, owned, switchable thing before anything is
uploaded. The user-visible app is unchanged at the end of this stage: only the guest dataset exists,
and it is today's `tallybook.db`. Architecture and rules: [README](../README.md#architecture).
Execution rules (Sonnet, high effort, one task per subagent, checkpoints):
[README](../README.md#execution-rules).

| Task | Unit | Blocked by |
| --- | --- | --- |
| [task1](task1/task.md) | `dataset_preference` table, migration 13→14, `MonedaPrincipalRepository` (tested, not yet wired), revision coverage | — |
| [task2](task2/task.md) | Make SQL the currency's only source: bootstrap initialization with the legacy migration, the 12 ViewModels, `ProfileScreen` and their tests; currency removed from `AppPreferences` | task1 |
| [task3](task3/task.md) | `DatasetId`, sealed `Dataset`, `RetainedDatasetRepository` (+ `guestPendingErase`) | — |
| [task4](task4/task.md) | `DatabaseDriverFactory` per dataset (Android `noBackupDirectory`, iOS guest-only), `deleteDatabase` | task3 |
| [task5](task5/task.md) | `DatasetSession` + `ActiveDatasetController` (two-phase close), no app wiring | task3, task4 |
| [task6](task6/task.md) | Dataset Koin scope: move dataset-bound definitions and shell ViewModels, `LocalDatasetScope`, `koinViewModel(scope = …)` call sites, `AppDisplayViewModel` reduced | task2, task5 |
| [task7](task7/task.md) | Startup and shell wiring: `AppStartupViewModel` through the controller, `key(sessionKey)` + `rememberViewModelStoreOwner`, close acknowledgement, seed-localization effect; device smoke | task6 |

Waves: A = task1, task3 (parallel; disjoint files) · B = task2, task4 (parallel) · C = task5 ·
D = task6 · E = task7. Shared files have one owner per wave: `di/RepositoryModule.kt` and
`di/ViewModelModule.kt` are edited by task1 (one binding), task2 (wiring of the switched consumers)
and then rewritten by task6; never two at once.

## Exit

- Host tests: moneda change stamps and bumps the revision; legacy value migrates once and only into
  the guest dataset; two datasets opened in sequence never see each other's rows; closing a session
  waits for the shell, cancels its jobs and closes the driver; a late write after close fails without
  touching the next dataset; session ViewModels and their saved filter state are cleared on switch.
- `./gradlew detekt ktfmtCheck`, `:shared:testAndroidHostTest`, `:androidApp:assembleDebug`,
  `:shared:compileKotlinIosArm64`.
- Xiaomi smoke on the existing install upgraded in place: data, primary currency, Home, History,
  Search, Statistics, Profile, add/edit/delete + Undo and onboarding (cleared install) behave as before.
- Sonnet boundary review of the stage diff, findings resolved; then the parent session's review.
