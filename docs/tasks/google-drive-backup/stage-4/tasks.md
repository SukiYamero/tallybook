# Stage 4 — Several accounts, sign-out and erasure

Objective: several Google accounts can each keep their own dataset on one phone, so signing in as another account
never touches the first one's data; signing out returns to the welcome screen and keeps the account's data hidden; the
guest data that moved into an account stays locked in as a safety copy until its first backup verifies; and the
person can erase their data: the guest data offline with one confirmation, the Google data (phone and every
Tallybook file in that account's Drive) online only, with two confirmations and a fresh owner authentication, leaving
a Drive erase marker so the account's other devices erase their own data too. Product rules:
[Access, association and backup](../../../business-logic.md#access-association-and-backup).
Architecture: [README](../README.md#architecture). Execution rules (Sonnet, high effort, one task per subagent,
checkpoints): [README](../README.md#execution-rules).

**The erasure redesign ([erasure-redesign.md](erasure-redesign.md), tasks 19–33) is the authority for the erasure,
the guest claim and the sign-out lock.** Where a task's "Approved addition" or "As built" differs from it, the
addition wins: it was decided later. Tasks 5, 7, 8, 10, 11, 12, 15, 16, 17 and 18 carry a note at the top that points
there; their bodies are the original plans, not what was built.

Stage 4 executes after stage 3 has landed and is written against it: it relies on `SyncState.hasBase`,
`RetainedDatasetRecord.convergedFrom`, `ProtectedCopyStore` (the whole-copy choice's local copies under
`noBackupFilesDir/protected-copies`), `DatasetConvergence(Trigger)`, `SyncCoordinator.exclusive`, the whole-copy
choice gateway, `DatasetIdFactory` and the `SimWorld` harness. Where it extends a stage-3 file the task says so.

**Sign-out goes to the welcome screen** (user decision, 2026-12-09): it clears the link (`Undecided`), so the app
asks "Continuar con Google" / "Continuar como invitado" again; the signed-out account's dataset stays on the phone,
hidden and untouched (record, outbox, files), and resumes when the same account signs in again. A completed Google
erasure lands on the same screen. **There is no account replacement**: the retained record is per account (task2) and
the destructive local exit is not built. Tasks 1, 6 and 13 carry a note on what this decision removed from their
original plan.

Every task ends with an installable, working app: the domain tasks add no entry point, and each UI task is the only
one that makes its behavior reachable. Nothing is reachable on iOS that task4 has not made work.

| Task | Unit | Blocked by |
| --- | --- | --- |
| [task1](task1/task.md) | **Superseded, removed:** an access state on sessions | stage 3 |
| [task2](task2/task.md) | Per-account retained store (one versioned document, guest claim), migration of the single-record keys, every caller re-pointed, recovery and guest erase made multi-record-safe | task1 |
| [task3](task3/task.md) | Shared local erase: transition kinds and copy, exports eraser, owner-scoped eraser, per-account protected copies, D3 erase rebuilt | task1, task2, task6 |
| [task4](task4/task.md) | iOS guest database path: verified `exists` and `deleteDatabase` (iPhone) | — |
| [task5](task5/task.md) | `GuestErasure` (offline, confirmation only); **simplified by task32** (no claim can exist) | task3 |
| [task6](task6/task.md) | Multi-account startup selection, per-record file-missing, claim suppression in the association; mismatch guard and `Blocked` removed (the rest **superseded: removed**) | task1, task2 |
| [task7](task7/task.md) | Guest claim: diverged state; **superseded by task32** (`None \| Moved`) | task2, task6 |
| [task8](task8/task.md) | Per-account erase marker, `ErasureGate`, open policy, `ErasePending`, sign-out pending, clear authority; its guest-copy state and D3 refusal **removed by task32** | task3, task6, task7 |
| [task9](task9/task.md) | `OwnerReauthentication` | — |
| [task10](task10/task.md) | `DriveErasure`; **reworked by task24** (marker first, persisted plan) | — |
| [task11](task11/task.md) | `GoogleAccountErasure`; **reworked by task25** (online only, guest copy, auto-resume) | task3, task8, task9, task10 |
| [task12](task12/task.md) | Account-aware single-device simulation harness and erasure matrix; **matrix reworked by task28** | task11 |
| [task13](task13/task.md) | **Superseded, removed:** Profile access setting and signed-out card | task1, task6 |
| [task14](task14/task.md) | Guest erase UI in Profile | task4, task5, task13 |
| [task15](task15/task.md) | Erasure flow view model; **replaced by task26** | task3, task9, task11 |
| [task16](task16/task.md) | Erasure UI, Profile wiring; **replaced by task26** (two dialogs and the offline row) | task14, task15 |
| [task17](task17/task.md) | After-erasure multi-device scenarios; **replaced by task29** | task11, task12, stage-3 tasks 23–27 |
| [task18](task18/task.md) | Documentation sync; **replaced by task30** | task1–task17 |
| [task19](task19/task.md) | Erase marker model, packed IDs, lenient attribution, `SyncFile` variants, `createEraseMarker`, the `SyncRemote` fakes, telemetry symbols, sink | tasks 1–17 |
| [task31](task31/task.md) | Exports scoped to their owner | — |
| [task20](task20/task.md) | `DeviceModel` | task19 |
| [task21](task21/task.md) | `OwnerDrive.listing()`, marked IDs hidden everywhere, `TargetErased`, debug plant | task19 |
| [task32](task32/task.md) | Claim simplification: `None \| Moved`, migration, facts removal, D3 without refusals | — |
| [task22](task22/task.md) | Cycle: marker check before the analysis, one post-upload re-list, sweep, `MarkersOnly` | task21 |
| [task23](task23/task.md) | The reaction: persisted intent, finisher, silent transition, notice, `OwedSignOut` typed | task19, task31, task32 |
| [task24](task24/task.md) | `DriveErasure` rework, `ErasureSteps`, every literal-step test site | task19, task21 |
| [task25](task25/task.md) | `GoogleAccountErasure` rework, persisted plan, guest-copy step, auto-resume, silent completion | task20, task23, task24, task32 |
| [task26](task26/task.md) | Erasure UI: info-icon row, two dialogs, no sheets | task25 |
| [task28](task28/task.md) | Single-device simulation matrix | task25 |
| [task27](task27/task.md) | The reaction's notice and snackbar; the erase-completed notice at the account's next sign-in | task23, task26 |
| [task33](task33/task.md) | Sign-out lock (logic and the two Profile messages) | task23, task26, task32 |
| [task29](task29/task.md) | Multi-device world: the erase, the reaction, the required flow | task22, task23, task25, task28, task33 |
| [task30](task30/task.md) | Documentation sync | all |
| [task34](task34/task.md) | A dataset that needs a newer app ends on "update required", not a Retry (found on the device run) | — |
| [task35](task35/task.md) | Debug "Wipe all Drive files" with no dataset open (found on the device run) | — |

Waves: A = task19, task31, task4, task9 · B = task20, task21, task32 · C = task22, task23, task24 · D = task25 ·
E = task26, task28 · F = task27, task33 · G = task29 · H = task30, then the dead-code sweep and the device exit ·
I = task34, task35 (found at step 3 of the device run; the run resumes after they merge).
Tasks 1–18 ran before the redesign in their own waves (task1; task2; task6; task3, task7, task13; task5, task8;
task11, task14; task12, task15; task16, task17).

Within a wave no two tasks edit the same file; the ownership of tasks 19–33 is in the
[redesign](erasure-redesign.md#tasks). The registries (`di/AppModules.kt`, the Koin module files and
`core/model/DataOperation.kt`) belong to the orchestrator: a task states the lines it needs and the orchestrator applies
them after the wave. Docs: only task30 edits `docs/business-logic.md`, the README, `docs/features/*.md` and
`docs/backlog.md`.

## Oracle vocabulary

- A **Tallybook file** is a Drive file with a `tallybookKind` property, whatever its value (`base`, `change`,
  `access-check`, `erase-marker`, an unknown kind). `DriveSyncRemote` drops files without one (Moneta's, anything
  else), so they are never listed, never touched and never counted.
- A **sync file** is a created or listed Tallybook file whose kind is `base` or `change`. "No upload while an erasure is
  pending" and "no create" assertions are about sync files: the access verifier's temporary check file (`access-check`,
  see [task9](task9/task.md)) may be created by the reauthentication, and the erase marker by the erase itself.
- The **erasure oracle** is: after an erasure the owner's listing holds **zero Tallybook files except erase markers**
  (stranded check files and unknown kinds included, tolerating only a check file created by the same run's
  reauthentication while its own delete is in flight), and the readable marker names every dataset the erase froze. A
  literal "zero files in `appDataFolder`" is not claimed (files without a `tallybookKind` are outside the boundary).
  `DriveErasure` counts check files apart.
- The **local erasure oracle** is per account: after account A's erasure none of A's record, databases (recorded,
  `convergedFrom`, proven orphans), protected copies (by owner tag), exports or moved guest copy remains, and **every
  file of any other account, and the guest's own, is byte-identical and its parsed record equal** to before (the
  oracles compare B's parsed record and B's files, never the whole DataStore document, which any erase rewrites).

## Design decisions recorded here

- **One versioned document per device** holds all records (task2): a single `DataStore.edit` makes every change atomic;
  a corrupt or invariant-violating document is a failure, never "no records".
- **The guest claim is `None | Moved`** (task32). `Moved`: the guest's rows moved into one account's dataset and wait for
  its first verified backup. While it is held, **sign-out and another account's sign-in are refused** with one of two
  messages chosen by the network at the tap (task33), and the guest cannot be used; the claim clears when the first
  base verifies, and every erasure of that account deletes the moved guest copy, unreadable included. Claims that
  earlier builds left on any record but the linked account's are released at startup, keeping the guest data.
- **Sign-out clears the link** (user decision): `AccountLinkRepositoryImpl.signOut()` removes the stored link, so the
  link is `Undecided`, the welcome screen shows and selection opens the guest with no offer. Only the linked account's
  record ever opens, so a signed-out account's dataset stays hidden until that account signs in again. Startup recovery
  finishes a former file only for the linked account.
- **Protected copies carry an owner tag** in their file name (`<ownerTag>-<datasetId>-<timestamp>.tallybook.gz`, first 16
  hex of SHA-256 of the subject), so they stay attributable after a convergence. CSV exports live under a per-owner
  folder (task31) for the same reason.
- **Erase locks are per account** (marker, gate, open policy): A's unfinished erase never stops B's dataset from
  opening or syncing.
- **The Drive erase marker replaces "no cross-device erasure record"** (D3 is now only for backups that vanish without a
  marker): written before anything is deleted, never removed, it hides the datasets it names from every listing and
  makes the account's other devices react (a persisted intent, one notice, unsent edits lost).
- **Orphan attribution requires proof**: an unrecorded database is deleted only if its own `sync_state.ownerSubject`
  is the erasing account; otherwise it is kept.

## Decisions for the user (final, as decided)

1. **Profile "Borrar datos"** erases everything of the signed-in account: this phone's dataset for it and every
   Tallybook backup in its Drive. It is **online only**, and the row says so when offline. Two plain dialogs, then the
   account chooser, then the erase; it ends on the welcome screen.
   Tallybook's Drive grant is **not revoked** (it is account-wide); the rule lives in `business-logic.md` only.
2. **An interrupted erase resumes by itself**, with nothing to press. Reopened online it shows "Estamos
   borrando tus datos de este teléfono y de tu Drive." and lands on the welcome screen. After an offline wait it
   finishes **silently** on the guest the person kept using; the notice "Tus datos fueron borrados" waits for that
   account's next sign-in (task25, task27). The reaction on other devices shows no progress text.
3. **The migration lock** (task33): sign-out is refused while moved guest data has no verified backup, with the user's
   own wording offline and a second approved message otherwise. Erasing the account is never blocked.
4. **No account replacement.** Several accounts keep their own datasets on the phone; signing in as B never deletes A's
   data, protected copies or unsent changes. For B: B's local dataset, else join B's Drive dataset, else a new dataset.
5. **No destructive local exit** ("Quitar de este teléfono"), no `discard()`, anywhere. Consequence: an account the
   person can no longer sign in to keeps its hidden data on the phone until they clear the app's data in Android
   settings (Settings → Apps → Tallybook → Storage → Clear data), which also removes every other account's and the
   guest's local data.
6. No screen names the account (the record keeps only the subject). The guest-erase copy is **approved**: entry and
   title "Borrar datos de invitado", and a body that mentions nothing else.
7. Erasing from a phone with no local dataset for the account is not offered; the Android system backup snapshot of the
   old guest file is not erased until its next backup run.
8. **Erase failures before anything changes** are a refusal ("No pudimos empezar el borrado…"), not a pending erasure.
9. **Sign-out goes to the welcome screen** (decided 2026-12-09): no setting, no signed-out card, no confirmation text,
   snackbar or notice; the signed-out account's data stays hidden on the phone and returns when the same account signs
   in again.

## Accepted risks (decided)

- **Storage growth**: hidden accounts' datasets accumulate (about 91 B per movimiento; 10k movimientos about 0.9 MB per
  account) and nothing in the app removes one except that account's own erasure or Android's Clear data.
