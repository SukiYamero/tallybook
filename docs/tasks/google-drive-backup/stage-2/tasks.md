# Stage 2 — Back up one device's data to the account

Objective: a device linked to a Google account moves its data into a Google dataset (D2), publishes
every change as an immutable change file, compacts change files into verified bases and deletes only
what a verified base covers, and tells the user honestly when Drive is full, the clock is wrong or the
backups disappeared (D3). Stage 2 alone backs up but never restores or joins: an account that already
has Tallybook files shows "Backups found" until stage 3.
Architecture: [README](../README.md#architecture). Execution rules (Sonnet, high effort, one task per
subagent, checkpoints): [README](../README.md#execution-rules).

Every task ends with an installable, working app: nothing reachable by the user changes until task22
and task23 put the association behind the link, and the coordinator does nothing while the guest
dataset is open.

| Task | Unit | Blocked by |
| --- | --- | --- |
| [task1](task1/task.md) | Synced rows, aggregates, shared sync types (`SyncStatus`, `SyncCheckpoint`, `Digests` …), raw queries, coverage tests | stage 1 |
| [task2](task2/task.md) | Platform seams: gzip and streaming digests | stage 1 |
| [task3](task3/task.md) | Canonical form and content hash | task1, task2 |
| [task4](task4/task.md) | Pure merge (laws via the hash, edge cases of D1) | task1, task3 |
| [task5](task5/task.md) | `SyncCodec`: envelopes, size cap, decode validation | task1, task2, task3 |
| [task6](task6/task.md) | Size, time and memory at 10k, 20k and 50k movimientos | task5 |
| [task7](task7/task.md) | Sync schema (migration 14→15), outbox triggers, `SyncStateStore` | task1 |
| [task8](task8/task.md) | `SyncLocalStore`: capture, local hash, restamp, merge in, replace | task1, task3, task7 |
| [task9](task9/task.md) | `GoogleApiTransport` (`serverTime`, `StorageFull`) | stage 1 |
| [task10](task10/task.md) | `DriveSyncRemote`; stage-1 probe removed | task1, task9, stage-1/task13 |
| [task11](task11/task.md) | Silent Drive token and owner verification | task9 |
| [task12](task12/task.md) | `NetworkMonitor` | stage 1 |
| [task13](task13/task.md) | Listing analysis and compaction plan (pure) | task1, task10 |
| [task14](task14/task.md) | Clock guard and stamp repair | task7, task8, task9 |
| [task15](task15/task.md) | Upload verification and staged reconcile | task1, task7, task10, task19, stage-1/task13 |
| [task16](task16/task.md) | `SyncCycle`: publish (Full / PublishOnly / CheckOnly) | task5, task7, task8, task10, task11, task13, task14, task15, task19 |
| [task17](task17/task.md) | `SyncCompactor`: compaction and cleanup | task3, task4, task5, task7, task8, task10, task13, task15, task16, task19 |
| [task18](task18/task.md) | `SyncCoordinator`: triggers, throttle, status, `backUpAgain` | task12, task16, task17, task19, stage-1/task8 |
| [task19](task19/task.md) | Sync telemetry through error reporting (privacy tests) | task1 |
| [task20](task20/task.md) | `StartupSelection` and the account-mismatch guard | stage 1 |
| [task21](task21/task.md) | `DatasetTransitions`: app-level dataset switching | task20, stage-1/task9 |
| [task22](task22/task.md) | `DatasetAssociation`: move (D2), seeds-only, merge guest after sign-out | task7, task8, task11, task18, task21 |
| [task23](task23/task.md) | Association UI (D2 wording) | task22 |
| [task24](task24/task.md) | Association crash recovery | task21, task22 |
| [task25](task25/task.md) | Backups disappeared: the D3 choice | task18, task21, task24 |
| [task26](task26/task.md) | Debug sync tools | task10, task16, task17 |
| [task27](task27/task.md) | Profile backup status (incl. Drive full) and B wording | task18, task23, task25 |
| [task28](task28/task.md) | Deterministic sync simulation (single device) | task17, task18, task22 |

Waves: A = task1, task2, task9, task12, task20 · B = task3, task7, task10, task11, task19, task21 ·
C = task4, task5, task8, task13, task15 · D = task6, task14 · E = task16 · F = task17 · G = task18,
task26 · H = task22 · I = task23, task24, task28 · J = task25 · K = task27.

## Shared files

- `di/AppModules.kt` and `core/data/DataOperation.kt` (registries): a task states the lines it needs;
  the orchestrator applies them after the wave, so no two subagents edit them at once.
- Dataset-scope bindings: task8 binds `SyncStateStore`, `SyncLocalStore` and `SyncCodec`; task18 binds
  the cycle, verifier, clock guard, compactor and coordinator; task22 binds the association pieces it
  needs at app level.
- `App.kt` shell host: task21, then task23, then task25 (different waves).
- Strings: one file per feature (`dataset_strings.xml` task21, `association_strings.xml` task23,
  `sync_strings.xml` task25; task27 extends the Profile strings), each in the four locales.

## Exit

- Host tests of every task; the simulation at 200 seeds (`-Ptallybook.simSeeds=200`, task28); the
  full size run of task6 with its numbers recorded in the task.
- `./gradlew detekt ktfmtCheck`, `:shared:testAndroidHostTest`, `:androidApp:assembleDebug`,
  `:shared:compileKotlinIosArm64`.
- Xiaomi, using the task26 tools:
  - link an empty Drive, move the data (consent by hand); the guest copy disappears only after the
    inspector shows a verified base;
  - edits produce change files; with lowered thresholds a compaction creates a base and deletes only
    the files its manifest names;
  - kill the app at a delayed checkpoint during upload and during compaction; reopening converges
    with no lost row and no unverified delete;
  - airplane mode, then back online; Back up now; `ON_STOP` publishes;
  - delete the hidden data from Drive settings → D3 sheet after two cycles; "Volver a respaldar"
    restores a verified backup;
  - `adb shell run-as com.kurobello.tallybook ls no_backup` lists the Google database (the directory
    Android's Auto Backup never copies).
- Sonnet boundary review of the stage diff, findings resolved; then the parent session's review.
