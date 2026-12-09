# Stage 4 / Task 11 — `GoogleAccountErasure`: gate, marker, stop, Drive, local, sign out; resumable

Blocks: task12, task16, task18. Blocked by: task3, task7, task9, task10.

## Goal

Erasing the Google data removes the retained dataset from the phone and every Tallybook file from the
account's Drive, in an order that is safe to interrupt at any step, never re-uploads while unfinished, and
leaves the device as a clean guest. Its crash and block matrix is task12.

## Context

- D3's local erase (`GoogleDataErasure`) removes only the phone's copy and never touches Drive; this is the
  full-account version and reuses the local half (`RetainedDatasetEraser`, task3), the marker, gate and open
  choke point (task7), fresh owner authentication (task9, the caller's step) and the Drive half (task10).
- Other devices of the same account get no erasure record (D3): after this erase their next two cycles find
  no base and pause `backups_missing`, and they show the D3 choice; nothing here changes that. Because a
  device that still holds data can "Volver a respaldar", erasing here does not stop another phone from
  recreating backups; the confirmation copy says so (task17).
- Decisions (tasks.md, for the user): after the erase the device signs out and lands on a fresh guest; the
  Drive grant is **not** revoked (account-wide, it would turn other devices' D3 choice into a permission
  prompt); the flagged guest copy is erased with the account's data.
- The window between the record's clear and the sign-out is **not** left open: `clear(ErasureCompleted)` sets the
  persisted `signOutPending` flag in the same edit (task7), and startup recovery finishes the sign-out before
  selection, so a kill there restarts signed out on an empty guest with no association offer and no create.

## Behavior

- `core/data/dataset/GoogleAccountErasure.kt` (app-level, bound in `datasetModule`):
  ```kotlin
  suspend fun preflight(): ErasePreflight  // read-only, no Drive call: NoRetained | NotSignedInAsOwner | Offline | Ready(owner, guestCopy: GuestCopyState, hasProtectedCopy: Boolean)
  fun erase(): Deferred<ErasureOutcome?>  // runTransition(EraseGoogleAccount); also resumes a pending one
  ```
  `ErasureOutcome`: `Erased` | `Incomplete(reason)` | `Refused(reason)` (`NotSignedInAsOwner`, `Offline`,
  `DriveUnavailable(GoogleAccessError)`). `preflight` reads the record, the link, the network hint and
  `RetainedFactsReader` (task7: `hasProtectedCopy` and `guestCopyState`, `Moved`/`Diverged`/unreadable-as-diverged) so the confirmation
  can name what will be deleted: with the flag set the guest copy is erased in either case (Diverged says "con
  los datos que agregaste después"); the confirmation is the person's consent. Preconditions checked before
  anything changes: the record is readable and present; the stored link is `Google` with the owner's subject;
  the network monitor reports available (a hint: a real Drive failure is still handled); and the first
  `list` through `VerifiedDriveTokens.forOwner` succeeds, which proves owner, Drive access and connectivity in
  one request. A failure returns `Refused`, with no gate, no marker, nothing deleted. The fresh interactive
  owner authentication (task9) is the caller's step right before `erase()`; this class relies on the silent
  verified token it leaves behind and never opens UI.
- Steps, each followed by `checkpoints.reached(ErasureStep(n))` where numbered:
  0. `ErasureGate.hold()` (task7): from now no cycle of the still-open coordinator can start or create or
     compact (an ON_STOP flush after the person taps Borrar publishes nothing). **The gate is scoped to this
     transition**: a `finally` releases it on any exit before the marker is persisted (failed marker write,
     refusal, cancellation) and, once the marker is persisted, as soon as the retained session is no longer
     `Open` (step 2); from then on the persisted marker is the lock. It is never held across an `Incomplete`
     outcome, so a later `discard()` and a new account's association open normally;
  1. marker: `retained.markGoogleErasePending()` (skipped on resume) → n=1;
  2. stop everything that could upload: `datasets.close()` when the retained dataset is the open session
     (cancels and joins the coordinator's jobs), then `ensureOpen(Guest, Linked)` → n=2. Completes at the
     next foreground if the Activity is stopped; only the person's confirmation starts it;
  3. **in-flight create**: read the retained database's `SyncState.staged` through a private driver (the
     file ID is persisted before the create request, so a create accepted by Drive after the cancel is known
     by ID) → `extraIds`; then `DriveErasure.erase(extraIds)` (task10): delete every Tallybook file, n=3 after
     the first delete, n=4 when the clean result is confirmed. `Incomplete` ends the transition with
     `Incomplete(reason)`, **keeps the marker** (not the gate), reports `ERASE_INCOMPLETE` (counts only); the
     transition is `Idle`, the selection is `ErasePending` and the pending sheet (task17) is the visible
     state. A missing or unreadable dataset file (a resume) gives no extra IDs and is not an error;
  4. local: `RetainedDatasetEraser.eraseLocal(record, AllGoogleData, alsoGuestCopy = record.guestPendingErase,
     authority = ErasureCompleted, afterFile = { reached(ErasureStep(5)) })` deletes every Google database
     (the retained one, a `convergedFrom` leftover, kept orphans), the protected copies, the guest copy when
     flagged, the exports and then **clears the record including the marker and sets `signOutPending` in the same
     edit** (authority `ErasureCompleted`, task7) → n=6;
  5. sign out locally: `accountLinks.signOut()` (link `guest`, this device's token cleared, the SDK credential
     state cleared) → n=7, then `clearSignOutPending()`. **No revocation** (see Context). A sign-out failure
     after a successful erase is reported and leaves the flag set: startup recovery retries it before selection;
     the data is already gone.
- Resume: the whole function is idempotent from the top. Marker already set → skip step 1; Google session not
  open → skip the close; listing empty → step 3 verifies and passes; dataset files already gone →
  `eraseLocal` is a no-op; record already cleared → only the owed sign-out remains (recovery's job, task7). Resuming requires the stored
  link to be the owner's; otherwise `Refused(NotSignedInAsOwner)` and task17 sends the person to sign in with
  that account (or to the explicit exit).
- Never uploads sync files: while the gate or marker holds there is no coordinator and no session; this class
  itself only lists, probes and deletes. A **sync file** in the "no upload" oracles of this task means a created file
  whose `tallybookKind` is `base` or `change`; the reauthentication's access-check file (task9) is not one and is
  the only create the flow may make. The **erasure's own oracle is wider**: Drive must end with zero files
  carrying any `tallybookKind` (task10), while files without one are never touched.
- Debug: `SyncDebugControls.DelayableCheckpoints` gains `ErasureStep(1)` … `ErasureStep(7)` (key
  `erasure_step_<n>`), so the Xiaomi acceptance can hold and kill the app at a step, including between the
  marker and the session close.
- Last checkpoint: a kill at `ErasureStep(6)` (record cleared, sign-out owed) restarts through recovery to link
  `guest`, flag cleared, empty guest open, **no association offer, no sync-file create** (test below and in task12).
- Telemetry: counts and enums only (task10's keys); no ID, email, subject or token anywhere, including
  `toString` of the outcome types.

## Tests (androidHostTest, real controller and file-backed datasets, MockEngine/FakeDrive; the crash matrix is task12)

- Happy path from a linked, open, dirty dataset: gate held before the marker, coordinator stopped before the
  first delete (order recorded), zero Drive files with any `tallybookKind` (check files counted apart), files, protected copies, record and marker gone, exports cleared,
  link `guest`, no revoke call exists, guest open and fresh; a Moneta-style file survives; gate released.
- Preconditions: offline, wrong or missing link, unreadable record, failing first `list` (401 twice, 403) →
  `Refused`, gate not held, marker not set, nothing deleted, session still open and linked.
- Preflight reports `Moved` / `Diverged` / `NotPending` and `hasProtectedCopy` from real files.
- Staged ID read: a dataset with a staged file ID gives that ID to `DriveErasure` even though no listing shows it.
- Partial failure: delete #k fails → `Incomplete`, marker kept and **gate released**, `ERASE_INCOMPLETE` raised
  once; `erase()` again finishes.
- Gate scope (see task7's tests, repeated through the real class): a failing marker write → `Failed`, gate
  released, session still linked and publishing; **Retry after `Failed`** re-holds the gate and completes;
  cancellation before the marker releases it.
- Kill at `ErasureStep(6)` and at `(7)` (`KillPlan` + restart, as in task12): the restart ends signed out on an
  empty guest, the flag cleared, the selection `OpenGuest(offerAssociation = false)`, no association sheet state
  and no Drive create.
- Telemetry privacy fixture as task10, for every event this class raises.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
