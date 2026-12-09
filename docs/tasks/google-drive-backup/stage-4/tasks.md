# Stage 4 — Access setting and erasure

Objective: the person decides what stays on this phone after signing out, can swap the retained
account for another only when its data is provably safe in Drive (or discard it knowingly), and can
erase their data: the guest data offline with one confirmation, the Google data (phone and every
Tallybook file in the account's Drive) with fresh owner authentication, never resuming a backup on its
own while an erase is unfinished. Product rules:
[Access, association and backup](../../../business-logic.md#access-association-and-backup).
Architecture: [README](../README.md#architecture). Execution rules (Sonnet, high effort, one task per
subagent, checkpoints): [README](../README.md#execution-rules).

Stage 4 executes after stage 3 has landed and is written against it: it relies on `SyncState.hasBase`,
`RetainedDatasetRecord.convergedFrom`, `ProtectedCopyStore` (the whole-copy choice's local copies under
`noBackupFilesDir/protected-copies`), `DatasetConvergence(Trigger)`, `SyncCoordinator.exclusive`, the
whole-copy choice gateway and the `SimWorld` harness. Where it extends a stage-3 file the task says so.

Every task ends with an installable, working app: the domain tasks add no entry point, and each UI task
is the only one that makes its behavior reachable. Nothing is reachable on iOS that task5 has not made
work.

| Task | Unit | Blocked by |
| --- | --- | --- |
| [task1](task1/task.md) | `DatasetAccess` in sessions (required parameter): a signed-out Google session has no coordinator and makes no token request | stage 3 |
| [task2](task2/task.md) | Local-access setting, startup selection and the explicit signed-out state | task1 |
| [task3](task3/task.md) | Shared local erase: transition kinds and copy, exports eraser, `RetainedDatasetEraser` (scopes; uses stage 3's `ProtectedCopyStore`), D3 erase rebuilt | task1 |
| [task4](task4/task.md) | Retained-data protection: when a retained dataset counts as safely backed up | stage 3 |
| [task5](task5/task.md) | iOS guest database path: verified `exists` and `deleteDatabase` (iPhone) | — |
| [task6](task6/task.md) | `GuestErasure` (offline, confirmation only) | task3 |
| [task7](task7/task.md) | Erase marker, transition-scoped `ErasureGate`, the controller's single open choke point, `ErasePending` selection, guest-copy state and facts reader, clear authority (all `clear` call sites), D3 guest-copy rule | task2, task3 |
| [task8](task8/task.md) | `AccountReplacement`: assess, then replace the retained account | task3, task4, task7 |
| [task9](task9/task.md) | `OwnerReauthentication` | — |
| [task10](task10/task.md) | `DriveErasure`: delete (bases first), staged IDs, verify every Tallybook file; erasure telemetry and checkpoints | — |
| [task11](task11/task.md) | `GoogleAccountErasure`: gate, marker, stop, Drive, local, sign out; resumable | task3, task7, task9, task10 |
| [task12](task12/task.md) | Erasure crash and block matrix on the single-device simulation device | task11 |
| [task13](task13/task.md) | Profile: access setting and signed-out card | task1, task2 |
| [task14](task14/task.md) | Guest erase UI in Profile | task5, task6, task13 |
| [task15](task15/task.md) | Account replacement flow and host (app-level; survives the session close) | task8 |
| [task16](task16/task.md) | Erasure and local-removal flow view models (no UI) | task3, task4, task9, task11 |
| [task17](task17/task.md) | Erasure and local-removal UI, Profile wiring, pending sheet | task14, task15, task16 |
| [task18](task18/task.md) | After-erasure scenarios in the multi-device simulation | task12, stage-3 tasks 23–27 |
| [task19](task19/task.md) | Documentation sync (business logic, Profile feature doc, error reporting, backlog, README) | task1–task18 |

Waves: A = task1, task4, task5, task9, task10 · B = task2, task3 · C = task6, task7, task13 ·
D = task8, task11, task14 · E = task12, task15, task16 · F = task17, task18 · G = task19.

Task1 changes the signature of `ActiveDatasetController.open`/`ensureOpen`, so it edits every call site and
test (including `GoogleDataErasure`); nothing else that touches the controller or `GoogleDataErasure` runs in
its wave, which is why task3 waits for wave B.

Within a wave no two tasks edit the same file: A (controller, session scope, `SyncModule`, every `open`/`ensureOpen`
call site and its tests · new protection files · iOS driver factory · new reauthentication file · sync
telemetry and Drive deletion), B (selection, sources and transitions · transition kinds, host, exports,
eraser, `GoogleDataErasure`), C (new guest-erase file · record, gate, controller policy, selection variant,
`SyncSession`, `GuestErase`, `DatasetAssociation`/convergence guards, `clear` call sites, `GoogleDataErasure`,
`sync_strings.xml` · Profile), D (new replacement file · new erasure file and debug controls · Profile guest
card), E (`SimDevice` graph and test files · onboarding, `feature/replacement`, `App.kt` · new
`feature/erasure/viewmodel`), F (Profile, `feature/erasure/ui`, `App.kt` · simulation scenarios).

## Shared files

- `di/AppModules.kt`, `di/DatasetModule.kt` bindings and `core/model/DataOperation.kt` (registries): a
  task states the lines it needs; the orchestrator applies them after the wave, so no two subagents edit
  them at once.
- `ActiveDatasetController.kt`, `DatasetSession.kt`, `DatasetScope.kt`, `SyncModule.kt`: task1 (access and all
  call sites), then task7 (open policy, gate). `GoogleDataErasure.kt`: task1 (call sites), task3 (rebuild), task7
  (authority, gate release, guest-copy rule).
- `TransitionKind`, `DatasetTransitionHost` and `erasure_strings.xml`: task3 adds the three new kinds with
  their working and failure copy; task7 adds the `ErasePending` branch to the host; task17 appends its own
  strings to the same file in a later wave.
- `StartupSelection.kt`, `StartupSources.kt`, `DatasetTransitions.kt`: task2, then task7.
- Exhaustive `when` over `StartupSelection` that `ErasePending` breaks, all in task7: `AssociationViewModel.offerTarget()`,
  `DatasetTransitionHost`, `DatasetTransitions.dataset()`, and any stage-3 consumer the grep finds.
- `RetainedDatasetRepository(+Impl)`: task7 only (marker, `convergedFrom` in the record signature, stage-3
  `convergeTo`/`clearConvergedFrom`/`retain` guards, `clear(authority)` and every `clear` call site). `GuestErase.kt`,
  `DatasetRecovery.kt`, `DatasetAssociation.kt` (join, convergence), `RetainedProtection.kt`: task7 only
  (the last gains the `ErasePending` reason).
- `SyncReport.kt` (events, steps, reason codes) and `SyncTypes.kt` (`SyncCheckpoint.ErasureStep`): task10
  only; tasks 11, 12, 16 use them. `SyncDebugControls.kt`: task11 only. `SimDevice.kt` graph binding of the
  erasure pieces: task12 only; scenarios (`Scenario`/`WorldScenario` files): task18. `sync_strings.xml`: task7 only
  (the D3 refusal message).
- Profile (`ProfileViewModel`, `ProfileUiState`, `AccountCard`, `AccountEntries`, `ProfileRoute`,
  `onboarding_strings.xml` Profile keys): task13, then task14, then task17 (different waves).
- Onboarding (`OnboardingViewModel`) and `feature/replacement`: task15 only; its strings go to a new
  `replacement_strings.xml`. `App.kt`: task15, then task17.
- Strings: one file per feature in the four locales (`values`, `-en`, `-es-rAR`, `-pt-rBR`), copy per
  [wording](../../../wording.md): `erasure_strings.xml` (task3, task17), `replacement_strings.xml`
  (task15); task13 and task14 extend the Profile strings in `onboarding_strings.xml`.
- Docs: only task19 edits `docs/business-logic.md`, `docs/features/*.md`, `docs/backlog.md` and the
  README; implementation tasks do not, so waves never collide on them.

## Oracle vocabulary

- A **Tallybook file** is a Drive file with a `tallybookKind` property, whatever its value (`base`, `change`,
  `access-check`, an unknown kind). `DriveSyncRemote` drops files without one (Moneta's, anything else), so they
  are never listed, never touched and never counted.
- A **sync file** is a created or listed Tallybook file whose kind is `base` or `change`. "No upload while an
  erasure is pending" and "no create" assertions in tasks 7, 11, 12 and 18 are about sync files: the access
  verifier's temporary check file (`access-check`, listed as an unrecognized file; no longer a false update
  pause, see [task9](task9/task.md)) may be created by the reauthentication.
- The **erasure oracle** is wider: after an erasure the listing holds **zero Tallybook files** — stranded check
  files and unknown kinds included, tolerating only a check file created by the same run's reauthentication
  while its own delete is in flight. A literal "zero files in `appDataFolder`" is not claimed (files without a
  `tallybookKind` are outside the boundary). `DriveErasure` counts check files apart.

## Decisions for the user (recorded here, none edits the README)

1. **After a Google erasure the phone signs out** (link back to guest, this device's token cleared) and
   lands on a fresh guest. The alternative is to stay linked and ask to reconnect.
2. **Erasure does not revoke Tallybook's Drive grant.** `revokeAccess` is account-wide: revoking it would
   make every other device hit "Drive permission needed" instead of the product's D3 choice ("Tus
   respaldos ya no están en Drive"), contradicting business logic. The completion message tells the
   person where they can remove the permission by hand and what that does on their other devices. An
   optional revoke step stays a backlog item.
3. **The flagged guest copy** (`guestPendingErase`: the moved data awaiting its first verified base) is
   treated as the account's data: Google erasure deletes it and names it in the confirmation; replacement
   deletes it only when it holds nothing beyond what the account holds, and refuses when it diverged.
4. **Replacement deletes this phone's protected copies** (the whole-copy choice's local copies of the
   account's data). They exist only on this phone, so the replacement confirmation says so explicitly
   when one exists. Alternative: refuse replacement while one exists.
5. **A destructive local exit exists**: "Quitar de este teléfono (se pierden los cambios sin respaldar)" with
   a second confirmation, from the refused/unreadable replacement screens, the pending-erase sheet when the
   owner cannot authenticate, and Profile when hidden account data is on the phone. It deletes the
   retained data (and the flagged guest copy) and consciously clears an unfinished-erase marker; the copy
   says Drive remnants are not touched.
6. Copy proposals (setting, signed-out card, replacement, erasure, removal) need the user's review; the
   retained record keeps only the owner's subject, so no screen can name the account.
7. **D3's local erase applies the replacement rule to a flagged guest copy**: a copy that holds nothing more
   goes with it, a diverged one refuses the erase (the D3 sheet says to back up again to finish passing it on;
   the explicit exit deletes it knowingly, naming it).
8. Erasing from a phone with no retained dataset is not offered; the Android system backup snapshot of the
   old guest file is not erased until its next backup run.

## Exit

- Host tests of every task; `./gradlew detekt ktfmtCheck`, `:shared:testAndroidHostTest`,
  `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`, the iOS test-source compile as the stage-2
  exit does (no simulator run); the single-device simulation at 200 seeds (`-Ptallybook.simSeeds=200`),
  the multi-device simulation at 200 seeds (`-Ptallybook.simWorldSeeds=200`) and the directed scenarios,
  including task12's matrix and task18's scenarios.
- Xiaomi (confirmed device; Google consent by hand), using the sync debug tools:
  - Access setting off (default): sign out → guest opens, Google data hidden; sign in with the same
    account → data back, backup resumes with no duplicate upload.
  - Access setting on: sign out → the same data stays open and editable, Profile shows the signed-out
    card; add a movimiento; force-stop and reopen (also in airplane mode) → still signed out, data
    intact, the inspector shows no cycle and no Drive request; sign in with the same account → the edit is
    published and verified.
  - Replacement: with an unsent edit made while signed out, sign in with another account → replacement
    refused with the reason and the "Quitar de este teléfono" exit offered; sign in with the original
    account, back up, sign out, sign in with the other account → replacement offered with the last backup
    date → confirm → the first account's local data is gone (`ls no_backup`), its Drive files untouched,
    the Drive consent continues in the same flow and the other account's association is offered.
  - Guest erase: fresh guest data and a CSV export; erase in airplane mode → empty guest, `databases/`
    holds one clean `tallybook.db`, `cache/exports` empty.
  - Google erasure: refused offline; the wrong account in the picker is refused and nothing changed; with
    the right account, the inspector reads zero Tallybook files, `no_backup` holds no Google database,
    Profile is guest and signed out, and Google's permissions page still lists Tallybook; hold
    `ErasureStep(1)` with the debug controls, press Home (ON_STOP) and force-stop → reopen shows the
    pending sheet, no new Drive file appeared, Retry completes; hold `ErasureStep(3)` likewise.
  - With the Android tablet linked to the same account first: after the Xiaomi erases, two foreground
    cycles on the tablet show the D3 sheet (not a permission prompt) and it never uploads on its own.
  - Destructive exit: with the pending-erase state and the wrong account, "Quitar de este teléfono" removes
    the Google database and the marker; Drive remnants stay.
  - iPhone (task5/task14): guest erase, then Xcode › Devices and Simulators › Download Container shows no
    `.db`, `-wal` or `-shm`, and the relaunch shows an empty guest. If no iPhone is connected the step
    stops and the user is asked; the rest of the stage does not wait for it.
- Final independent review of the whole increment B (stages 1–4, branch diff against `main`): Sonnet,
  high effort, adversarial, reading the spec and the code and challenging both; every finding is fixed
  with a test that failed before, or rejected with a reason in the task it affects; reruns only the
  affected checks. Then the user's acceptance on the Xiaomi (and the tablet for the multi-device part),
  then the parent session's pre-merge review.

Play readiness (production project, branding verification, public privacy/deletion pages, Play signing
client, Data safety) is a separate increment; see the
[README](../README.md#google-cloud-platform-configuration-and-play-readiness). Task17's erasure is the
in-app deletion pathway that increment will reference.
