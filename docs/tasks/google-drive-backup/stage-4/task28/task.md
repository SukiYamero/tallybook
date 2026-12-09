# Stage 4 / Task 28 — Single-device simulation: the erasure matrix reworked for the marker

Blocks: task29. Blocked by: task25. Reworks task12. Redesign: [erasure-redesign.md](../erasure-redesign.md#5-the-erasing-device).

## Goal

The Google erasure is proven, with the stage-2 kill mechanism (a real process restart), to write its marker first, to be
interruptible at each of its eight checkpoints and at each delete, to leave the guest and every other account untouched, and never to
upload while unfinished, with the marker as the new oracle. Test sources only.

## Context

- The merged account-aware harness (task12): `FakeDrive` (account registry, audit log, listing/delete lag, suspended uploads),
  `SimEnvironment` (`SimAccounts`), `SimDevice` (the production Koin graph over files, `KillPlan(point, nth)`, `arm`, `restart`,
  `boot`, `device.erase(reauthenticated = true)`), `ErasureMatrixSupport`, `ErasureCrashMatrixTest`, `ErasureInterruptionTest`,
  `ErasureAccountsTest`, `ErasePendingSimTest`, `GoogleAccountErasureSimTest`, `SimStoreFaults` (`failMarkWrites`,
  `failSignOuts`). A **kill is a process death**: `KillPlan` on a `SyncCheckpoint` followed by `restart()`; a throwing hook would run
  the transition rollback and prove nothing.
- Oracle changes. The old oracle "zero files with any `tallybookKind`" (`assertDriveHoldsNothing`) becomes **"only erase markers"**:
  `assertDriveHoldsOnlyMarkers(expectedIds)`: every remaining file has kind `erase-marker`, its readable ids are a superset of
  `expectedIds`, and no base, change, access-check or unknown file remains. A **sync file** is still a created `base` or `change`.
  The access-check file is the only create the flow may make besides markers; markers are not sync files.
- Steps are the named constants of task24 (`ErasureSteps`); no literal 1 to 8.

## Behavior (tests, deterministic, each failure prints the audit log)

1. **Marker first**: the audit shows the erasing device's marker `Created`, read back, **before its first `Deleted`**; its ids are exactly the
   datasets present (a P2 loser's included); no `Deleted` ever targets a marker.
2. **Crash at each of `ErasureSteps` 1..8 and at each Drive delete** (`KillPlan` + `restart()`): the selection is `ErasePending` while the local
   marker holds (steps 1 to 6); no Google session of the owner opens; `erase()` again completes; across every kill the fake Drive saw **zero
   sync-file creates**; the guest file is byte-identical at every point; the final state is exactly: only markers on Drive, no Google database,
   protected copy or `convergedFrom` leftover of the owner, record and local marker gone, link signed out, `signOutPending` cleared, and
   **exactly one marker set** (never two markers naming the same id across the restarts). Killed at `ErasureSteps.DriveMarker` and inside a
   marker create (accepted but not read back): the resume writes no duplicate.
2b. **The last window** (kills at `RecordCleared` and `SignedOut`): the restart ends with link `Undecided`, flag cleared, the guest open and
    unchanged, the selection `OpenGuest(offerAssociation = false)` (no association sheet, no `inspect`, no `createFromSeeds`), zero sync-file
    creates and zero Drive calls from recovery; a second restart changes nothing; with `signOut` failing once the flag stays and the next start
    finishes it.
3. **Background between steps 1 and 3**: hold `LocalMarker` with a suspended gate, send `onBackground` (ON_STOP flush), a foreground and a
   connectivity event to the open linked session of a dirty dataset, release: no sync-file create, no compaction create; the dirty rows stay local.
4. **In-flight create**: a publish suspended after its `create` was sent; the erasure cancels the session, writes the marker, deletes; the suspended
   create is accepted later and stays hidden from the next two listings (lag) → `Erased` only after it was deleted by its staged ID.
   A create accepted **after** the final clean listing (the residual of redesign section 8) is not deleted by this run, is hidden by
   `OwnerDrive.listing()` and is swept by the next listing (a second device in task29; here a fresh `SimDevice` sign-in).
5. **Partial failure and restart**: delete #k fails (5xx beyond backoff, offline, 403) → `Incomplete`, `ErasePending` after restart, nothing
   requested with the network down, retry finishes with **no second marker**; the marker create failing (401 twice, 403, offline) → `Incomplete`
   with zero deletes.
6. **Block, scoped to the erased account** (unchanged from task12): with A's marker set and the link still A, foreground/background/connectivity
   and A's association entry points do nothing to Drive; every attempt to open A's dataset fails; B's dataset opens, syncs and publishes while A
   stays pending.
7. **Another account is never touched** (unchanged): databases, `convergedFrom` leftovers, protected copies, a proven-B orphan and an unprovable
   orphan; after A's erasure every B file is byte-identical and B's parsed record equal.
8. **What is deleted for A**: the retained database, `convergedFrom`, a proven-A orphan, two protected copies, a CSV export: none remains.
9. **The guest is intact (reverses task12 case 7/7b)**: A's claim `None`, `Moved`, `Diverged`, and the guest unreadable (`Unknown`): the guest file is
   byte-identical after the erasure, the guest session never closed (same epoch), the claim gone with the record, `GuestEraser` deletes nothing
   afterwards; B's claim leaves the guest and B's record untouched; **after A's erasure, signing in as B is offered the guest data** (the claim was
   released).
10. **Resume with the file already gone** (killed after `LocalFiles`): `ErasePending`, the resume completes with no error and no second marker.
11. **Gate scope after a restart and a failure** (unchanged): a failed local marker write is `Refused(LocalStorage)`, the gate released, the session
    still publishing, the next tap completes; a failure after the marker is `Failed` and its Retry resumes; an `Incomplete` erasure leaves the process
    able to open B's dataset and to create a new account's dataset.
12. **Marker removed mid-erasure** (the fake deletes it after the deletes): rewritten and re-verified once; a second removal → `Incomplete(MarkerMissing)`.
13. **A fresh start after the erasure**: the same account links again on the same device: Drive holds markers only, `JoinTarget.Empty` → a **new**
    dataset with a new ID is created and publishes; the old marker never matches it; the next cycle is `UpToDate`, never `ErasedElsewhere`.
14. **Frozen set**: a dataset created by another device after the marker (a new ID) is neither deleted by the run nor by its resume.
15. Telemetry privacy for every event these runs raise (no ID, device name, email, subject, token), including the new marker events.

## Harness changes (test sources only, never production)

- `FakeDrive`: `DriveEvent.Created.isMarker`, listing helpers `markers()`, `files(excludingMarkers)` (the paused task17's `DeleteEvidence.erasing` and
  `ErasureWindow` belong to task29, which edits these files in the next wave).
- `SimDevice`: a fake `DeviceModel` with a settable name; `ErasureWindow` bookkeeping is task29's. Constants replace the literal steps in
  `ErasureCrashMatrixTest`, `ErasureInterruptionTest`, `ErasePendingSimTest`, `GoogleAccountErasureSimTest`.
- The old "zero Drive files" helpers are replaced, not kept beside the new oracle.

## Checks

Full host suite, the single-device simulation at **200 seeds** (`-Ptallybook.simSeeds=200`, extended to include an erase-and-fresh-start action with
the marker oracle), detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. No device.