- **Hidden unsent edits wait indefinitely**: an account's unsent changes publish only when that account signs in again.
- **Unattributed orphans are kept**: an unrecorded database whose owner cannot be proven is never deleted by an erasure.
- **The publish-race residual**: Drive has no conditional create or lock, so a file accepted after the erase's last check
  can stay (hidden from every device, unable to bring data back) until some device of the account lists again. It
  cannot be tested away; `sync.erase.strayRemoved` shows the removals.
- **A corrupt marker is reported, not acted on**: it never erases and never pauses sync, so devices of that account fall
  back to the D3 choice.
- **Unsent edits of another device are lost** when the reaction erases its data.
- **Markers are never removed** by the app (about 600 bytes each); housekeeping is a backlog item.

## Exit

- Host tests of every task; `./gradlew detekt ktfmtCheck`, `:shared:testAndroidHostTest`,
  `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`, the iOS test-source compile as the stage-2 exit does
  (no simulator run); the single-device simulation at 200 seeds (`-Ptallybook.simSeeds=200`), the multi-device
  simulation at 200 seeds (`-Ptallybook.simWorldSeeds=200`) and the directed scenarios of tasks 28 and 29.
- **Dead-code sweep**, after task26 and task30 and before the device exit: nothing from the superseded decisions
  survives (the removed access state and setting, the diverged claim, the D3 refusals, `BusyLabel`, the claim sheet and
  the explain, completion and pending sheets); only absence tests and the `diverged` parse alias may remain. Every
  string key in `composeResources` is referenced from code; in the files stage 4 touched, no public or internal class,
  function or DI binding has zero callers outside tests; no test exercises only removed behavior; no debug hook or
  checkpoint remains for a step that no longer exists. The report lists what was found and what was removed.
