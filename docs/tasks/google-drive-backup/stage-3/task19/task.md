# Stage 3 / Task 19 — Dataset convergence (decision P2): trigger and transition

Blocks: task21, task23, task27. Blocked by: task10, task13, task14, task15.

## Goal

Two datasets created by an association race converge into the one with the lower `DatasetId`: the other
device adopts it, merges its rows in and publishes them, and its former dataset's files are deleted only
after its rows are verified in the winner's next base (the deletion itself is task21).

## Context

- [README — Sync cycle, decision P2](../../README.md#sync-cycle) and
  [Business logic — Two copies from the same moment](../../../../business-logic.md#access-association-and-backup).
- Task6 yields `ListingDecision.ConvergeTo(winner)`; task13 turns it into
  `ConvergenceCheck.requested(winner)` and ends the cycle `Pending` (no pause). The device is the *loser*:
  its dataset `X` has a higher ID than `W`. The winner never acts on `X`'s files (they are not its
  dataset).
- Join machinery (task14: private apply, merge-in, verification, repairs, stale-file handling,
  association steps), the record and its recovery (task15), `TransitionKind.Converge` and its strings
  (task12), `DatasetIdFactory` (task12).

## Behavior

- **Trigger**: `DatasetConvergenceTrigger : ConvergenceCheck` (app-level, bound instead of
  `ConvergenceCheck.None`): a conflated channel consumed on the app scope; it waits for `AppForeground` (a
  convergence closes the session, which completes only when the shell leaves composition; nothing starts it
  from the background) and then calls `DatasetConvergence.converge(winner)`. Several requests coalesce to
  the lowest winner. After a **failed** convergence the trigger does not ask again until the next
  foreground (no retry loop); the transition host shows the failure with its Retry, which re-runs the same
  work.
- **`DatasetConvergence.converge(winner)`** — one `TransitionKind.Converge` run via
  `DatasetTransitions.runTransition`, steps reported as `AssociationStep` 21–27:
  0. re-validate inside the transition: the open session is the retained Google dataset `X`, the winner is
     lower than `X`, and a fresh `list()` of `driveFor(X)` still shows a lower dataset (take the lowest,
     which may differ from the request); otherwise do nothing (the request was stale). Register
     `onFailure { datasets.ensureOpen(X) }` so a failure leaves `X` open instead of the guest;
  1. (21) close `X`'s session; if `tallybook-<W>.db` exists and no record names it, treat it as a stale
     attempt exactly as task14 step 1;
  2. (22) create `W`'s database privately, `Building`, and (23) apply every `W` file with the private
     `SyncApplier` (list → `releaseFutureStamps(StampBound.limit(serverTime))` → analyze → apply, up to 3
     re-lists; any other result fails and deletes the building file);
  3. (24) open `X` privately; capture its rows (`AssociationStorage.capture`: every aggregate except the
     `SEED` system categorías) and read its applied file ids with their kinds plus its staged file, if any;
     `W.local.mergeIn(captured)`, `prepare` the clock, `restampForSync`; verify by hash as in
     `copyGuestInto`; **then `runRepairs`** (a budget or cuenta conflict between the two datasets is repaired
     before `W` opens); then `recordApplied(...)` the former dataset's file ids in `W`'s database (they are
     files whose rows `W`'s database now holds: this is what makes them absorbed, task6/task21);
  4. (25) `recordListing(W's current bases)`, `markAssociationReady(counts)`, close both private drivers;
  5. (26) `retained.convergeTo(from = X, to = W)` (task15);
  6. (27) delete `X`'s database file (sidecars first), then `clearConvergedFrom(W.subject)`, then open `W`.
  The coordinator of `W` publishes the moved rows as a change file — **every outbox key, including rows
  stamped by an old installation or by another device of `X`** (task9's capture rule); compaction is then
  due because absorbed files are listed (task6), and task21 deletes `X`'s files once a verified `W` base
  holds them. `X`'s own Drive files stay on Drive until then (nothing here deletes from Drive).
- **While requested, the status says so**: the cycle that asked ends `SyncStatus.Converging` (task13), so
  Profile shows "Uniendo tus datos con los de tu cuenta…" from the request until the session closes for the
  transition; a failed convergence reopens `X`, and its next cycle shows `Converging` again (test).
- **Failure is visible**: a failed run ends in `TransitionState.Failed(Converge, retry)` (the host's copy
  from task12); the third consecutive failure of the same winner in one process also raises
  `REPEATED_FAILURE` (reason `UNKNOWN`, count `failure_streak`), so a convergence that cannot finish is
  neither silent nor a loop.
- **Winner side**: nothing changes; `X`'s files are another dataset's and are ignored by every rule
  (task6). A device on `W` never deletes them on its own (task21 explains the one way they can become
  absorbed there).
- Telemetry: breadcrumb `Converge`; failures through `DataFailureReporter` (`DataOperation.DATASET_CONVERGE`);
  registry lines for the orchestrator.

Tests (androidHostTest, file-backed, two datasets in one fake Drive written by two devices, IDs supplied
by `DatasetIdFactory`): **both directions** — the same two-device race run with device A holding the lower
ID and again with device B holding it: the lower dataset wins on both sides, the device holding the lower
one never converges, the other does; three datasets → the lowest; the loser ends on `W` with its rows and
the winner's rows, a row both edited keeps the later stamp, `guestPendingErase` preserved, `X`'s file
deleted and the flag cleared; **rows of `X` stamped by an old installation or by a third device of `X` are
in the first change file** and survive; a duplicate presupuesto across the two datasets is repaired before
`W` opens; failure injection at each of steps 21–27 plus a restart → exactly one retained dataset, no lost
row (`X` still open after a failure before 26; `W` after 26; a kill between 26 and 27 → recovery deletes
`X`'s file); a stale request (the lower dataset is gone) does nothing; the request while backgrounded waits
for the foreground; a failing convergence shows `Failed`, does not loop, and raises the repeated-failure
event on the third; the first cycle of `W` publishes one change file with the moved rows; the loser's former
files are in `W`'s applied set and listed as absorbed; P1 holds in `W` for the moved cuentas.

## Checks

Full host suite, detekt, ktfmtCheck, the simulation (`-Ptallybook.simSeeds=20`),
`:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. Device step after tasks 23/27 (the race is
hard to hit by hand): with the debug delay on the association's ready step (task17) hold the Xiaomi after
its dataset is ready, link the same empty Drive on the tablet and finish both; each device then shows the
other's data after a foreground, and the Drive inspector shows one dataset after task21.
