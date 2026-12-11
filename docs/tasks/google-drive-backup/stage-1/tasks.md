# Stage 1 — Dataset boundary

Objective: make "which dataset is open" an explicit, owned, switchable thing before anything is
uploaded, and prove on the device the Drive behaviors stage 2 builds on. The user-visible app is
unchanged at the end of this stage: only the guest dataset exists, and it is today's `tallybook.db`.
Architecture: [README](../README.md#architecture). Execution rules (Sonnet, high effort, one task per
subagent, checkpoints): [README](../README.md#execution-rules).

Every task ends with an installable, working app (the branch stays bisectable): transitional bridges
are named in the task that adds them and the task that removes them.

| Task | Unit | Blocked by |
| --- | --- | --- |
| [task1](task1/task.md) | `dataset_preference` table, migration 13→14, `MonedaPrincipalRepository`, revision tests (incl. tag-link-only changes) | — |
| [task2](task2/task.md) | Bootstrapper initializes the SQL currency (legacy migration); `AppPreferencesRepository` reads/writes the currency through it (bridge) | task1 |
| [task3](task3/task.md) | Consumers batch 1 read `MonedaPrincipalRepository`: Home, History, Search, Statistics, AddMovimiento, Accounts | task2 |
| [task4](task4/task.md) | Consumers batch 2: Budgets, Categories, Tags, ManageTransferencia, RecentTransferencias, Profile | task2 |
| [task5](task5/task.md) | Remove the currency from `AppPreferences` (bridge, field, `Uninitialized`), legacy key removal | task3, task4 |
| [task6](task6/task.md) | `DatasetId`, sealed `Dataset`, `RetainedDatasetRepository` (+ `guestPendingErase`) | — |
| [task7](task7/task.md) | `DatabaseDriverFactory` per dataset (Android `noBackupDirectory`, iOS guest-only), `deleteDatabase` | task6 |
| [task8](task8/task.md) | `DatasetSession` + `ActiveDatasetController` (two-phase, refcounted close); tests only, not wired | task6, task7 |
| [task9](task9/task.md) | Startup opens the guest through the controller; database in the session scope with a global bridge; shell under `key(sessionKey)` + session `ViewModelStoreOwner` + `LocalDatasetScope` + attach/release | task5, task8 |
| [task10](task10/task.md) | Shell ViewModel declarations into the session scope; `koinViewModel(scope = …)` at the route call sites | task9 |
| [task11](task11/task.md) | `SeedLocalizer` session effect; `AppDisplayViewModel` reduced to display settings | task9 |
| [task12](task12/task.md) | Repositories, bootstrapper and dataset-bound definitions into the scope; bridge removed; guest-only legacy currency | task10, task11 |
| [task13](task13/task.md) | Drive contract probe (debug-only dev tool) run on the Xiaomi: md5/sha256/size on create, 409 retry, `appProperties` query, `clearToken` | — |

Waves (one owner per shared file per wave): A = task1, task6, task13 · B = task2, task7 · C = task3,
task4 (disjoint ViewModels; `di/ViewModelModule.kt` edited by task3 then task4, sequenced) · D = task5,
task8 · E = task9 · F = task10, task11 (disjoint: route files vs `AppDisplayViewModel`/shell effect;
`App.kt` owned by task11) · G = task12.

## Exit

- Host tests: currency change stamps and bumps the revision; adding/removing a tag alone bumps it;
  legacy value migrates once and only into the guest dataset; two datasets opened in sequence never
  see each other's rows; close waits for every attached shell, survives Activity recreation and a
  close with no shell; a late write after close fails without touching the next dataset; session
  ViewModels and their saved filter state are cleared on switch.
- `./gradlew detekt ktfmtCheck`, `:shared:testAndroidHostTest`, `:androidApp:assembleDebug`,
  `:shared:compileKotlinIosArm64`.
- Xiaomi smoke on the existing install upgraded in place: data, primary currency (including a change),
  Home, History, Search, Statistics, Profile, add/edit/delete + Undo, rotation on a screen with a
  draft, and onboarding on a cleared install behave as before.
- task13 evidence recorded in
  [its Evidence section](task13/task.md#evidence-and-fallbacks-fill-in-after-the-run); a behavior that did not hold selects the fallback defined there, which
  [stage-2/task10](../stage-2/task10/task.md) and [stage-2/task15](../stage-2/task15/task.md) apply.
- Sonnet boundary review of the stage diff, findings resolved; then the parent session's review.

## Boundary review (Sonnet, adversarial) — resolutions

1. Major: close after `bumpEpoch` did not wait for the superseded key's shell → fixed (close waits for
   every attached key of the session's dataset; test inverted) — 1a2729d5.
2. Unknown legacy currency code silently replaced by the region and erased → fixed (fails retryably,
   key kept) — 753ed881.
3. Guest-session reuse check outside the controller mutex → fixed (`ensureOpen`) — 1a2729d5.
4. Driver close exception escaped `open`/`close` → fixed (state always reaches `None`) — 1a2729d5.
5. Probe ClearToken verdict ignored an unchanged token → fixed — 56b83e46 (device evidence had
   `tokenChanged=true`, so the recorded result stands).
6. Probe code ships in release builds → rejected: its UI is reachable only when
   `developmentToolsEnabled` (debug), it logs no identifiers, and stage-2/task10 removes it.
7. Direct `sqlite-framework` dependency unnecessary → fixed (`AndroidSqliteDriver(…,
   useNoBackupDirectory = true)`) — 6093cc61.
8. camelCase names in an `androidHostTest` class → fixed — 1a2729d5.
9. `Dataset.Google.toString()` exposed the subject → fixed — ce8be21d.
10. Unneeded deferred reporter for `InstallationIdRepository` → fixed, KDoc names the real cycle —
    3ee7ee7f.
Doc drift (README said `DisposableEffect`) fixed. Known test hazard: a filtered run mixing
Robolectric and plain-JDBC classes can fail with "No suitable driver" (order-dependent; the full suite
is green).

## Exit evidence

- Checks at be998203: `detekt ktfmtCheck`, `:shared:testAndroidHostTest` (1864 tests, 0 failures),
  `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`, `:shared:compileAndroidDeviceTest` —
  all green.
- Xiaomi (alioth, single device), debug build of be998203 installed in place over the increment-A
  install, 2026-12-08:
  - upgrade: `tallybook.db` kept (schema 14, `dataset_preference` = USD with the `SEED` stamp, 59
    categories), the legacy `moneda_principal` DataStore key removed (APP preferences file empty), no
    `no_backup/` directory;
  - add (sentence "Spent 12 on lunch" → review → save), edit (expense → income), delete + Undo
    restored it; Home, History, Search (1 result), Statistics and Profile render;
  - language English → Español: system category names re-localized in SQL (Food → Comida);
  - currency USD → COP stored in SQL with a real HLC stamp, then back to USD;
  - export opens the share sheet with `tallybook-2026-12-08.csv` (dismissed, nothing shared);
  - background → foreground returns to Home with data; no app errors in Logcat.
  - Not run on the device: rotation with a draft open (auto-rotate is off on the phone and turning
    it on changes a system setting; covered on the host by `DatasetSessionShellHostTest`'s
    `activity.recreate()` case; the user accepted this host coverage on 2026-12-08: "Cubierta con el
    test") and a cleared-install onboarding (would wipe the linked account; covered on the device by
    stage 2's association run).
- task13 probe evidence: [task13](task13/task.md#evidence-and-fallbacks).