- **Device exit** on the Xiaomi and the Android tablet, both linked to the same account with data; Google consent by
  hand; a single connected device confirmed before each install; no simulators. **The user turns airplane mode on and
  off by hand; no `adb` setting is changed.** Checkpoints are held with the sync debug controls
  (`ErasureSteps.DriveMarker`, `FirstDelete`, `LocalFiles`).
  1. **Names**: on both devices confirm `Settings.Global.DEVICE_NAME` is non-blank on MIUI and on the tablet (Settings →
     About phone, or the read-only `adb shell settings get global device_name`), and record what the fallback would
     show (`ro.product.manufacturer`, `ro.product.model`). The other device's notice must show exactly that name.
  2. **The row**: online, Profile shows the "Borrar datos" button; with airplane mode on it is the non-interactive info
     icon with "Para borrar tus datos se requiere conexión a internet" (not focusable as a button, TalkBack reads the text); back online it is a
     button again. The guest erase works offline.
  3. **Erase on the Xiaomi (online)**: "Borrar datos" → dialog 1 → "Continuar" → dialog 2 → "Borrar" (busy) → the account
     chooser (a wrong account is refused and nothing changes) → progress → the welcome screen, with no other screen
     or link. Inspector: exactly the marker file, no base or change; the phone holds no dataset,
     protected copy, leftover or export of the account, while the guest's and other accounts' exports remain; Google's
     permissions page still lists Tallybook. A connection that drops between the dialogs shows the offline message and
     changes nothing.
  4. **Auto-resume**: hold `DriveMarker` and force-stop → reopen shows "Estamos borrando tus datos de este teléfono y de
     tu Drive." and ends on the welcome screen, with no sheet and no buttons; repeat for `FirstDelete` and `LocalFiles`.
     **Offline resume**: force-stop at `FirstDelete`, the user enables airplane mode, reopen → the guest is usable with
     nothing about the erase shown, the account's dataset does not open and nothing of it syncs, and guest edits made now
     survive; the user disables airplane mode → the erase finishes silently without leaving the guest (no welcome screen,
     no second marker); signing in with the same account then shows "Tus datos fueron borrados" / "Terminamos de borrar
     tus datos de este teléfono y de tu Drive." / "Entendido" (it returns after a force-stop until "Entendido", and never
     shows with another account), and the sign-in then continues normally.
  5. **Guest copy and the lock**: A links and moves guest data (hold the first base with the debug delay): "Cerrar
     sesión" is refused online with "Todavía no terminamos de pasar tus datos a tu cuenta…" and offline with "Conéctate a
     internet para terminar de pasar tus datos a tu cuenta…"; "Borrar datos" of A still works and deletes the guest copy
     first (the guest that opens afterwards is empty); with the claim cleared (first base verified) sign-out works.
  6. **The tablet reacts**: foreground it after the Xiaomi's marker exists → no progress screen, the welcome screen with
     "Tus datos fueron borrados / Se borraron desde tu otro dispositivo ({Xiaomi name})"; force-stop before "Entendido"
     → the dialog returns; "Entendido" clears it for good; its guest is intact; an injected failure shows the snackbar
     "No pudimos terminar de borrar tus datos. Inténtalo de nuevo." with "Reintentar".
  7. **Offline return**: recreate the data, erase on the Xiaomi; the user puts the tablet in airplane mode, edits on it,
     reopens: it still shows its data; back online it reacts and the edit is gone.
  8. **Required flow**: after the Xiaomi's erase, sign in on it with the same account and create a new dataset (Drive
     holds only the marker, so the app creates one); the tablet (not yet reacted) opens → notice → "Entendido" →
     welcome; sign in on the tablet → the normal join offer for the NEW dataset → join; edits flow both ways; the old
     marker causes no reaction and no offer of the new dataset as erased.
  9. **Corrupt marker** (debug plant): no reaction, backups continue, one event. Repeat steps 3 and 6 with the roles
     swapped.

  The iPhone is deferred by the user's decision (2026-12-09) to the backlog item "iOS physical end-to-end": the guest
  erase with the Download Container check, the relaunch to the welcome screen and the `NativeDatabasePathTest` run.
  Every stage-4 check still includes `:shared:compileKotlinIosArm64` and the iOS test-source compile.
