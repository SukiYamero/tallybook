# Stage 4 / Task 7 — Erase marker, `ErasureGate`, the open choke point, `ErasePending` selection, clear authority

Blocks: task8, task11, task12, task16. Blocked by: task2, task3 (it also edits `GoogleDataErasure` after task3).

## Goal

An unfinished Google erasure is a persisted fact on the device and an in-process fact from the moment the
person confirms. While either holds, the Google dataset cannot be opened, no cycle can create or compact,
and nothing can upload; the only way forward is finishing the erasure or the explicit destructive exit.

## Context

- Product rule: "Partial deletion stays visibly incomplete and cannot be followed by automatic re-upload."
- The marker lives with the retained record in the device DataStore (the same file as the link and the
  record), so one edit already covers record and marker and `clear` removes both. A boolean on the record,
  not a separate file, so there is no state "record gone, marker alive".
- **The window the marker alone leaves open**: between the moment the marker (or the confirmation) exists
  and the moment the session's jobs are cancelled, the open coordinator is alive; an ON_STOP flush when the
  person presses Home after tapping Borrar would publish. Two things close it: the controller refuses to
  open, and the cycle refuses to create or compact, as soon as the gate is held.
- `RetainedDatasetRecord` (stage 3 added `convergedFrom`), `selectStartup`, `GuestEraser`,
  `DatasetRecovery`, `DatasetAssociation` (`openRetained`, `move`, `mergeGuestInto`, `createFromSeeds`,
  stage-3 `join`), `DatasetConvergence`, `SyncSession`, `CycleContext.sessionIsCurrent`.

## Behavior

- Record: `RetainedDatasetRecord(dataset, guestPendingErase, convergedFrom, googleErasePending = false)`;
  every place that builds, copies or compares a record (the repository's `StoredRecord` signature used by
  `distinctUntilChanged`, `store`, `parse`, `FakeRetainedDatasetRepository`, tests) includes the new field.
  `RetainedDatasetRepository` gains `suspend fun markGoogleErasePending(): DataOutcome<Unit>` (fails with
  `InvalidInput` without a record; idempotent). Impl key `retained_dataset_google_erase_pending`: absent
  reads `false`, a wrongly typed value is an invalid record (a `DataOutcome.Failure`, as for the other keys),
  `retain()` never arms it. Operation key `RETAINED_DATASET_MARK_GOOGLE_ERASE_PENDING` (registry line).
- **Marker survives every other write**: stage 3's `convergeTo` and `clearConvergedFrom` rewrite the record
  and must preserve `googleErasePending` (tested); `convergeTo` and `retain` of a record that carries the
  marker are refused with `ErasePendingException` (a convergence cannot start without an open Linked
  session, which the choke point forbids; this is the second lock).
