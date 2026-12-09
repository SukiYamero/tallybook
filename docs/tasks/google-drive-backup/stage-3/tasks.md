# Stage 3 — Multi-device sync

Objective: a second device linked to the same account joins the account's dataset, applies the other
devices' files row by row, and keeps converging through concurrent edits and deletions, offline
returns, concurrent compactions and the two-copies association race; the exceptional states (an
unreadable base, another owner's file, a newer format) stop the device honestly and offer the
whole-copy choice or the update. Stage 2 alone backs up one device and stops on another device's
files (`NotYetMergeable`, `BackupsFound`); stage 3 replaces those stops.
Architecture: [README](../README.md#architecture), especially [Merge](../README.md#merge),
[Compaction and cleanup](../README.md#compaction-and-cleanup) and [Sync cycle](../README.md#sync-cycle).
Execution rules (Sonnet, high effort, one task per subagent, checkpoints):
[README](../README.md#execution-rules).

Every task ends with an installable, working app. It holds here because stage 2's stops stay in place
until the code that replaces them exists, and nothing reachable by the user changes before then:
task6 keeps the stage-2 pause behind a compatibility shim (`NotYetMergeable`, `OtherDataset`) until
task13 applies files and task19 converges; task12 keeps the "Backups found" sheet until task20 offers
the join; the Cuenta lock (task3) lands before any second device can exist; `CompactionFold` accepts
another dataset's files (task16) before a convergence can list any (task19); tasks 11, 17, 18 and 24–27
add internal, debug-only or test-only code; the two-device behavior first appears with task20 and is then
covered by the multi-device simulation (tasks 23–27) and the device exit below.

Rules carried from stage 2: tokens never reach DataStore, SQL, sync files, logs or reports (telemetry
payloads are enums, buckets and small integers; no row content, amounts, names, emails, subjects, tokens,
node IDs or Drive file IDs); acceptance on physical devices only (the Xiaomi and an Android tablet; no
emulators or simulators); every subagent is Sonnet at high effort, one task each, with the parent session
reviewing this spec before dispatch and the branch diff at the end of the stage.

| Task | Unit | Blocked by |
| --- | --- | --- |
| [task1](task1/task.md) | Foreign-stamp bound (15 min), file screening, self-releasing future-stamp quarantine, telemetry vocabulary | stage 2 |
| [task2](task2/task.md) | Report a kept orphan dataset once, only when really sent (parent item 1) | stage 2 |
| [task3](task3/task.md) | Cuenta currency and type lock in Google datasets (P1) | stage 2 |
| [task4](task4/task.md) | Deterministic occurrence IDs for recurrencia confirms | stage 2 |
| [task5](task5/task.md) | Update required: status and Play Store hint | stage 2 |
| [task6](task6/task.md) | Listing analysis for several writers (pure): declined files first, apply set, converge, absorbed, join target, >8 bases | task1 |
| [task7](task7/task.md) | Duplicate tolerance | task3 |
| [task8](task8/task.md) | `SyncFileFetcher`: download, verify, decode, screen | task1 |
| [task9](task9/task.md) | Apply transaction, the capture/outbox rules it changes, `hasBase` | task1 |
| [task10](task10/task.md) | Merge repairs | stage 2 |
| [task11](task11/task.md) | `SyncApplier`: fetch, quarantine, batches, repairs once | task1, task6, task8, task9, task10 |
| [task12](task12/task.md) | Join: inspection, `DatasetIdFactory`, recovery rule, transition kinds | task2, task3, task6 |
| [task13](task13/task.md) | Apply in the sync cycle (`CycleApply`, preparer rule, `hasBase` checks, future-stamp release in the listing step, `Converging` status) | task6, task9, task11 |
| [task14](task14/task.md) | Join: the transition, guest erase, repairs, failure matrix | task9, task10, task11, task12 |
| [task15](task15/task.md) | Convergence record: `convergedFrom`, `convergeTo`, recovery | task12 |
| [task16](task16/task.md) | Compaction and cleanup with a second writer (parent item 2) | task6, task13 |
| [task17](task17/task.md) | Debug Sync tools for two devices, poison files and their removal | task13 |
| [task18](task18/task.md) | Exceptional whole-copy choice (core) | task6, task12, task13 |
| [task19](task19/task.md) | Dataset convergence (P2): trigger and transition | task10, task13, task14, task15 |
| [task20](task20/task.md) | Join UI | task5, task14 |
| [task21](task21/task.md) | Former-dataset files absorbed into the manifest and deleted by it | task16, task19 |
| [task22](task22/task.md) | Whole-copy choice UI (keep is the default; honest note about the internal copy) | task5, task17, task18 |
| [task23](task23/task.md) | Simulation: the world, identities, dataset IDs, smoke tests | task13, task14, task16, task17, task19 |
| [task24](task24/task.md) | Simulation: gates, call hooks, per-device delete evidence | task23 |
| [task25](task25/task.md) | Simulation: write log and world invariants | task23 |
| [task26](task26/task.md) | Simulation: random worlds and runner | task3, task4, task7, task24, task25 |
| [task27](task27/task.md) | Simulation: directed scenarios (including the change between listing and cleanup) | task4, task5, task16, task18, task19, task21, task24, task25 |

Waves: A = task1, task2, task3, task4, task5 · B = task6, task7, task8, task9, task10 ·
C = task11, task12 · D = task13, task14, task15 · E = task16, task17, task18, task19 ·
F = task20, task21, task22, task23 · G = task24, task25 · H = task26, task27.

Tasks in one wave edit disjoint files. Wave A: telemetry, quarantine and the clock repair (task1),
`DatasetRecovery` and the reporter (task2), the Cuenta repository, accounts UI and the single-device
simulation runner (task3), the Recurrencia repository (task4), Profile and `StoreLink` (task5). Wave B:
the listing analysis and its inspector shim (task6), the other repositories (task7), new fetcher files
(task8), `SyncLocalStore`, `SyncStateStore`, `SyncState` and `Sync.sq` (task9), new repair files (task10).
Wave C: a new applier file (task11), the association inspector, recovery and transition kinds (task12).
Wave D: the cycle files, inspector, preparer, triggers and coordinator (task13), `DatasetAssociation` and
`GuestErase` (task14), the retained repository and recovery (task15). Wave E: compaction files (task16),
debug files (task17), the `sync/choice` package and `SyncCoordinator.exclusive` (task18), the convergence
service (task19). Wave F: the association feature (task20), compaction tests and any gap found (task21),
`feature/sync`, Profile and the shell host (task22), the simulation directory (task23). Wave G: the
simulation's device and drive files (task24), new invariant files (task25). Wave H: the world generator and
runner (task26), the directed scenarios (task27).

## Shared files

- `di/AppModules.kt` and the module files, and `core/data/DataOperation.kt` (registries): a task states the
  lines it needs; the orchestrator applies them after the wave, so no two subagents edit them at once.
  Lines by task: `DataOperation` — task2 `DATASET_ORPHAN_LEDGER`, task10 `SYNC_REPAIR`, task13 `SYNC_APPLY`,
  task14 `DATASET_JOIN`, task19 `DATASET_CONVERGE`, task18 `SYNC_CHOICE`. Modules — `RepositoryModule` task3
  (the lock flag from the open dataset); `DatasetModule` task2 (ledger, reporter), task12
  (`DatasetIdFactory`), task18, task19; `SyncModule` task13 (fetcher, applier, `CycleApply`, repairs,
  `ConvergenceCheck`); task5 `StoreLink`; task19 replaces the `ConvergenceCheck` binding.
- Dataset-scope bindings: task13 binds the stage-3 apply pieces; task18 binds `WholeCopyChoice`; app-level
  bindings (join, convergence, ledger, `ProtectedCopyStore`) go with the association pieces of stage 2.
- `TransitionKind` (`AssociationJoin`, `Converge`, `WholeCopyReplace`) and its working and failure strings in
  `dataset_strings.xml`: task12 adds all three so tasks 19 and 18 do not edit them.
- `SyncReport.kt`, `QuarantineReason.kt`, `SyncTypes.kt` (telemetry vocabulary, quarantine reasons,
  checkpoints; task13 later adds `SyncStatus.Converging` and `SyncOutcome.CONVERGING` there) and the quarantine API of `SyncStateStore`: task1 only (task9 later adds its other store
  methods).
- `App.kt` shell host: task22 (the whole-copy sheet host); the association and D3 hosts already exist.
- Strings, one file per feature, each in the four locales: `strings_accounts.xml` (task3),
  `strings_recurrentes.xml` (task4), `onboarding_strings.xml` (task5, the Profile backup strings; task13 adds `profile_backup_converging`),
  `dataset_strings.xml` (task12), `association_strings.xml` (task20), `choice_strings.xml` (task22, new).
- `docs/business-logic.md`: one section per task, so hunks do not overlap — Cuentas (task3), Recurrentes
  (task4), Access / join (task20), Access / exceptional choice (task22). Tasks 20 and 22 share wave F and
  edit different bullets of the Access section; the orchestrator merges them.

## Multi-writer rules

How the stage-2 compaction and cleanup invariants read once another device's files are in the listing and
in the local rows. They are the README's rules restated for several writers; where the README is silent or
imprecise the choice is recorded under "Decisions recorded here". Tasks 6, 13, 16, 19, 21 and 23–27
implement and test them.

- **Terms.** A *dataset file* is a listed file whose `datasetId` is this dataset's, whatever its `node` (the
  code's `ownFiles()`). A *foreign file* is a dataset file whose `node` is another installation's. An
  *absorbed file* is a listed file of another dataset that this database applied (a loser's former dataset,
  task19). The *manifest* of a base is the set of file IDs whose content it provably includes. A *declined*
  file is one the person left out (task18): it is removed from the input before anything is computed
  (task6).
- **M1 Apply set.** Every unapplied, unquarantined dataset file, current bases first (a base's manifest marks
  what it includes as applied without a download) then uncovered changes; never a protection base (a base
  superseded by a current one: the current base contains it). A file stamped more than fifteen minutes
  (`StampBound.RECEIVE_TOLERANCE`) ahead of Google's time is quarantined (`FutureStamp`), never applied,
  never deleted, and released by the listing step of the next cycle once Google's time passes
  `stamp − tolerance` (a quarantined base is pending, never a Choice); `observe` never
  advances past that bound.
- **M2 Manifest.** The manifest of a compaction base is every listed dataset file that is not quarantined or
  declined — this device's and other devices' — plus absorbed files. It never names a quarantined or
  declined file, a file of an unrelated dataset, a file missing from the fresh listing, or a file this
  database has not applied (checked before anything is downloaded, and again by `stagedPlan`). It **may and
  must name foreign files**: they are folded like the rest and would otherwise never be cleaned up. The first
  base of a dataset (and D3's "back up again") names only files this database applied, which includes
  foreign files it applied; it is never built while files are unapplied (task13).
- **M3 Download set.** All current bases + uncovered changes + absorbed files, from the plan built on the
  listing after apply, each decoded against its own file's dataset. A file uploaded after that listing is
  outside the plan: not downloaded, not in `supersedes`, not in `cleanup`. With more than eight current bases
  the plan supersedes eight (a base file lists at most eight) and still downloads and keeps all.
- **M4 The fold must hash-equal the local rows.** With foreign rows in the database this means: the canonical
  hash of the fold of the downloaded set equals `localHash()` read with an empty outbox. It holds because the
  local rows are the merge of every applied file plus this device's published edits, and compaction requires
  every listed dataset file to be applied (or covered by a downloaded current base), an empty outbox (so
  repairs the apply wrote, and rows merged in from a guest or a former dataset, were published first and the
  fresh listing contains that file) and no quarantined file. Rows that lost to a foreign row are dominated by
  it in both; an applied file since deleted by another device's cleanup is contained in a verified foreign
  base that must be listed (if listing lag hides it, the one re-list and then the `CouldNotVerify` pause
  apply, with zero deletes). `SEED` rows stay outside the hash.
- **M5 Cleanup.** `cleanup = manifest − all bases current at step 1`, which is a subset of the verified base's
  manifest, excludes that base and the bases it supersedes (the protection), and is re-checked on Drive (the
  base exists with the recorded `manifestSha256`) before any delete; a 404 counts as done; any failed check
  abandons the set (leaving a file is always safe). **Two compacting devices' cleanup sets are not
  disjoint** (both manifests name the files both saw); the invariant that holds is that every delete is
  covered by the deleting device's own verified base.
- **M6 Interleaving.** A change another device uploads between this device's listing and its cleanup is in no
  manifest it holds, so it survives; it is applied next cycle and deleted only by a later compaction that
  names it. Covered by a unit test (task16) and by directed and random simulation scenarios (tasks 26, 27),
  including with gates and Drive-call hooks (task24).
- **M7 Former-dataset files (P2).** Deleted through M2/M5 like any file (absorbed), after the winner's base
  that holds the loser's rows is verified — no second deletion authority exists.
- **M8 Outbox.** The merge's written keys leave the outbox in the same transaction as the apply; a local
  unpublished edit that loses is overwritten and dropped, one that wins keeps its key; repair writes stay and
  publish. Every other key still in the outbox is published whatever node stamped its row (task9), so rows a
  merge-in brought from a guest restored by Auto Backup are never stranded.

## Decisions recorded here

README gaps or imprecisions the tasks resolve. The product owner has decided the open points; the README now
carries items 1–5, 9 and 13 (bound, outbox and capture rule, `hasBase`, repairs, cleanup sets, P2, base cap,
sizes). Items marked **DECIDED** or **ACCEPTED** are settled; **USER (copy)** is reviewed at the checkpoint.

1. **Outbox rule broadened and node filter removed** (task9): the keys of every aggregate the merge wrote
   leave the outbox, and `captureChanges` publishes every remaining key whatever its stamp's node. Closes the
   review's blocker (rows from an Auto Backup restore carry an old node and were dropped, then the guest was
   erased).
2. **Cleanup sets are not disjoint** (task16): README "disjoint cleanup sets" should read "each delete is
   covered by the deleting device's own verified base".
3. **`hasBase`** (tasks 9, 13, 14): a joined device with no base of its own counts as backed up once a base
   is listed and its rows are acknowledged; the status, the ON_STOP flush hold, the guest erase and the
   future-stamp scan use it; `verifiedBaseFileId` stays the cleanup authority.
4. **No live cuenta at all** after two devices deleted different cuentas (task10): the most recently stamped
   tombstoned cuenta is revived active; the README covers only the all-archived case.
5. **DECIDED — receive bound 15 minutes, not 24 h** (task1; README changed): a received stamp inside the
   bound is applied and observed, after which the device cannot publish until Google's time passes it, so
   every margin minute is a minute a receiver can be held by one bad file. An honest stamp is at most the
   sender's server time + 10 minutes and the receiver's server time is later, so 15 minutes is ample. Files
   beyond it are quarantined and released by the next cycle's listing step (`CycleChecks.listing`, and the
   private applies of join and convergence) once Google's time catches up (`future_stamp@millis`, a number
   only), which makes the tight bound cheap.
6. **Apply batching and repairs once** (tasks 9, 11): batches of at most 12 MiB, one commit each, repairs in
   the last batch's commit (or after the merge-in of a join, convergence or guest merge); merge being
   idempotent keeps each commit consistent. A repair's rewrite deliberately beats an older concurrent edit.
7. **`CheckOnly` applies** and `PublishOnly` does not; a listing without server time skips the apply; a
   first base is never published while files are unapplied (task13).
8. **Unreadable current base on apply** (task11): quarantined and `ChoiceRequired`, after one re-download on
   a digest mismatch; an unreadable change is quarantined and skipped, retried by Back up now.
9. **P2 deletion through the manifest** (tasks 19, 21): former-dataset files join the winner's manifest as
   *absorbed* files and are deleted by the same verified cleanup; the loser's local former database is
   deleted at the end of the convergence. The record gains `convergedFrom` for crash recovery (task15). A
   convergence that keeps failing shows the transition's Failed state and a repeated-failure event; it does
   not loop.
10. **DECIDED — whole-copy choice semantics** (task18): "Keep this phone's copy" (blocking files declined,
    nothing replaced) is the primary, default action; "Use Drive's copy" (local copy protected, local rows
    replaced by the fold of the readable files, epoch bump) is secondary; no Drive file is deleted by
    either; a declined base is removed from the listing before current/protection are computed. A joining
    device that meets an unreadable base gets an error sheet (task20), not the choice, because it has no
    dataset yet.
11. **DECIDED — the protected copy is the internal copy only** (tasks 18, 22): no export gate and no CSV
    export step; the confirmation says honestly that the previous copy stays inside the app and the person
    cannot open it. Stage-4 erasure deletes per owner with `ProtectedCopyStore.deleteFor(subject)`; copy names carry a hashed owner tag (task18).
12. **Dataset IDs are injectable** (task12) so the simulation is byte-identical and can fix the P2 winner;
    both convergence directions are tested.
13. **More than eight current bases** (task6): the plan supersedes eight, folds and keeps all; each round
    removes at least seven.
14. **ACCEPTED — extra empty Efectivo cuenta on join** (task14): a join whose guest default cash has another
    currency than the account's leaves an extra empty Efectivo cuenta; accepted as is, with no auto-archive.
15. **USER (copy) — proposed wording** for the join sheet (task20), the whole-copy sheet and its
    confirmation (task22), the transition messages (task12), the "Uniendo tus datos" status (task13) and the
    "····ab12" source-device label, reviewed at the stage checkpoint.

## Exit

- Host tests of every task; the single-device simulation at 200 seeds (`-Ptallybook.simSeeds=200`) and the
  multi-device simulation at 200 seeds (`-Ptallybook.simWorldSeeds=200`, task26), plus the directed
  scenarios (task27), all green; a failing seed is fixed with a regression test before the exit.
- `./gradlew detekt ktfmtCheck`, `:shared:testAndroidHostTest`, `:androidApp:assembleDebug`,
  `:shared:compileKotlinIosArm64`.
- Devices: the Xiaomi and an Android tablet, both confirmed before each install (no emulators), the same
  Google account, debug builds with the Sync tools (task17). Compare the canonical-hash readout of the Sync
  tools on both after every step:
  - the tablet (with guest data) links the account the Xiaomi already backs up: join sheet, progress,
    `Respaldado`; the guest copy disappears only after the inspector shows the change file acknowledged; each
    device shows the other's movimientos, cuentas, categorías, primary currency and balances;
  - concurrent edits of the same movimiento on both with airplane mode, then reconnect: the later stamp wins on
    both, same hash; an edit on one and a deletion on the other: the later one wins on both;
  - offline edits on the tablet for several minutes while the Xiaomi edits and compacts (low threshold); on
    reconnect everything merges, no row lost;
  - a compaction on one device held between acknowledgement and cleanup (debug delay) while the other uploads
    a change: the change survives, both converge, and the file disappears only at a later compaction;
  - the two-copies race: hold the Xiaomi's association (debug delay at the ready step), link the same empty
    Drive on the tablet, release; each ends on the lower dataset ID with both data sets; the inspector shows
    one dataset after the next compaction;
  - the debug poison actions (task17), each removed afterwards with "Delete poison files": the
    "future-stamped file" is quarantined on both devices, which keep syncing and release it at the next
    cycle after about fifteen minutes (or after Back up now once the time has passed); the "newer-format file" makes both
    show Update required with the Play Store action and resume after the delete; the "unreadable base" shows
    the whole-copy sheet on both, each action verified ("Keep this phone's copy" is the default action, "Use Drive's copy" shows the confirmation that the previous
    copy stays inside the app; the internal copy is listed with `adb shell run-as com.kurobello.tallybook ls
    no_backup/protected-copies`);
  - kill the app on each device at a delayed checkpoint during apply, upload and compaction; reopening
    converges with no lost row and no unverified delete;
  - `adb shell run-as com.kurobello.tallybook ls no_backup` lists the Google database on both.
- Sonnet boundary review of the stage diff, findings resolved (each with a failing test first); then the
  parent session's review.

## Exit evidence

- Host checks at c298ab5a and the commits just before it: `detekt ktfmtCheck`, `:shared:testAndroidHostTest`
  (3260 tests, 0 failures, 1 opt-in skip), `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`,
  `:shared:compileAndroidDeviceTest`, `:shared:verifySqlDelightMigration` (schema 15→16 with upgrade tests
  for a Google and a guest v15 file); single-device simulation and multi-device worlds at 200 seeds each,
  41 directed scenarios (incl. a foreign change uploaded between a compactor's listing and its cleanup at
  every window), real-kill snapshots (journal modes DELETE/TRUNCATE/PERSIST).
- Restart-test audit (Koin 4.2 shares single/scoped instances across apps loaded from the same module
  val): `AssociationRecoveryTest`, `DatasetConvergenceTest`, `SyncFormerDatasetCleanupTest` and
  `GoogleDataErasureTest` now boot isolated module copies and pass (no production bug hidden); join,
  simulation and cycle-harness restarts were already real; `KoinIsolationTest` pins the behaviour.
- Association checkpoint hooks were not wired in a booted graph before 47050ab8 (debug holds only; no
  evidence relied on them); `AssociationCheckpointWiringTest` pins the wiring, incl. the join step-11 hold.
- Boundary review: 0 blockers, 1 major, 6 minors, all fixed (see the merge commits ad3cd3e8, the
  findings 3/5 merge, 6110e51e); the loser-publishes-to-its-own-dataset exception is recorded in the
  README convergence paragraph.
- Devices, 2026-12-09, debug build: Xiaomi POCO F3 `aaa9cea2` (Android 13) and nubia REDMAGIC Astra tablet
  `PDNP05J000101067` (Android 16; its `log.tag=I` hides debug logs, so the tablet was checked through its
  databases and the Sync tools readout):
  - Xiaomi upgraded in place over the stage-2 build without clearing data: schema 15→16, user rows,
    applied files and base manifests byte-identical, hold columns empty, first cycle `up_to_date` with no
    upload, Profile "Respaldado";
  - `JournalModeDeviceTest`: `journal_mode` = PERSIST for guest and Google databases (header 0x01 0x01);
    `WholeCopyChoiceSheetTest` 3/3 (initial focus asserted in keyboard mode; touch mode never focuses);
  - join: the tablet (guest with one movimiento) joined the Xiaomi's dataset; no extra Efectivo (same
    currency, deterministic cuenta ID); guest erased after the acknowledged change file; every user table
    identical except the per-device names of `SEED` system categorías; canonical hash `0cdc437528f7` on both;
  - a concurrent edit (Xiaomi) and delete (tablet) converged identically;
  - compaction on the Xiaomi held 90 s at `after_create` while the tablet uploaded a change F: cleanup
    deleted exactly the 3 folded changes, F survived and was applied; hash `b375f43532ec` on both;
  - kills (force-stop at a delayed checkpoint) during upload (`after_create`), compaction
    (`after_acknowledge`) and apply (`after_apply_fetch`) on each device: every reopen converged with no
    duplicate upload, no lost row and only verified deletes;
  - offline (user-toggled airplane mode on the tablet): offline edit + add on the tablet, a later edit of
    the same row on the Xiaomi; after reconnecting the later write won the whole row on both and the
    offline add reached the Xiaomi;
  - poison files: a future-stamped file (30 min ahead) was quarantined on both (Profile "No pudimos leer 1
    archivo de otro teléfono…") and released by the listing step after the bound passed; a newer-format
    file paused both with "Actualizar la app" (opens the Play Store) and both resumed after the delete; an
    unreadable base showed "No pudimos leer una copia en Drive" on both — "Conservar este teléfono" on the
    Xiaomi resumed, "Use the Drive copy" on the tablet saved an owner-tagged protected copy and replaced
    the rows; a debug delete of an already-applied poison file is unproven by design and left its tag only
    on the Xiaomi, removed afterwards through the Tags screen;
  - two-copies race (P2): Drive wiped with the debug action, "Borrar de este teléfono" confirmed on both
    in the same second, each created its own dataset (`2b388ef3…` and `2cd89099…`); with the debug hold at
    association step 25 for 90 s (its first device use; it fired), the tablet converged into the lower
    `2b388ef3…`: both devices hold both data sets, the tablet's former database is gone, and Drive lists
    only the winner's files (its former files were absorbed and deleted through the verified manifest);
  - `ls no_backup` lists the Google database on both.
- Found on the device and fixed: a cycle that ran a cleanup then planned a compaction from the pre-cleanup
  listing (the `download_missing` guard aborted it; no delete) — the compaction now waits for the next
  cycle (c298ab5a, failing test first).
- Not exercised on the devices: protected copies survive a D3 local erase (stage 4 deletes them per
  owner).
