# Stage 4 — Several accounts, sign-out and erasure

Objective: several Google accounts can each keep their own dataset on one phone, so signing in as another account
never touches the first one's data; signing out returns to the welcome screen and keeps the account's data hidden; and
the person can erase their data:
the guest data offline with one confirmation, the Google data (phone and every Tallybook file in that account's
Drive) with fresh owner authentication, never resuming a backup on its own while an erase is unfinished. Product
rules: [Access, association and backup](../../../business-logic.md#access-association-and-backup).
Architecture: [README](../README.md#architecture). Execution rules (Sonnet, high effort, one task per subagent,
checkpoints): [README](../README.md#execution-rules).

Stage 4 executes after stage 3 has landed and is written against it: it relies on `SyncState.hasBase`,
`RetainedDatasetRecord.convergedFrom`, `ProtectedCopyStore` (the whole-copy choice's local copies under
`noBackupFilesDir/protected-copies`), `DatasetConvergence(Trigger)`, `SyncCoordinator.exclusive`, the whole-copy
choice gateway, `DatasetIdFactory` and the `SimWorld` harness. Where it extends a stage-3 file the task says so.

Two user decisions changed the plan. **Sign-out goes to the welcome screen** (2026-12-09): it clears the link
(`Undecided`), so the app asks "Continuar con Google" / "Continuar como invitado" again; the signed-out account's
dataset stays on the phone, hidden and untouched (record, outbox, files), and resumes when the same account signs in
again. There is no setting, signed-out card or notice, so `DatasetAccess` (task1), the setting and `last` (task6) and
the Profile toggle and card (task13) were removed from the code; their task files keep the original text under a
superseded note. A completed Google erasure and a restart in its sign-out-pending window land on the same screen.

**There is no account replacement.** The old mismatch guard
(`AnotherAccountRetained`, the `Blocked` startup screen) is removed; the retained record becomes per account (task2);
the protection rule, `AccountReplacement`, the replacement flow and the destructive local exit are not built.

Every task ends with an installable, working app: the domain tasks add no entry point, and each UI task is the only
one that makes its behavior reachable. Nothing is reachable on iOS that task4 has not made work.

| Task | Unit | Blocked by |
| --- | --- | --- |
| [task1](task1/task.md) | `DatasetAccess` in sessions (**superseded: removed**; no signed-out session exists) | stage 3 |
| [task2](task2/task.md) | Per-account retained store (one versioned document, guest claim), migration of the single-record keys, every caller re-pointed, recovery and guest erase made multi-record-safe | task1 |
| [task3](task3/task.md) | Shared local erase: transition kinds and copy, exports eraser, owner-scoped eraser, per-account protected copies, D3 erase rebuilt | task1, task2, task6 |
| [task4](task4/task.md) | iOS guest database path: verified `exists` and `deleteDatabase` (iPhone) | — |
| [task5](task5/task.md) | `GuestErasure` (offline, confirmation only) | task3 |
| [task6](task6/task.md) | Multi-account startup selection, per-record file-missing, claim suppression in the association; mismatch guard and `Blocked` removed (the local-access setting and the `last` mirror were **superseded: removed**) | task1, task2 |
| [task7](task7/task.md) | Guest claim: diverged state (no explanation, no transfer) | task2, task6 |
| [task8](task8/task.md) | Per-account erase marker, `ErasureGate`, open policy, `ErasePending`, sign-out pending, clear authority, guest-copy state | task3, task6, task7 |
| [task9](task9/task.md) | `OwnerReauthentication` | — |
| [task10](task10/task.md) | `DriveErasure`: delete (bases first), staged IDs, verify every Tallybook file; erasure telemetry and checkpoints | — |
| [task11](task11/task.md) | `GoogleAccountErasure` (owner-scoped): gate, marker, stop, Drive, local, sign out; resumable; simulation binding | task3, task8, task9, task10 |
| [task12](task12/task.md) | Account-aware single-device simulation harness; erasure crash and block matrix | task11 |
| [task13](task13/task.md) | Profile: access setting and signed-out card (**superseded: removed**) | task1, task6 |
| [task14](task14/task.md) | Guest erase UI in Profile | task4, task5, task13 |
| [task15](task15/task.md) | Erasure flow view model (no UI) | task3, task9, task11 |
| [task16](task16/task.md) | Erasure UI, Profile wiring, pending sheet | task14, task15 |
| [task17](task17/task.md) | After-erasure scenarios in the multi-device simulation (single-account `SimWorld`) | task11, task12, stage-3 tasks 23–27 |
| [task18](task18/task.md) | Documentation sync (business logic, README, Profile feature doc, error reporting, backlog) | task1–task17 |

Waves: A = task1, task4, task9, task10 · B = task2 · C = task6 · D = task3, task7, task13 · E = task5, task8 ·
F = task11, task14 · G = task12, task15 · H = task16, task17 · I = task18.

Task1 changes the signature of `ActiveDatasetController.open`/`ensureOpen` and task2 the retained API; each edits every
call site and test, so nothing else touching those files runs in its wave, which is why they are sequential (A, B).

Within a wave no two tasks edit the same file: A (controller, session scope, `SyncModule`, every `open`/`ensureOpen`
call site and its tests · iOS driver factory · new reauthentication file · sync telemetry and Drive deletion),
B (retained repository, the device DataStore module, every retained-API call site and test, `DatasetRecovery` and
`GuestErase` multi-record rules), C (selection, sources, transitions, the host's `Blocked` screen and its store-failure
dialog, `AssociationViewModel.offerTarget()`, `DatasetAssociation` claim suppression, `AccountLinkRepositoryImpl`, the
Google access error, `DataError`), D (transition kinds, host, exports, protected-copy store,
`RetainedDatasetEraser`, `GoogleDataErasure` · guest-claim rules in `GuestErase`, association inspector, association view
model/sheets and strings · Profile), E (new guest-erase file · retained repository, selection variant, transitions,
controller policy, `SyncSession`, `SyncModule`, `GuestErase`, recovery, association guards, `RetainedDatasetEraser`,
`GoogleDataErasure`, host, `sync_strings.xml`), F (new erasure file, debug controls and `SimDevice` graph binding ·
Profile guest card), G (account-aware simulation harness and matrix test files · new `feature/erasure/viewmodel`),
H (Profile, `feature/erasure/ui`, `App.kt`, erasure strings · world-scenario files), I (docs).

Between waves C and D two records are reachable: task2 (B) and task6 (C) already carry the safety rules (recovery
names every record, the guest eraser evaluates only the claimed record, offers and moves of the guest are suppressed
while another account holds the claim), and the behavior stays silent: task7 adds only the Diverged state.

## Shared files

- `di/AppModules.kt`, `di/DatasetModule.kt` bindings and `core/model/DataOperation.kt` (registries): a task states the
  lines it needs; the orchestrator applies them after the wave, so no two subagents edit them at once.
- `ActiveDatasetController.kt`, `DatasetSession.kt`, `DatasetScope.kt`, `SyncModule.kt`: task1 (access and all call
  sites), then task8 (open policy, gate). `GoogleDataErasure.kt`: task1 (call sites), task2 (retained API), task3
  (rebuild, owner scope), task8 (authority, gate, guest-copy rule).
- `RetainedDatasetRepository(+Impl)` and the device DataStore module: task2 (store, migration), then task8 (marker,
  sign-out pending, clear authority). `FakeRetainedDatasetRepository`: the same two.
- `StartupSelection.kt`, `StartupSources.kt`, `DatasetTransitions.kt`: task2 (call sites), task6 (selection), then
  task8 (`ErasePending`, sign-out pending). The host's `Blocked` screen and `dataset_blocked_*` strings: task6.
- `DatasetRecovery.kt`, `GuestErase.kt`: task2 (call sites, every recorded dataset named, claimed-record-only erase),
  task7 (Diverged claim), then task8 (sign-out pending, skip while marked). `DatasetAssociation.kt`,
  `AssociationInspector`: task2 (call sites), task6 (claim suppression), task7 (claim flag), then task8
  (guards). `AssociationViewModel` and the association strings: task6 (`offerTarget()` after `Blocked`), then task7.
  `RetainedDatasetEraser.kt`: task3, then task8 (authority, gate release).
- `TransitionKind`, `DatasetTransitionHost` and `erasure_strings.xml`: task6 (removes `Blocked`), task3 adds the two
  new kinds with their working and failure copy, task8 adds the `ErasePending` branch; task16 appends its own
  strings to the same file in a later wave.
- Exhaustive `when` over `StartupSelection` that new variants break, all in task8: `AssociationViewModel.offerTarget()`,
  `DatasetTransitionHost`, `DatasetTransitions.dataset()`, and any stage-3 consumer the grep finds.
- `SyncReport.kt` (events, steps, reason codes) and `SyncTypes.kt` (`SyncCheckpoint.ErasureStep`): task10 only; tasks 11,
  12 and 15 use them. `SyncDebugControls.kt` (including the debug "reset device account store") and the `SimDevice.kt`
  graph binding of the erasure pieces: task11. The account-aware harness (`FakeDrive.kt` account registry,
  `SimEnvironment.kt` accounts, `SimDevice.kt` account linking) and the matrix tests: task12; scenarios (`WorldScenario`
  files): task17. `SimWorld` stays single-account. `sync_strings.xml`: task8 only (the D3 refusal).
- Profile (`ProfileViewModel`, `ProfileUiState`, `AccountCard`, `AccountEntries`, `ProfileRoute`,
  `onboarding_strings.xml` Profile keys): task13, then task14, then task16 (different waves). `App.kt`: task16 only.
- `AccountLinkRepositoryImpl`, `GoogleAccessError` (`AnotherAccountRetained` removed) and the Google access error
  strings and mapping: task6 only.
- Docs: only task18 edits `docs/business-logic.md`, the README, `docs/features/*.md` and `docs/backlog.md`;
  implementation tasks do not, so waves never collide on them.

## Oracle vocabulary

- A **Tallybook file** is a Drive file with a `tallybookKind` property, whatever its value (`base`, `change`,
  `access-check`, an unknown kind). `DriveSyncRemote` drops files without one (Moneta's, anything else), so they are
  never listed, never touched and never counted.
- A **sync file** is a created or listed Tallybook file whose kind is `base` or `change`. "No upload while an erasure is
  pending" and "no create" assertions in tasks 8, 11, 12 and 17 are about sync files: the access verifier's temporary
  check file (`access-check`, listed as an unrecognized file; no longer a false update pause, see
  [task9](task9/task.md)) may be created by the reauthentication.
- The **erasure oracle** is wider: after an erasure the owner's listing holds **zero Tallybook files** — stranded check
  files and unknown kinds included, tolerating only a check file created by the same run's reauthentication while its
  own delete is in flight. A literal "zero files in `appDataFolder`" is not claimed (files without a `tallybookKind`
  are outside the boundary). `DriveErasure` counts check files apart.
- The **local erasure oracle** is per account: after account A's erasure none of A's record, databases (recorded,
  `convergedFrom`, proven orphans), protected copies (by owner tag) or claimed guest copy remains, and **every file of any other account is
  byte-identical and its parsed record equal** to before (the oracles compare B's parsed record and B's files, never
  the whole DataStore document, which any erase rewrites).

## Design decisions recorded here

- **One versioned document per device** holds all records (task2): a single `DataStore.edit` makes every change atomic;
  a corrupt or invariant-violating document is a failure, never "no records".
- **The guest is claimed by at most one account.** A claim (`Moved`: the guest's rows were moved into one account's
  dataset and wait for its first verified backup; `Diverged`: it then gained data of its own and still holds the moved
  rows) sits on at most one record and **is never released by divergence**. While it is held, no other account is
  offered the guest data (so A's rows are never duplicated into B nor erased on B's evidence; B is told nothing), and
  the claim clears only when A's backup verifies or A erases its data (decision 9, "Sin salida").
  D2's guest offer and `mergeGuestInto` always target the **linked account's** record.
- **Sign-out clears the link** (user decision): `AccountLinkRepositoryImpl.signOut()` removes the stored link, so the
  link is `Undecided`, the welcome screen shows and selection opens the guest with no offer. Only the linked account's
  record ever opens, so a signed-out account's dataset stays hidden until that account signs in again. The retained store
  keeps no last-active pointer (a stored `last` still parses and is ignored); startup recovery finishes a former file
  only for the linked account.
- **Protected copies carry an owner tag** in their file name (`<ownerTag>-<datasetId>-<timestamp>.tallybook.gz`, first 16
  hex of SHA-256 of the subject), so they stay attributable after a convergence; the exact naming is task3's, to be
  folded into stage-3 task18.
- **Erase locks are per account** (marker, gate, open policy): A's unfinished erase never stops B's dataset from
  opening or syncing.
- **Orphan attribution requires proof**: an unrecorded database is deleted only if its own `sync_state.ownerSubject`
  is the erasing account; otherwise it is kept.

## Decisions for the user (final, as decided)

1. After a Google erasure the phone signs out (the link is cleared) and lands on the welcome screen, with a fresh guest
   behind it when the erasure erased the claimed guest copy.
2. Erasure does **not** revoke Tallybook's Drive grant (account-wide: other devices would get a permission prompt
   instead of the D3 choice). The completion message says where to remove it by hand and what that does elsewhere.
3. The flagged guest copy counts as the account's data: Google erasure deletes it and names it in the confirmation.
4. **No account replacement.** Several accounts keep their own datasets on the phone; signing in as B never deletes A's
   data, protected copies or unsent changes. For B: B's local dataset, else join B's Drive dataset, else a new dataset.
5. **No destructive local exit** ("Quitar de este teléfono"), no `discard()`, anywhere. Consequence: an account the
   person can no longer sign in to keeps its hidden data on the phone until they clear the app's data in Android
   settings (Settings → Apps → Tallybook → Storage → Clear data), which also removes every other account's and the
   guest's local data.
6. No screen names the account (the record keeps only the subject). The guest-erase copy is **approved**: entry and
   title "Borrar los datos del modo invitado", plus "Los datos de las cuentas de Google guardadas en este teléfono no se
   borran." when any record exists. The other copy proposals still need the user's review.
7. D3's local erase refuses while a diverged flagged guest copy exists; the sheet says to back up again to finish
   passing it on.
8. Erasing from a phone with no local dataset for the account is not offered; the Android system backup snapshot of the
   old guest file is not erased until its next backup run.
9. **Guest claim: "Sin salida"** (decided). While account A holds the claim on the guest data, only A can finish passing
   it on (its backup verifies, or it erases); every other account sees neither an offer nor an explanation. A claim
   held by an account the person can no longer sign in to keeps the guest data unoffered to every other account until
   Android's Clear data, which also removes every account's and the guest's local data.
10. **Erase failures before the marker** are a refusal that changes nothing ("No pudimos empezar el borrado…"), not a
    pending erasure.
11. **Sign-out goes to the welcome screen** (decided 2026-12-09, "no se siguen usando los datos al cerrar sesión"): no
    setting, no signed-out card, no confirmation text, snackbar or notice; the signed-out account's data stays hidden on
    the phone and returns when the same account signs in again. The D3 refusal copy ("No borramos nada: hay datos del
    modo invitado que todavía no pasaron a tu cuenta…") is approved.

## Accepted risks (decided)

- **Storage growth**: hidden accounts' datasets accumulate (about 91 B per movimiento; 10k movimientos about 0.9 MB per
  account) and nothing in the app removes one except that account's own erasure or Android's Clear data.
- **Hidden unsent edits wait indefinitely**: an account's unsent changes publish only when that account signs in again.
- **Unattributed orphans are kept**: an unrecorded database whose owner cannot be proven is never deleted by an erasure.

## Exit

- Host tests of every task; `./gradlew detekt ktfmtCheck`, `:shared:testAndroidHostTest`,
  `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`, the iOS test-source compile as the stage-2 exit does
  (no simulator run); the single-device simulation at 200 seeds (`-Ptallybook.simSeeds=200`), the multi-device
  simulation at 200 seeds (`-Ptallybook.simWorldSeeds=200`) and the directed scenarios, including task12's matrix and
  task17's scenarios.
- Xiaomi (confirmed device; Google consent by hand; two Google accounts needed), using the sync debug tools:
  - Upgrade: install over a stage-2/3 build that holds a linked account with data (and, separately, one killed mid-erase
    and one mid-convergence if reproducible); the app opens the same data, signed in, nothing lost.
  - Sign out → the welcome screen, no dialog or notice; "Continuar como invitado" opens the guest data, the account's
    data stays hidden. Sign in again with the same account → data back, no duplicate upload. Force-stop after the
    sign-out and reopen (also in airplane mode) → the welcome screen, the inspector shows no cycle and no Drive request.
  - **Two accounts**: A has data and an unsent edit made offline before signing out; sign in with B (no data on the
    phone, empty Drive) → B starts empty (association/new), A's data untouched and hidden; add data as B; sign out, sign in as A →
    A's data and its unsent edit publish, B's data hidden; sign in as B again → B's local data opens with no Drive join.
    A second phone/tablet already holding B's Drive dataset: signing in as B on a fresh install joins it.
  - **Guest claim**: A links, moves its guest data (do not wait for the first base: use the debug delay), sign in with
    B before it verifies → B is not offered the guest data and is told nothing; sign in as A again → its base verifies and the guest copy is erased.
  - Guest erase: fresh guest data and a CSV export; erase in airplane mode → the welcome screen (the link is cleared),
    and "Continuar como invitado" opens an empty guest; `databases/` holds one clean `tallybook.db`, `cache/exports`
    empty; both accounts' files in `no_backup` untouched; a force-stop during the erase restarts on the welcome screen
    with the guest already erased.
  - Google erasure of A while B's data is on the phone: refused offline; the wrong account in the picker is refused and
    nothing changed; with the right account, the inspector reads zero Tallybook files for A, A's database is gone from
    `no_backup`, **B's database and record are untouched**, the app is on the welcome screen (with an empty guest behind
    it when the claimed copy was erased), and Google's permissions page still lists Tallybook; hold `ErasureStep(1)` with the debug controls, press Home (ON_STOP) and force-stop →
    reopen shows the pending sheet, no new Drive file appeared, Retry completes; hold `ErasureStep(3)` likewise; kill at
    `ErasureStep(6)`: the restart lands on the welcome screen with no association offer.
  - A pending erase of A while linked as B: B works and syncs, the sheet asks to sign in with A to finish.
  - With the Android tablet linked to the same account first: after the Xiaomi erases, two foreground cycles on the
    tablet show the D3 sheet (not a permission prompt) and it never uploads on its own.
  - iPhone (task4/task14): **deferred by the user's decision (2026-12-09, "Sí, para después")** to the backlog item
    "iOS physical end-to-end" — the guest erase with the Download Container check, the relaunch to the welcome screen,
    and the `NativeDatabasePathTest` run. The stage-4 exit runs on the Xiaomi and the tablet only; every stage-4
    check still includes `:shared:compileKotlinIosArm64` and the iOS test-source compile.
- Final independent review of the whole increment B (stages 1–4, branch diff against `main`): Sonnet, high effort,
  adversarial, reading the spec and the code and challenging both; every finding is fixed with a test that failed
  before, or rejected with a reason in the task it affects; reruns only the affected checks. Then the user's acceptance
  on the Xiaomi (and the tablet for the multi-device part), then the parent session's pre-merge review.

Play readiness (production project, branding verification, public privacy/deletion pages, Play signing client, Data
safety) is a separate increment; see the
[README](../README.md#google-cloud-platform-configuration-and-play-readiness). Task16's erasure is the in-app deletion
pathway that increment will reference.