- **Sign-out pending** (closes the window between the erasure's record clear and the sign-out): the device
  DataStore gains `retained_dataset_sign_out_pending` (boolean) and `RetainedDatasetRepository` gains
  `signOutPending: Flow<DataOutcome<Boolean>>` and `suspend fun clearSignOutPending()`. `clear(ErasureCompleted)`
  sets it **in the same DataStore edit** that removes the record and the marker, so there is no instant at which
  the record is gone and the sign-out is not recorded as owed (other authorities never set it). A failed read is
  a failure, never `false`. Why a flag and not "clear the marker after the sign-out": the marker means "Drive may
  still hold data, resume the Drive part", and resuming that after a sign-out would need the owner's token; the
  flag says only "finish the sign-out" and is crash-safe because it is written atomically with the clear.
  - `selectStartup(...)` takes it: **`signOutPending == true` → `OpenGuest(offerAssociation = false)` before any
    link-based branch** (a read failure still gives `GuestWithError`), so a phone whose link is still `Google` with
    no record never offers an association and never creates anything while the sign-out is owed.
  - `DatasetRecovery` (it runs first inside the startup transition, before selection) finishes it: when the flag is
    set it calls `accountLinks.signOut()` if the link is still `Google`, then `clearSignOutPending()`; a link that
    is already `guest` just clears the flag; a failing sign-out is reported, keeps the flag (selection keeps
    offering nothing) and is retried at the next start. It never throws.
  - `GoogleAccountErasure` (task11) does the same inline right after the clear, so the normal path ends with the
    flag cleared.
- **Clear authority** (introduced here; task3 calls `clear()` without it): `enum class ClearAuthority
  { LocalErase, Replacement, ErasureCompleted, ExplicitDiscard }` and `RetainedDatasetRepository.clear(authority)`.
  On a record that carries the marker it succeeds only for `ErasureCompleted` (task11) and `ExplicitDiscard`
  (`GoogleDataErasure.discard()`); `LocalErase` and `Replacement` get `ErasePendingException` and change
  nothing. Without the marker every authority clears as before. **Every `retained.clear()` call site is
  updated here** (grep): `RetainedDatasetEraser.eraseLocal` gains a required `authority` parameter and passes it to `clear`; the D3 `GoogleDataErasure.erase()`
  and `DatasetTransitions.forgetRetainedWithoutFile` (the `retrySelection` path for a record whose file is
  gone, which never reaches a marked record because selection returns `ErasePending` first) use `LocalErase`;
  `discard()` uses `ExplicitDiscard`; task8's replacement uses `Replacement` and task11 `ErasureCompleted`.
- `StartupSelection.ErasePending(val dataset: Dataset.Google)`: chosen whenever the record has the marker,
  **before** the file-missing check and whatever the link says (a link read failure still gives
  `GuestWithError`). It opens the guest and offers nothing (no association, no merge, no setting read).
  Exhaustive `when`s over `StartupSelection` that this variant breaks, to update here: `DatasetTransitions.dataset()`,
  `DatasetTransitionHost` (draws nothing; task17 draws the pending sheet) and
  `AssociationViewModel.offerTarget()` (no offer), plus any stage-3 consumer the grep finds.
- **`ErasureGate`** (`core/data/dataset`, app-level singleton): `hold()`, `release()` (idempotent), `isHeld`
  (`@Volatile`). `SyncSession` takes it: `pin()` returns false and `isCurrent()` returns false while it is
  held, so `SyncCoordinator.execute` starts no cycle and the check "right before a file is created" (publish
  and compaction upload, both go through `sessionIsCurrent`) stops any cycle already running. A compaction's
  cleanup deletes may finish (deleting is what the erasure wants). Binding in `syncScopeModule` and
  `datasetModule` (registry lines).
  **The gate is scoped to the erasure transition, never to the process.** It covers only the window in which
  the marker or the close is not yet in place; afterwards the persisted marker (and the `Closing` state, which
  `SyncSession.isCurrent()` already treats as not current) is the lock. `GoogleAccountErasure` (task11)
  holds it first and releases it in a `finally`: (a) on **any exit before the marker is persisted** (a failed
  marker write, a refusal, a cancellation); (b) once the marker is persisted and the retained session is no
  longer `Open` (closing or closed). Also released, defensively and idempotently, by `GoogleDataErasure.discard()`
  and by any `clear` whose authority is `ErasureCompleted` or `ExplicitDiscard`. So a failed or abandoned
  erasure never leaves the process unable to open a Google dataset, and a later `move`/`createFromSeeds` for
  another account opens normally.
- **The single choke point for opening**: `ActiveDatasetController` takes an `OpenPolicy` (a `fun interface`
  returning a `DataError?` for a dataset); `open` and `ensureOpen` consult it first, inside their lock, for
  every `Dataset.Google` and return `DataOutcome.Failure` when it refuses. The bound policy refuses a Google
  dataset while the gate is held, while the record carries the marker, and when the record cannot be read
  (an unreadable record is never "no marker"). The guest is never refused. Private short-lived drivers
  (`AssociationStorage.withDatabase`, used for reads and erasure) are not sessions and are not refused.
  Consequently no caller can reopen the Google dataset by any path, stage 2 or stage 3 (association, join,
  convergence, whole-copy choice, a restore after a failed transition); the implementer greps every
  `open`/`ensureOpen` call with a Google dataset and lists them in As built. The explicit guards on the
  `DatasetAssociation` operations (`openRetained`, `move`, `mergeGuestInto`, `createFromSeeds`, `join`) throw
  `ErasePendingException` first so the user-facing error is typed rather than a generic open failure.
- `GuestEraser`: `eraseIfBackedUp()` returns without deleting while the marker holds (the guest copy of moved
  data is erased by the Google erasure itself); new `suspend fun guestCopyState(record): GuestCopyState` =
  `NotPending` (flag false) · `Moved` (flag true and `guestHoldsMoreThan` false) · `Diverged` (flag true and
  the guest holds data the dataset would still change; **an unreadable guest or dataset counts as `Diverged`**,
  a failed read never licenses a delete). Task8 and task11 use it; it reuses `guestHoldsMoreThan`, which
  already reads the dataset through `readGoogle` (and answers "unreadable" for a closing session).
- `RetainedFactsReader.read(record): RetainedFacts` (`hasProtectedCopy` = `ProtectedCopyStore.list().isNotEmpty()`,
  `guestCopy` = `guestCopyState(record)`): the one place that says what a removal of this retained data would
  also delete. The erasure preflight (task11), the replacement assessment (task8) and every confirmation of
  the destructive exit (tasks 15, 16, 17) show exactly these facts, so no confirmation hides a diverged guest
  copy or a protected copy.
- **D3 local erase and the flagged guest copy**: `GoogleDataErasure.erase()` applies the same `guestCopyState`
  rule as replacement so account rows are never left in the guest for a later account: `Moved` → the guest
  copy is deleted with it (`alsoGuestCopy`), `NotPending` → as before, `Diverged`/unreadable → the erase is
  **refused** (`Deferred<LocalEraseResult?>`: `Erased` | `Refused(GuestCopyDiverged)`; not a transition
  failure), nothing changes, and the D3 sheet says "Hay datos del modo invitado que todavía no pasaron a tu
  cuenta. Vuelve a respaldar para terminar de pasarlos." (new key in `sync_strings.xml`, four locales, owned by
  this task; `BackupsMissingGateway.erase()`/its view model are adapted to the result). `discard()` is the
  explicit exit that deletes a diverged copy knowingly, and its confirmation names it.
