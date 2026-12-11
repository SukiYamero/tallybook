# Stage 4 / Task 41 — Sync-core hygiene: dead pause branch, guest erase while a convergence is held, opt-ins

From the final review of increment B (J3, J8.1, J9 in part). No new user copy.

## Behavior

- **J3.** `SyncMemory.markPending(persistedPause)` (SyncPolicy): its only caller (SyncTriggers) returns early while
  paused, so `persistedPause` is always null. Remove the parameter and the dead branch, and remove the
  `SyncMemoryTest` case that pins the unreachable path. Keep the reachable behavior: an `UpdateRequired` that came
  from `heldStatus` returns to `Pending` after an edit.
- **J8.1.** `SyncCoordinator` skips `guestErase.cycleCompleted()` when a cycle doesn't `ranToEnd()`, which includes
  cycles that end held (ConvergenceBlocked, or UpdateRequired from a held convergence). A pending guest erase then
  waits as long as the hold lasts, although the held loser keeps publishing and its moved rows may already be in
  an acknowledged change.
  - Fix it if it's small and safe: let a held end count for the guest erase when the cycle's publish and
    acknowledge actually completed. Never on a cycle whose upload failed.
  - If it can't be made safe simply, don't change it. Explain why in "As built" with the exact condition, and
    report back.
- **J9 (part).** Add `@OptIn(ExperimentalCoroutinesApi::class)` where the compiler warns, in `SyncCoordinatorTest`
  only. Other files with the warning belong to tasks 42 and 43.

## Tests

- J3: the existing SyncMemory/SyncTriggers tests stay green after the removal. No unreachable case remains.
- J8.1 (if fixed):
  - A held cycle that published and acknowledged the moved rows completes the guest erase.
  - A held cycle whose upload failed does not.
  - Confirm the first test fails before the fix.
- Sims at 200 (single and world).

## As built

- **J3.** `SyncMemory.markPending()` takes no parameter; an `UpdateRequired` status always returns to `Pending` after
  an edit (a persisted pause never reaches it: `SyncTriggers` returns early while paused). The unreachable
  `SyncMemoryTest` case is gone.
- **J8.1: fixed.** `SyncCoordinator` also asks `guestErase.cycleCompleted()` when the result is
  `ConvergenceBlocked`, or `UpdateRequired` with no persisted pause. Only `ListingInspector.heldStatus` produces
  `ConvergenceBlocked`, and only from an `UpToDate` result, so the status guarantees a base and an empty outbox, nothing
  more (a check-only cycle can end this way too, as it can for `UpToDate`). A cycle whose upload failed ends `Failed`,
  and an `UpdateRequired` that is the dataset's own persisted pause does not count. The coordinator only asks:
  `GuestEraser.eraseIfBackedUp` decides, and deletes the guest only for a ready dataset of the claiming owner with a
  verified base, no staged file and an empty outbox.
  - A stale persisted `UpdateRequired` pause next to a held `UpdateRequired` skips the check. Liveness only: the next
    cycle retries.
  - Guard tests: `GuestEraserClaimTest` keeps the guest and the `Moved` claim for a non-empty outbox, a staged file,
    an association that is not ready, an owner mismatch, and a held convergence with unpublished rows or no base
    (`held` is written into the Google database state), and erases it once the held dataset is backed up. The
    real `GuestEraser` is not wired into `SyncCoordinatorTest`: its rig and the transitions fixture own different
    databases, so the held case runs at the closest level that uses the real `eraseIfBackedUp` with a held state. A
    coordinator opened over a persisted hold makes no call before a cycle runs.
- **J9 (part).** Add `@OptIn(ExperimentalCoroutinesApi::class)` where the compiler warns, in `SyncCoordinatorTest`
  only. Other files with the warning belong to tasks 42 and 43.

## Tests

- J3: the existing SyncMemory/SyncTriggers tests stay green after the removal. No unreachable case remains.
- J8.1 (if fixed):
  - A held cycle that published and acknowledged the moved rows completes the guest erase.
  - A held cycle whose upload failed does not.
  - Confirm the first test fails before the fix.
- Sims at 200 (single and world).

## As built

- **J3.** `SyncMemory.markPending()` takes no parameter; an `UpdateRequired` status always returns to `Pending` after
  an edit (a persisted pause never reaches it: `SyncTriggers` returns early while paused). The unreachable
  `SyncMemoryTest` case is gone.
- **J8.1: fixed.** `SyncCoordinator` also asks `guestErase.cycleCompleted()` when the result is
  `ConvergenceBlocked`, or `UpdateRequired` with no persisted pause. Only `ListingInspector.heldStatus` produces
  `ConvergenceBlocked`, and only from an `UpToDate` result, which `SyncCycle.finalStatus` yields after the publish
  succeeded with an empty outbox and a base. A cycle whose upload failed ends `Failed`, and an `UpdateRequired` that
  is the dataset's own pause (persisted) does not count. `GuestEraser` still re-checks the dataset state itself
  before deleting anything.
- **J9 (part).** `@OptIn(ExperimentalCoroutinesApi::class)` on the `Rig` of `SyncCoordinatorTest`.
