# Stage 4 / Task 12 — Erasure crash and block matrix on the single-device simulation device

Blocks: task18. Blocked by: task11.

## Goal

The Google erasure is proven interruptible at every step with the stage-2 kill mechanism (a real process
restart), and proven unable to upload while unfinished, before any UI can reach it.

## Context

- Stage-2 `SimDevice` (the production Koin graph over files, `KillPlan(point, nth)`, `arm`, `restart`,
  `boot`) and `FakeDrive` (audit log, listing/delete lag, suspended uploads). A **kill is a process death**:
  it must be armed through `KillPlan` on a `SyncCheckpoint` (`ErasureStep(n)` is one) and followed by
  `restart()`; a checkpoint hook that *throws* inside the transition would instead run the runner's rollback
  (cleanups, reopen guest, `Failed`) and prove nothing about a crash.
- `GoogleAccountErasure`, `ErasureGate`, the marker, the choke point, `GuestEraser.guestCopyState`
  (tasks 3, 7, 10, 11).

## Behavior

- Bind the erasure pieces into `SimDevice`'s graph (this task is the only owner of that binding) and add a
  helper `device.erase(reauthenticated = true)` that runs `preflight` then `erase()`.
- Tests (named, deterministic, readable; each failure prints the audit log):
  1. **Crash at each of `ErasureStep(1..7)`, and at each Drive delete** (`KillPlan` then `restart()`): after the
     restart the selection is `ErasePending` while the marker holds; no Google session is opened; `erase()`
     again completes; across every kill the fake Drive saw **zero sync-file creates** (a sync file is a created file whose `tallybookKind` is `base` or `change`; the reauthentication's `access-check` file is listed but is not one), the guest data was
     untouched (except the flagged guest copy at step 4), and the final state is exactly: zero Drive files with any `tallybookKind` (files without one untouched), no
     Google database or protected copy or `convergedFrom` leftover, record and marker gone, link signed out, `signOutPending` cleared.
  1b. **The last window** (kills at `ErasureStep(6)` and `(7)`): the restart must end with link `guest`, the flag
     cleared, an empty guest open, the selection `OpenGuest(offerAssociation = false)` (no association sheet, no
     `inspect`, no `createFromSeeds`), zero sync-file creates and zero Drive calls of any kind (recovery's
     sign-out needs none); a second restart changes nothing. Also with `signOut` failing once: the flag stays,
     the next start finishes it.
  2. **Background between steps 1 and 2**: hold `ErasureStep(1)` with a suspended gate, send `onBackground`
     (ON_STOP flush) and a foreground and a connectivity event to the open linked session of a dirty dataset,
     release → no sync-file `create`, no compaction create; the dirty rows are still local at the end.
  3. **In-flight create**: a publish suspended after its `create` was sent; the erasure cancels the session and
     deletes; the suspended create is then accepted by FakeDrive and stays hidden from the next two listings
     (lag) → the erasure ends `Erased` only after deleting it by its staged ID.
  4. **Partial failure and restart**: delete #k fails (5xx beyond backoff, offline, 403) → `Incomplete`,
     `ErasePending` after restart, nothing requested with the network down, retry finishes; the
     reauthentication's access-check file is the only Drive create and is not a sync file.
  5. **Block**: with the marker set and the stored link still the owner's, foreground/background/connectivity,
     association entry points (`move`, `createFromSeeds`, `openRetained`, `mergeGuestInto`, join, convergence)
     and `GuestEraser` do nothing to Drive; every attempt to open the Google dataset fails.
  6. **Explicit discard** (`GoogleDataErasure.discard()`) on a marked record clears the marker and removes the
     retained data without any Drive call; `LocalErase` and `Replacement` refuse it.
  7. **What is deleted**: a phone holding the retained database, a `convergedFrom` database, a kept `ready`
     orphan, two protected copies, a CSV export and a flagged guest copy → after the erasure none remains; a
     `Diverged` guest copy is deleted as well, as the confirmation said.
  8. **Resume with the file already gone** (killed after step 5): `ErasePending`, resume completes with no error.
  9. **Gate scope after a restart and a failure**: a failed marker write (injected DataStore failure) leaves the
     linked session open and publishing, the gate released, and Retry completes; an `Incomplete` erasure followed
     by `discard()` leaves the process able to open a new account's Google dataset (`move`/`createFromSeeds`).
  10. Telemetry privacy for the events these runs raise (no ID, email, subject, token).

## Checks

Full host suite, the single-device simulation at 20 seeds unchanged and green, detekt, ktfmtCheck,
`:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
