# Stage 4 / Task 25 — `GoogleAccountErasure` rework: Drive marker step, guest intact, preflight without facts

Blocks: task26, task28, task29. Blocked by: task20, task23, task24. Reworks task11. Redesign: [erasure-redesign.md](../erasure-redesign.md#5-the-erasing-device).

## Goal

Erasing the signed-in account's data writes its Drive marker before deleting anything, leaves the guest database and every other
account untouched while releasing the guest claim, ends signed out on the welcome screen, and resumes from a kill at any of its
eight checkpoints. After this task the other devices can react (task22 and task23 are in place); the person still reaches it only
through the old UI until task26.

## Context

- `GoogleAccountErasure` (`preflight`, `erase`, `eraseRecord`, `markAndStop`, `eraseDriveThenPhone`, `finishOwedSignOut`,
  `ErasePreflight`, `ErasureOutcome`, `ErasureRefusal`), `RetainedFactsReader`, `RetainedDatasetEraser`, `ErasureGate`,
  `DriveErasure` (task24: `erase(extraIds, stamp, ownDatasetIds, progress)`, `ErasureSteps`), `OwedSignOut` (task23), `DeviceModel`
  (task20), `SyncDebugControls`, the `SimDevice` binding of the erasure pieces (task11's seam).
- Reversal of task11's rule: no `alsoGuestCopy`. The guest claim is a field of the record, so clearing the record releases it
  (redesign, section 6). The guest session is already open from `markAndStop`; the eraser must not close or reopen it.
- D3 (`GoogleDataErasure`) and `RetainedFactsReader`/`GuestCopyState` are not changed.

## Behavior

- `ErasePreflight.Ready(owner: Dataset.Google)` (its `toString` shows nothing): no facts, no `RetainedFactsReader` call, no guest or
  protected-copy read. The other cases stay (`NoRetained`, `NotSignedInAsOwner`, `Offline`, `LocalStorage`). `RetainedFacts` stays
  for D3; the erasure no longer imports it. So that the app keeps compiling and never lies about the guest between this wave and
  task26, the merged `feature/erasure/viewmodel` and `ui` files (`ErasureUiState.toStep`, `ErasureViewModel.eraseIfUnchanged`,
  `ErasureCopy`) are patched **only** to build their `Explain` state from `Ready(owner)` with neutral facts
  (`RetainedFacts(hasProtectedCopy = false, guestCopy = NotPending)`); task26 deletes those files' logic in the next wave.
- `erase()` steps, each followed by its named checkpoint (`ErasureSteps`):
  1. gate → local marker → `LocalMarker`; 2. close the owner's session, `ensureOpen(Guest)` → `SessionClosed`;
  3. read the owner's staged file ID (private driver, as today) and call `erasureFor(drive).erase(extraIds, EraseStamp(deviceModel.name(),
     clock.now()), ownDatasetIds = {record.dataset.id, record.convergedFrom}, ::reportProgress)`; `DriveMarker`, `FirstDelete` and
     `DriveClean` are reached inside it; `Incomplete` ends with `ErasureOutcome.Incomplete(reason)` and **keeps the local marker**, as today;
  4. `eraser.eraseLocal(subject, AllGoogleData, ErasureCompleted, alsoGuestCopy = false, afterFile = { LocalFiles })`: the account's
     dataset, `convergedFrom`, proven orphans, protected copies and exports; the guest file and session are not read, closed or
     deleted; `RecordCleared` after the clear, which sets `signOutPending` in the same edit (task8);
  5. `OwedSignOut.finish(subject)` (replaces the private `finishOwedSignOut`; `SignedOut` before `clearSignOutPending`).
- `refusalBeforeAnything` keeps its first-list proof through a raw listing (task21 leaves it on `listingRaw`); no other precondition
  changes. A failed marker write is `Refused(LocalStorage)` and the gate is released, as in task11.
- Guest bookkeeping, explicit: nothing calls `markGuestDiverged`, `clearGuestPendingErase` or `GuestEraser` for this account; after the
  clear `GuestEraser.hasPendingErase()` is false and `eraseIfBackedUp()` is a no-op for it; while the erasure is only pending the
  claim stays on the marked record ("Sin salida"); a claim held by another account's record is untouched.
- `SimDevice`'s graph binding supplies a fake `DeviceModel` with a settable name (test sources are task28's; this task adds only the
  production binding lines for the orchestrator).
- Telemetry: unchanged keys; no name, id, subject or email anywhere, including `toString` of the outcome types.

## Tests (failing first; real controller, file-backed datasets, `FakeDrive`; the crash and block matrix is task28)

- **Order**: gate before the local marker, the coordinator stopped before the Drive marker, the Drive marker read back before the first
  delete (audit order), then local, then sign-out; the Drive ends with markers only; the marker carries the fake device name.
- **Guest intact**: the owner's record claim `None`, `Moved`, `Diverged`; and the guest unreadable (`Unknown`): after the erasure the guest
  file is **byte-identical**, the guest session is the same epoch (never closed and reopened), the claim is gone with the record, the
  guest still has its rows, and a later sign-in with account B **is offered the guest data** (the claim no longer hides it); a claim held
  by B's record leaves the guest and B's record untouched.
- **Other accounts untouched**: B's record parsed equal and every B file byte-identical (databases, `convergedFrom`, protected copies,
  a proven-B orphan, an unprovable orphan), as in task11, with A's `AllGoogleData` erase deleting A's proven orphan.
- Preflight: `Ready(owner)` carries no facts; no call to `RetainedFactsReader`, `GuestEraser` or the protected-copy store (a recording
  fake asserts it); the refusals as before.
- **Resume**: a run killed after each checkpoint 1 to 8 (`KillPlan` + restart, in task28's matrix; here a smoke test per half) completes
  with exactly one Drive marker set and the final state: markers only on Drive, no database, copy or leftover of A, record gone, link
  `Undecided`, flag cleared.
- Partial failure keeps the local marker and releases the gate; a failed marker write is `Refused(LocalStorage)`.
- The window after the clear: kill at `RecordCleared` and `SignedOut` land on the welcome screen with `OpenGuest(false)`, no association
  offer, zero Drive calls from recovery.
- Telemetry privacy fixture as task11.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. Device: with task26 (exit steps 1, 2, 6).