- `RetainedProtection` (task4): add the `ErasePending` reason and the check (a marked record is
  `Unprotected(ErasePending)`).
- `DatasetRecovery` keeps its orphan rule; a record naming the file is never an orphan, marker or not. The
  selection of a record whose marker is set and whose file is already gone is `ErasePending`, not
  `GuestWithError(RetainedDatasetFileMissing)`: it is the crash window of task11 and resuming completes it.
  `retrySelection`'s "forget a record without a file" path never runs for it.
- `AccountLinkRepositoryImpl.connectDrive` still accepts the same account (needed to resume) and still
  rejects another one through the existing guard.

## Tests

- Sign-out pending: `clear(ErasureCompleted)` sets the flag atomically with the clear (a simulated DataStore
  failure leaves both unchanged); other authorities never set it; `selectStartup` with the flag and a `Google` link
  and no record → `OpenGuest(false)`, no association; recovery with the flag and a `Google` link calls `signOut`
  once, clears the flag; with a `guest` link only clears it; a failing `signOut` keeps the flag and the next
  start retries; a flag read failure → `GuestWithError`.
- Repository: default false for a stage-2 and a stage-3 record; mark then read; mark without a record fails;
  `clear` with each authority with and without the marker; `retain`/`convergeTo` refused while marked;
  `convergeTo` and `clearConvergedFrom` preserve the marker; wrong type invalid; unrelated device keys do not
  re-emit (signature includes the new fields).
- `StartupSelectionTest`: marker with each link (Guest, Google of the owner, Google of another subject,
  Undecided) → `ErasePending`; marker with the file missing → `ErasePending`; no marker with the file
  missing → unchanged.
- Choke point: with the marker set, `open`/`ensureOpen(Google, any access)` fail without creating a scope;
  the guest opens; an unreadable record refuses Google; with the gate held and no marker the Google open is
  refused and released after `release()`.
- Gate: a real linked coordinator over a dirty dataset with the gate held: foreground, **background (ON_STOP
  flush)**, connectivity and Back up now create nothing and compact nothing; a cycle paused between listing
  and create (suspended fake) that sees the gate held creates nothing.
- **Gate scope** (the process must never stay unable to open): (a) the marker write fails after the gate was
  taken → the transition is `Failed`, the gate is released, the linked session is still open and a foreground
  cycle publishes again; Retry re-holds and completes; (b) an erasure that ends `Incomplete` releases the gate
  (the marker keeps Google closed), then `discard()` clears the marker, after which a new account's
  `move`/`createFromSeeds` opens a Google session; (c) `discard()` and a `clear` with `ErasureCompleted`
  release a held gate; (d) a cancelled erasure before the marker releases it.
- Zero-upload property (real controller, fake Drive that records every call): with the marker set, run
  startup, foreground, background, connectivity events, association entry points (including join and
  convergence entry points) and `GuestEraser` → no **sync-file** `create` at all (a sync file is a created
  file whose `tallybookKind` is `base` or `change`; the verifier's access-check file is not one, see task9), no coordinator
  constructed, no Google session ever opened, guest data untouched.
- `guestCopyState`: each of the four outcomes incl. unreadable → `Diverged`.
- D3 erase: `Moved` deletes the guest copy; `Diverged` and an unreadable guest refuse and change nothing;
  `NotPending` unchanged; `RetainedFactsReader` agrees with the files on disk.
- Clear authority: every call site passes the intended authority (a test per site: D3, `retrySelection`,
  discard).
- Each guard has a direct test (`ErasePendingException` from each association operation; protection reason;
  guest erase skipped).

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