- Final independent review of the whole increment B (stages 1–4, branch diff against `main`): Sonnet, high effort,
  adversarial, reading the spec and the code and challenging both; every finding is fixed with a test that failed
  before, or rejected with a reason in the task it affects; reruns only the affected checks. Then the user's acceptance
  on the Xiaomi (and the tablet for the multi-device part), then the parent session's pre-merge review.

Play readiness (production project, branding verification, public privacy/deletion pages, Play signing client, Data
safety) is a separate increment; see the
[README](../README.md#google-cloud-platform-configuration-and-play-readiness). The Profile erase (tasks 25 and 26) is
the in-app deletion pathway that increment will reference.

## Exit evidence

**Host evidence.** Recorded on `c037bec2`, run against the full feature branch:
- `:shared:testAndroidHostTest -Ptallybook.simSeeds=200 -Ptallybook.simWorldSeeds=200`: 4030 tests, 0 failures, 1 skipped. This includes the multi-device erasure world and the single-device matrix.
- detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`, `:shared:compileTestKotlinIosSimulatorArm64` and `:shared:compileAndroidDeviceTest` all pass.

**Boundary review.** Two independent reviewers covered the stage: one on the sync core, one on dataset state and the UI. They raised no critical findings. Every important and minor finding is fixed, with fail-first tests, in the merges `880e5313` and `c037bec2`.

**Device evidence (2026-12-10).** Xiaomi `aaa9cea2` (POCO F3) and nubia tablet `PDNP05J000101067` (NP05J), both
on physical hardware. The final build is `ee7d59aa` (code) / `fc72fb85` (docs). Evidence (screenshots, accessibility
dumps, `TallybookSync` and `TallybookAuth` logs, DB copies) is in the session scratchpad `run/` folder.
- **Upgrade:** a guest expense created on main `310f204e` (schema 13) survived the branch install, as schema 14 with
  the same row id and `integrity_check` ok.
- **Steps 1–9 passed:**
  1. Names: "POCO F3" and "NP05J".
  2. The offline row, showing the approved copy "An internet connection is required to erase your data".
  3. The erase on the Xiaomi, including a connection drop between the dialogs. The phone kept nothing of the
     account. Drive kept only the marker. The Google permissions page still lists Tallybook, as the user
     confirmed.
  4. Auto-resume after kills at steps 4, 5 and 7, plus the offline resume (silent finish in the guest, then the
     completion notice on the next sign-in, which returned after a force-stop).
  5. The guest copy and the lock:
     - Sign-out is refused offline and online with the approved texts.
     - An erase with an unverified claim deletes the guest copy first.
     - Sign-out works once the first base verifies.
  6. The tablet reacts with the notice naming the other device and survives a force-stop.
  7. The offline return: the edit stays offline and is erased on return.
  8. The required flow: a new dataset is created and joined, and edits flow both ways.
  9. A corrupt marker causes no reaction and is reported once. The swapped erase includes the wrong-account
     refusal on the tablet, and the Xiaomi reacts.
- **Device-only Compose tests:** 25/25 on the Xiaomi (`ErasureDialogsTest` 9, `ErasedElsewhereNoticeHostTest` 8,
  `GuestEraseDialogTest` 4, `TallybookBusyButtonTest` 3, `DatasetTransitionHostTest` 1). They had never run
  before: a commonTest name with an apostrophe broke dexing, and `installAndroidDeviceTest` reinstalled a stale
  APK (fixed in `ee7d59aa`; the check is now in AGENTS.md and docs/README.md).
- **Phone-only review items:**
  - The welcome screen after an in-process sign-out or erase (steps 3 and 5): confirmed.
  - No dialog left over during an auto-resume (step 4's frames): confirmed.
  - Network flicker (steps 2, 3 and 4): confirmed.
  - A refused guest copy: confirmed. "Erase guest data" is hidden while a `Moved` claim is unverified.
  - TalkBack on "Estamos borrando…": **not checked by hand on the phone, by the user's decision.** It is covered by
    task38's host test (content hidden from accessibility behind blocking screens, working text a polite live
    region) and by the device Compose tests.
- **User decision (2026-12-10), J0 of the final review:** sign-out stays allowed during the offline wait of an
  interrupted Google erase; the behavior is unchanged. Accepted consequence: the erase waits until that account
  signs in on this phone again, and then the visible resume runs ("Estamos borrando…", then the welcome screen).
  Until then the account's Drive backups stay, nothing of it opens or syncs, the record stays erase-locked and
  Drive tokens stay subject-bound. Recorded in business-logic.md. The iPhone stays deferred to the backlog.
- **Tasks found and fixed during the run**, each with a fail-first test, an adversarial review and the combined
  gate:
  - [task34](task34/task.md): a dataset that needs a newer app ends on "update required".
  - [task35](task35/task.md): the debug wipe of every Tallybook Drive file.
  - [task36](task36/task.md): the connection is checked at the final Erase tap.
  - [task37](task37/task.md): a dataset's SQLite lock file is deleted with it.
  - [task38](task38/task.md): screen readers cannot reach the app behind a blocking screen.
  - [task39](task39/task.md): owner re-auth takes the silent Drive grant, and interactive calls wait for the
    activity (proven on the tablet with `TallybookAuth: op=authorizeDrive error=Unavailable state=STARTED`).
  - The approved copy change for `erasure_requires_connection`.
- **Host gate on the final code** (`ee7d59aa`): 4113 tests, 0 failures, 1 skipped. detekt, ktfmtCheck,
  `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`, `:shared:compileTestKotlinIosSimulatorArm64` and
  `:shared:assembleAndroidDeviceTest` pass. The 200-seed sims last ran on task34's tree; no sync or erasure code
  changed after it except task39's re-auth (host-tested).
- **Open follow-ups** (not blocking the exit):
  - `SyncCoordinator` skips `guestErase.cycleCompleted()` while a convergence is held, so a pending guest erase
    waits.
  - Keyboard focus and Back under a blocking overlay (task38 covers screen readers only).
  - Old orphan `.lck` files from before task37 are not swept.
  - task37's `runCatching` could be narrowed to `IOException`.
  - The tablet needs the final build installed when it is reconnected.

**Final-review wave J (2026-12-10).** From the final independent review of increment B. Each task had a fail-first
test, an adversarial review and a combined-tree gate before the branch moved.
- [task40](task40/task.md): an update-required join is remembered per account across launches. The record holds
  the dataset, its file IDs, the schema and the build. It is swept to the linked account, and opening the offer
  bypasses it. The newer-app convergence hold clears when a held file goes or a new base appears. It had two
  reviews.
- [task41](task41/task.md): the dead pause branch is removed. A guest erase may complete after a held cycle, and
  `GuestEraser.eraseIfBackedUp` still decides.
- [task42](task42/task.md): auth-log no-PII tests and a narrowed lock-file catch.
- [task43](task43/task.md): the erasure resumer is serialized, erasure holds are owned tokens, and preflight does
  nothing on an erased-elsewhere record.
- [task44](task44/task.md): Back is consumed and keyboard focus is trapped behind a blocking screen.
- Recorded, not fixed: orphan `.lck` files from before task37 exist only on dev devices (B never shipped), so no
  sweep was added.
- Gate on the final tree (`bd5a96dd`, identical to task40's tested head): 4213 tests, 0 failures, sims 200/200.
  detekt, ktfmtCheck, `:androidApp:assembleDebug`, both iOS compiles and `:shared:assembleAndroidDeviceTest` pass.

**Wave-J review fixes and device re-check (2026-12-10).**
- [task45](task45/task.md) is merged, from the wave-J review:
  - A Google erase refused because another party holds the account stays silent only when the record carries
    the erased-elsewhere intent. Otherwise it shows "No pudimos empezar el borrado…" (M1).
  - The update-required records keep the files of the listing that actually failed (M2).
  - A Retry that waits behind a silent resume is a known UX limit, recorded in task43 (M3).
- Final gate: 4214 tests, 0 failures, sims 200/200. detekt, ktfmtCheck, `:androidApp:assembleDebug`, both iOS
  compiles and `:shared:assembleAndroidDeviceTest` pass.
- The device re-check ran on the Xiaomi, on build `4e609412`, after wave J:
  - Sign-in, sign-out and two Google erases passed. Each erase ended on the welcome screen, with nothing of the
    account left on the phone.
  - During a held, user-started erase, three hardware Back key presses and the user's Back gestures changed
    nothing: the final dialog stayed in its busy state and the erase finished.
- **Back on the bare "Estamos borrando…" screen of a resumed erase is host-tested only** (task44). A user-started
  erase keeps the busy final dialog on top, which ignores Back, so the overlay handler's real OS path was not
  reached on the phone. The risk is low, by decision: if Back reached the activity during a resume, the persisted
  plan would resume on the next open, and no data is at stake.

### Device run status

The device run finished on 2026-12-10; see "Device evidence" above. The log below records how it got there.

**2026-12-10 progress**
- **Step 0:** done. Both serials were confirmed. The tablet held only the legacy store, with no pending erase. App data was cleared on both.
- **Upgrade step:** passed on the Xiaomi. A guest expense created on main `310f204e` (schema 13) survived the branch install: schema 14, same row id, `integrity_check` ok.
- **Linking the tablet:** the join of the old Drive dataset failed with "We couldn't join your data". Its base was written by a schema-16 dev build. The join refused it safely (guest kept, no record) but offered a Retry that cannot succeed (task34). The debug wipe needs an open dataset (task35), and Drive's web "Manage apps" lists no Tallybook entry. The run resumes after wave I merges: reinstall both devices (keeping data), run "Wipe all Drive files", Retry on the tablet, link the Xiaomi, then exit steps 1–9.

- **Wave I merged** (`7a80baed`) and installed on both devices with data kept. The tablet showed the new update-required sheet, the debug wipe deleted 2 files (0 Tallybook files left), and a cold restart created the fresh dataset `13bfa4f7`. The Xiaomi joined it with its guest expense, and the guest copy was erased after its first acknowledged upload. Exit step 1 is done (names "POCO F3" and "NP05J"). Step 2's offline row was checked.
- **Copy change approved during the run:** the offline Profile row (`erasure_requires_connection`) now reads "Para borrar tus datos se requiere conexión a internet" (en: "An internet connection is required to erase your data"). The devices show the old text until the next install. The final device pass must show the new text.

- **User decision (2026-12-10):** during the offline wait of an interrupted Google erase, Profile stays as it is: the account row with "Sign out", no backup line, no erase entry. It is not changed to look like guest. The run still checks that "Sign out" in that state is safe.

The original resume plan, kept for reference:

**Already done**
- **Code:** the stage-4 code, reviews, checkpoint fixes and the increment-B cleanup are merged at `4808c58a`. On that tree, the host suite passes 4024 tests with 0 failures (sims at 200/200), and `verifySqlDelightMigration`, the iOS main and test compiles, and `compileAndroidDeviceTest` all pass.
- **Approvals:** the user has authorized clearing the app data on both phones (both Google sign-ins are then redone by hand). The user has also authorized a one-time wipe of Tallybook's hidden appDataFolder in Drive on the test account, using the debug "Wipe Drive" tool after re-linking. That wipe is needed because the schema is now 14, and dev-build files at schema 15/16 would read as "update required".
- **Xiaomi `aaa9cea2`:** checked read-only. It holds only a legacy single-record retained store and no pending erase.
- **Tablet `PDNP05J000101067`:** not connected yet.
- **Main build for the upgrade step:** built from main `310f204e` in the detached worktree `.claude/worktrees/main-upgrade-build`, at `androidApp/build/outputs/apk/debug/androidApp-debug.apk`.

**Resume from here**
1. **Step 0:** confirm both serials with `adb devices -l`. Read-only, check the tablet for a pending erase. Then clear the app data on both devices (`adb -s <serial> shell pm clear com.kurobello.tallybook`).
2. **Upgrade step:** on one phone, install main's APK, create guest data, then install this branch's APK over it. Confirm the guest data survives the 13→14 migration.
3. **Install and link:** install this branch on both devices. The user links the same Google account on each and grants Drive consent. Run "Wipe Drive" once, from one device. Then rebuild data and let both devices sync.
4. **Exit steps 1–9 above.** Record evidence per step: screenshots in the scratchpad, inspector output, and DB checks.
5. **Device-only Compose tests:** `ErasureDialogsTest`, `ErasedElsewhereNoticeHostTest`, `GuestEraseDialogTest`, `TallybookBusyButtonTest` and `DatasetTransitionHostTest`.
6. **Phone-only review confirmations:**
   - the welcome screen after an in-process sign-out;
   - TalkBack on "Estamos borrando…";
   - no dialog left over during an auto-resume;
   - behaviour under network flicker;
   - a refused guest copy.
