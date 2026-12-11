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

## Findings during implementation

- task14: before the first verified base every own row is unpublished (a guest whose clock ran ahead
  could otherwise never publish its first base) — fixed in the task.
- task22: `captureBase` drops SEED rows, so the move uses `captureForAssociation` (keeps the default
  cash cuenta, the preference and migration-6 rows; drops SEED system categorías).
- task24: the orphan-delete rule follows the parent's condition (`DatasetRecovery.kt`,
  `discardIfAbandonedBuild`): the record read succeeded and does not name the file, the guest
  database exists, the file's `sync_state` is `building`, and it has no verified base, nothing
  staged and no applied file; everything else is kept and reported.
- task28 (simulation, seed 501 of 1500): the clock repair reset the clock to Google's time, below a
  stamp already published within the tolerance, so a newer edit lost to an older published value —
  fixed: the repair resets to Google's time plus the tolerance (sound because rule 1 bounds every
  published stamp by it); 1500 seeds pass.
- task20 (superseded in stage 4): the account-mismatch guard (`AnotherAccountRetained`) and the `Blocked`
  startup screen were removed by decision; the retained store is one record per account and signing in as
  another account never replaces or hides a dataset's data ([stage 4](../stage-4/tasks.md)).

## Boundary review (Sonnet, adversarial) — resolutions

0 blockers, 1 major, 10 minors; all fixed with a test that failed before the fix.

1. Major: the guest erase only checked that the Google dataset was backed up; guest data added
   after a sign-out between the move and the first base would be erased → the erase now runs only
   when merging the guest into the Google dataset changes nothing; otherwise the guest is kept, the
   flag is cleared and the merge is offered (b67e9271..0ed015c6).
2. The user-data predicate missed edits to seeded rows and the primary currency → any non-SEED
   stamp in `categoria`, `cuenta` or `dataset_preference` counts.
3. The guest-data read recreated an empty, unbootstrapped `tallybook.db` after the erase (seen on
   the Xiaomi) → a missing guest reads as no data and is never created.
4. An erase crash between the file delete and the record clear was a dead end → Retry for
   `RetainedDatasetFileMissing` clears the record (the file is provably gone).
5. `GuestEraseTrigger` launched one job per cycle → one conflated consumer, skipped when no erase is
   pending.
6. Duplicate first base under listing lag → an acknowledged base joins `last_known_bases`
   (9adea977).
7. ChoiceRequired after a deleted corrupt upload under listing lag → unapplied files are probed by
   ID; 404s are ignored.
8. A write stamped ahead between the clock repair and capture could be published → publishing is
   held back (Pending) while a captured own stamp is above the limit.
9. `metadata()` treated trashed files as present → `trashed` requested and mapped to missing.
10. Rotation counted as a foreground (extra cycles, ON_STOP flush, D3 sheet re-prompt) → app
    foreground and the session's foreground/ON_STOP follow `ProcessLifecycleOwner` through an
    app-scope relay (c2509eff).
11. Foreground cleared every pause → `could_not_verify` and `too_large` are kept until Back up now
    (re-evaluating them re-downloads or re-encodes everything); Profile offers Back up now for both
    (ea6e87ce).

Test-quality notes resolved: the nine-minutes clock test now publishes the stamp it checks; the
recovery tests use the real guest-data source (the stub had hidden finding 3).

## Exit evidence

- Checks at fbb8ee19 (40e1e73c plus the debug Drive-wipe action below): `detekt ktfmtCheck`,
  `:shared:testAndroidHostTest` (2584 tests, 0 failures, 1 skip), `:androidApp:assembleDebug`,
  `:shared:compileKotlinIosArm64` — all green. At d522c5ef: 2573 host tests, 0
  failures, 1 skip (the opt-in size test); `assembleRelease`, the iOS test compile and
  `:shared:compileAndroidDeviceTest` also green.
- Simulation, 200 seeds (`-Ptallybook.simSeeds=200`): pass in 28 s; 1500 seeds passed after the
  seed-501 clock fix.
- Size run (task6): 10k movimientos 924,158 B, 20k 1,828,431 B, 50k 4,540,356 B (about 91 B per
  movimiento; 50k is 92% of the 5,000,000 − 64 KiB cap).
- Xiaomi (alioth, single device), 2026-12-08, before the boundary-review fixes:
  - offer with the D2 wording; "Ahora no", then re-entry from Profile; a double tap on move created
    one `no_backup/` database; the guest copy was erased only after the inspector showed a verified
    base, and Profile showed "Respaldado";
  - edits produced change files; at threshold 3 a compaction folded 4 and deleted 3, only files its
    manifest named;
  - kill held at `after_create`: reopening reconciled with no second upload; kill held at
    `after_acknowledge` inside a compaction: a later Full cleanup deleted exactly 2 and kept the
    protection base;
  - `ON_STOP` published at once; a second `ON_STOP` within 60 s of an upload was held until the 60 s
    mark;
  - the guest erase recreated an empty `tallybook.db` (boundary-review finding 3).
- Xiaomi, 2026-12-09, debug build of 40e1e73c / fbb8ee19:
  - the empty `tallybook.db` left by the pre-fix build (schema 15, no rows, no erase pending) was
    removed by hand; after cold launch, background → foreground and Back-out, `databases/` stayed
    empty and only `no_backup/tallybook-<id>.db` exists;
  - cold launch and background → foreground each ran exactly one cycle (`up_to_date`);
  - edit, then Back out of the app: published and acknowledged at once;
  - airplane mode on, edit, Profile "Respaldar ahora": the cycle ended `list:offline` in 29 ms with
    no Drive call; Wi-Fi back at 02:03:10, the connectivity trigger published and verified the edit
    at 02:03:15 with no duplicate upload;
  - D3: Drive's Manage apps (web and phone) did not list Tallybook, so "Delete hidden app data" could
    not be done by hand — help text and user guidance must not rely on that path. Instead the debug
    Sync tools action "Delete this dataset's Drive files" (fbb8ee19, bound only by
    `syncDebugModule`) deleted the dataset's 6 files; the inspector read `confirm_bases_missing`;
    the first foreground cycle ended `analyze:pending`, the second paused `backups_missing` and the
    sheet "Tus respaldos ya no están en Drive" appeared; "Volver a respaldar" uploaded and verified a
    new base (Drive: 1 own current base, decision `ready`; Profile "Respaldado · hace un momento");
  - not run on the device: rotation (auto-rotate is off and turning it on changes a system setting;
    covered on the host by the `ProcessLifecycleOwner` relay tests, as accepted for stage 1).
