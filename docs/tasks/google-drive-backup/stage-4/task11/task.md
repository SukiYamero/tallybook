# Stage 4 / Task 11 — `GoogleAccountErasure`: gate, marker, stop, Drive, local, sign out; resumable; owner-scoped

> **Superseded or reworked:** Reworked by [task25](../task25/task.md): online only, precondition then persisted plan, guest copy deleted early, auto-resume, silent completion after an offline wait, no facts. See [erasure-redesign.md](../erasure-redesign.md#5-the-erasing-device-online-only-drive-marker-first).

Blocks: task12, task15, task17. Blocked by: task3, task8, task9, task10.

## Goal

Erasing the signed-in owner's Google data removes that account's dataset from the phone and every Tallybook file
from that account's Drive, in an order that is safe to interrupt at any step, never re-uploads while unfinished,
leaves every other account's data and the guest untouched, and ends signed out, on the welcome screen with a clean guest behind it. Its crash and
block matrix is task12.

## Context

- D3's local erase (`GoogleDataErasure`) removes only the phone's copy and never touches Drive; this is the
  full-account version and reuses the local half (`RetainedDatasetEraser`, task3, scope `OwnerData(subject)`), the
  marker, gate and open policy (task8), fresh owner authentication (task9, the caller's step) and the Drive half
  (task10).
- **Scope**: the signed-in owner's data only. Locally: that subject's record, dataset, `convergedFrom` leftover,
  protected copies of those IDs, orphan databases **proven** to be that subject's (their `sync_state.ownerSubject`,
  task3), and that record's flagged guest copy. Never another subject's record, database or copy; the guest only
  when the owner's record is flagged. On Drive: the owner's own `appDataFolder`, as `DriveErasure` already does.
- Other devices of the same account get no erasure record (D3): after this erase their next two cycles find no base
  and pause `backups_missing`, and they show the D3 choice; nothing here changes that. Because a device that still
  holds data can "Volver a respaldar", erasing here does not stop another phone from recreating backups; the
  confirmation says so (task16).
- Decisions (tasks.md, for the user): after the erase the device signs out and lands on a fresh guest; the Drive
  grant is **not** revoked (account-wide, it would turn other devices' D3 choice into a permission prompt); the
  flagged guest copy is erased with the account's data; there is no local exit that skips this order.
- The window between the record's clear and the sign-out is **not** left open: `clear(ErasureCompleted)` sets the
  persisted `signOutPending` flag in the same edit (task8), and startup recovery finishes the sign-out before
  selection, so a kill there restarts on the welcome screen (link `Undecided`) over an empty guest with no association
  offer and no create.
- After the erase another account's dataset stays hidden until that account signs in: signing out clears the link, so
  nothing but the guest opens (user decision: sign-out goes to the welcome screen; there is no `last` pointer).

## Behavior

- `core/data/dataset/GoogleAccountErasure.kt` (app-level, bound in `datasetModule`):
  ```kotlin
  suspend fun preflight(): ErasePreflight  // read-only, no Drive call: NoRetained | NotSignedInAsOwner | Offline | Ready(owner, facts: RetainedFacts)
  fun erase(): Deferred<ErasureOutcome?>  // runTransition(EraseGoogleAccount); also resumes a pending one
  ```
  `ErasureOutcome`: `Erased` | `Incomplete(reason)` | `Refused(reason)` (`NotSignedInAsOwner`, `Offline`,
  `DriveUnavailable(GoogleAccessError)`, `LocalStorage`). A failed **marker write** (step 1) is `Refused(LocalStorage)`,
  not a thrown failure: nothing was changed, no erasure is pending and backups keep working, so the transition ends
  `Idle` and the UI says so (task16's own message); `Failed` (the transition's Retry state, whose copy says the erasure
  is pending) is reserved for failures **after** the marker is persisted. The owner is the linked `Google` account; its record must exist.
  `preflight` reads that record, the link, the network hint and `RetainedFactsReader` (task8: `hasProtectedCopy`
  of **this account's** IDs and `guestCopyState`) so the confirmation can name what will be deleted: with a guest
  claim set (`Moved`, `Diverged` or `Unknown`) the guest copy is erased in every case (`Diverged`: "con los datos que
  agregaste después"; `Unknown`, the guest or dataset could not be read: neutral wording "puede que también se
  borre…"); the confirmation is the person's consent. Preconditions checked before anything changes: the record is readable and
  present; the stored link is `Google` with the owner's subject; the network monitor reports available (a hint:
  a real Drive failure is still handled); and the first `list` through `VerifiedDriveTokens.forOwner` succeeds,
  which proves owner, Drive access and connectivity in one request. A failure returns `Refused`, with no gate, no
  marker, nothing deleted. The fresh interactive owner authentication (task9) is the caller's step right before
  `erase()`; this class relies on the silent verified token it leaves behind and never opens UI.
- Steps, each followed by `checkpoints.reached(ErasureStep(n))` where numbered:
  0. `ErasureGate.hold(subject)` (task8): from now no cycle of the owner's still-open coordinator can start or
     create or compact (an ON_STOP flush after the person taps Borrar publishes nothing). **The gate is scoped to
     this transition and this account**: a `finally` releases it on any exit before the marker is persisted (failed
     marker write, refusal, cancellation) and, once the marker is persisted, as soon as the owner's session is no
     longer `Open` (step 2); from then on the persisted marker is the lock. It is never held across an
     `Incomplete` outcome;
  1. marker: `retained.markGoogleErasePending(subject)` (skipped on resume) → n=1;
  2. stop everything that could upload: `datasets.close()` when the owner's dataset is the open session (cancels
     and joins the coordinator's jobs), then `ensureOpen(Guest)` → n=2. Completes at the next foreground
     if the Activity is stopped; only the person's confirmation starts it;
  3. **in-flight create**: read the owner's database `SyncState.staged` through a private driver (the file ID is
     persisted before the create request, so a create accepted by Drive after the cancel is known by ID) →
     `extraIds`; then `DriveErasure.erase(extraIds)` (task10): delete every Tallybook file of the owner's Drive,
     n=3 after the first delete, n=4 when the clean result is confirmed. `Incomplete` ends the transition with
     `Incomplete(reason)`, **keeps the marker** (not the gate), reports `ERASE_INCOMPLETE` (counts only); the
     transition is `Idle`, the owner's pending state is shown by the pending sheet (task16). A missing or
     unreadable dataset file (a resume) gives no extra IDs and is not an error;
  4. local: `RetainedDatasetEraser.eraseLocal(subject, OwnerData, alsoGuestCopy = (record.guestClaim != None),
     authority = ErasureCompleted, afterFile = { reached(ErasureStep(5)) })` deletes the owner's databases (dataset,
     `convergedFrom`, proven orphans), their protected copies, the guest copy when this record's claim is not
     `None` (the eraser closes the open guest session first and reopens a fresh guest at the end, task3, so no stale
     handle shows the deleted rows), the exports, and then **clears that record including the marker and sets
     `signOutPending = <this subject>` in the same edit** (authority `ErasureCompleted`; the eraser then releases the
     gate) → n=6;
  5. sign out locally: `accountLinks.signOut()` (link cleared to `Undecided`, this device's token cleared, the SDK credential
     state cleared) → n=7, then `clearSignOutPending()`. **No revocation** (see Context). A sign-out failure after a
     successful erase is reported and leaves the flag set: startup recovery retries it before selection; the data
     is already gone.
- Resume: the whole function is idempotent from the top. Marker already set → skip step 1; session not open → skip
  the close; listing empty → step 3 verifies and passes; dataset files already gone → `eraseLocal` is a no-op;
  record already cleared → only the owed sign-out remains (recovery's job, task8). Resuming requires the stored
  link to be the owner's; otherwise `Refused(NotSignedInAsOwner)` and task16 tells the person to sign in with that
  account. With the owner not signed in (another account linked, or signed out) the pending erase simply waits: it
  never blocks other accounts and has no local exit.
- Never uploads sync files: while the gate or marker holds there is no coordinator and no session **for the
  owner**; this class itself only lists, probes and deletes. A **sync file** in the "no upload" oracles of this
  task means a created file whose `tallybookKind` is `base` or `change`; the reauthentication's access-check file
  (task9) is not one and is the only create the flow may make. The **erasure's own oracle is wider**: the owner's
  Drive must end with zero files carrying any `tallybookKind` (task10), while files without one are never touched.
- Debug: `SyncDebugControls.DelayableCheckpoints` gains `ErasureStep(1)` … `ErasureStep(7)` (key `erasure_step_<n>`),
  so the Xiaomi acceptance can hold and kill the app at a step, including between the marker and the session close.
- Simulation seam (this task is the only owner of it): `SimDevice`'s graph binds `GoogleAccountErasure`,
  `ErasureGate` and the pieces it needs, and a helper `device.erase(reauthenticated = true)` runs `preflight` then
  `erase()`; one smoke test uses it (the matrix is task12).
- Telemetry: counts and enums only (task10's keys); no ID, email, subject or token anywhere, including `toString`
  of the outcome types.

## Tests (androidHostTest, real controller and file-backed datasets, MockEngine/FakeDrive; the crash matrix is task12)

- Happy path from a linked, open, dirty dataset: gate held before the marker, coordinator stopped before the first
  delete (order recorded), zero Drive files with any `tallybookKind` (check files counted apart), files, protected
  copies, record and marker gone, exports cleared, link `Undecided`, no revoke call exists, guest open and fresh; a
  Moneta-style file survives; gate released.
- **Other accounts untouched**: with a second account B's record, dataset, `convergedFrom` leftover and protected
  copies on the phone, erasing A leaves every B file unchanged and B's parsed record equal (not the whole DataStore document, which A's erase rewrites), B's dataset is still openable
  and syncs once B signs in; an orphan proven B's and an unprovable
  orphan survive; the guest survives unless A's record was flagged.
- Preconditions: offline, wrong or missing link, unreadable store, failing first `list` (401 twice, 403) →
  `Refused`, gate not held, marker not set, nothing deleted, session still open and linked.
- Preflight reports `Moved` / `Diverged` / `NotPending` and `hasProtectedCopy` from real files, for this account only.
- Staged ID read: a dataset with a staged file ID gives that ID to `DriveErasure` even though no listing shows it.
- Partial failure: delete #k fails → `Incomplete`, marker kept and **gate released**, `ERASE_INCOMPLETE` raised once;
  `erase()` again finishes; meanwhile B's dataset opens and publishes (the pending erase blocks only A).
- Gate scope (see task8's tests, repeated through the real class): a failing marker write → `Refused(LocalStorage)`
  (not `Failed`), gate released, session still linked and publishing, nothing pending; **the next tap** re-holds the gate
  and completes; a failure **after** the marker (for example the session close) → `Failed` whose Retry resumes;
  cancellation before
  the marker releases it.
- Kill at `ErasureStep(6)` and at `(7)` (`KillPlan` + restart, as in task12): the restart lands on the welcome
  screen (`AppStartupUiState.Onboarding`) over an empty guest, the flag cleared, the selection `OpenGuest(offerAssociation = false)`, no association sheet state and no
  Drive create.
- **Flagged guest copy**: the owner's record claim `Moved` and, separately, `Diverged`: after the erase the open guest is a
  **new epoch** (the guest session was closed before the file delete and reopened after), its file recreated with
  seed-only rows, no stale row visible; a claim of **another** account's record leaves the guest untouched.
- Debug: the Sync tools gain a debug-only action "Reset device account store" that discards an unreadable retained
  document (task2's failure state) after a confirmation, so a developer is not forced to clear app data; bound only by
  `syncDebugModule`, never in release.
- Telemetry privacy fixture as task10, for every event this class raises.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
