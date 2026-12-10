# Stage 4 / Task 12 — Erasure crash and block matrix on the single-device simulation device

> **Superseded or reworked:** The matrix was reworked by [task28](../task28/task.md) for the marker, the guest copy and auto-resume. See [erasure-redesign.md](../erasure-redesign.md).

Blocks: task18. Blocked by: task11.

## Goal

The Google erasure is proven interruptible at every step with the stage-2 kill mechanism (a real process restart),
proven unable to upload while unfinished, and proven unable to touch another account's data, before any UI can
reach it. To express "B syncs while A's erase is pending" and "A's rows never reach B's Drive" the single-device
harness becomes account-aware here.

## Context

- Stage-2 `SimDevice` (the production Koin graph over files, `KillPlan(point, nth)`, `arm`, `restart`, `boot`) and
  `FakeDrive` (audit log, listing/delete lag, suspended uploads). A **kill is a process death**: arm it through
  `KillPlan` on a `SyncCheckpoint` (`ErasureStep(n)` is one) and follow it with `restart()`; a checkpoint hook that
  *throws* inside the transition would instead run the runner's rollback (cleanups, reopen guest, `Failed`) and
  prove nothing about a crash.
- `GoogleAccountErasure`, `ErasureGate`, the marker, the open policy, `GuestEraser.guestCopyState` (tasks 3, 8, 10,
  11). The `SimDevice` binding of the erasure pieces and the `device.erase(...)` helper come from task11.
- **Today the harness is single-account** (`SIM_ACCOUNT`, one UserInfo `sub`, one `SyncRemote` over one fake
  `appDataFolder`), so a second account cannot be linked, cannot have its own Drive, and "B publishes while A is
  pending" cannot be written.

## Behavior

- **Account-aware harness (owner: this task; test sources only, never production code).** Files:
  `simulation/FakeDrive.kt` (an account registry: `FakeDrive.account(subject)` returns that account's own
  `appDataFolder` with its audit log; the existing per-device views route by the subject of the grant that makes the
  call), `simulation/SimEnvironment.kt` (`SimAccounts`: fixtures `SIM_ACCOUNT_A` (the current `SIM_ACCOUNT`) and
  `SIM_ACCOUNT_B`, each with subject, email and a bearer token that encodes the subject; a fake UserInfo transport
  that answers the token's subject; a fake `GoogleAccessClient` whose `signIn`/`authorizeDrive`/`driveToken` return the
  *current* account's token and whose `signOut` clears it), `simulation/SimDevice.kt` (`device.linkAccount(account)`,
  `device.signOut()`, `device.currentAccount`; the Koin graph's `VerifiedDriveTokens`, `OwnerDrive` and `SyncRemote`
  resolve per the linked account; the retained store holds several records), and `SyncSimulationTest`/`FakeDriveTest`
  only to keep them green. Single-account callers (everything that exists today, including stage-3 `SimWorld`) keep
  using `SIM_ACCOUNT` and behave identically: **`SimWorld` and the multi-device scenarios stay single-account**; the
  multi-account cases live only in this task's single-device tests. Regression: the single-device simulation at 20
  seeds and `FakeDriveTest` unchanged and green, and the multi-device world smoke tests (stage-3 task23) green.
- Tests (named, deterministic, readable; each failure prints the audit log). A **sync file** is a created file whose
  `tallybookKind` is `base` or `change`; the reauthentication's `access-check` file is listed but is not one; the
  erasure's own oracle is zero files with any `tallybookKind` (files without one untouched).
  1. **Crash at each of `ErasureStep(1..7)`, and at each Drive delete** (`KillPlan` then `restart()`): after the
     restart the selection is `ErasePending` while the marker holds (steps 1–5); no Google session of the owner
     is opened; `erase()` again completes; across every kill the fake Drive saw **zero sync-file creates**, the
     guest data was untouched (except the flagged guest copy at step 4), and the final state is exactly: zero Drive
     files with any `tallybookKind`, no Google database or protected copy or `convergedFrom` leftover of the owner,
     record and marker gone, link signed out, `signOutPending` cleared.
  1b. **The last window** (kills at `ErasureStep(6)` and `(7)`): the restart must end with link `Undecided` (the welcome screen), the flag
     cleared, an empty guest open, the selection `OpenGuest(offerAssociation = false)` (no association sheet, no
     `inspect`, no `createFromSeeds`), zero sync-file creates and zero Drive calls of any kind (recovery's sign-out
     needs none); a second restart changes nothing. Also with `signOut` failing once: the flag stays, the next start
     finishes it.
  2. **Background between steps 1 and 2**: hold `ErasureStep(1)` with a suspended gate, send `onBackground` (ON_STOP
     flush) and a foreground and a connectivity event to the open linked session of a dirty dataset, release → no
     sync-file `create`, no compaction create; the dirty rows are still local at the end.
  3. **In-flight create**: a publish suspended after its `create` was sent; the erasure cancels the session and
     deletes; the suspended create is then accepted by FakeDrive and stays hidden from the next two listings (lag) →
     the erasure ends `Erased` only after deleting it by its staged ID.
  4. **Partial failure and restart**: delete #k fails (5xx beyond backoff, offline, 403) → `Incomplete`,
     `ErasePending` after restart, nothing requested with the network down, retry finishes; the reauthentication's
     access-check file is the only Drive create and is not a sync file.
  5. **Block, scoped to the erased account**: with A's marker set and the stored link still A, foreground/
     background/connectivity, A's association entry points (`move`, `createFromSeeds`, `openRetained`,
     `mergeGuestInto`, join, convergence) and `GuestEraser` do nothing to Drive; every attempt to open A's dataset
     fails; **B's dataset (a second record on the phone) opens, syncs and publishes when B is linked** while A's
     marker stays.
  6. **Another account is never touched**: a phone holding A and B (datasets, `convergedFrom` leftovers, protected
     copies, a proven-B orphan and an unprovable orphan): after A's erasure, every B file is byte-identical and B's
     **parsed record** is equal (the DataStore document itself is rewritten by A's erase, so it is never compared
     whole), and only A's files are gone.
  7. **What is deleted for A**: the retained database, A's `convergedFrom` database, a proven-A orphan, two of A's
     protected copies, a CSV export and A's flagged guest copy → none remains; a `Diverged` guest copy is deleted as
     well, as the confirmation said; an unflagged guest is untouched.
  7b. **Flagged guest copy**: claim `Moved` and, separately, `Diverged` → after the erasure the open guest is a new
     epoch over a recreated seed-only file (no stale rows), the claim gone with the record; a claim held by B leaves
     the guest and B's record untouched.
  8. **Resume with the file already gone** (killed after step 5): `ErasePending`, resume completes with no error.
  9. **Gate scope after a restart and a failure**: a failed marker write (injected DataStore failure) is
     `Refused(LocalStorage)`, leaves the linked session open and publishing and the gate released, and the next tap
     completes; a failure after the marker is `Failed` and its Retry resumes; an `Incomplete` erasure leaves the
     process able to open B's dataset and to create a new account's dataset (`createFromSeeds`).
  10. Telemetry privacy for the events these runs raise (no ID, email, subject, token).

## Checks

Full host suite, the single-device simulation at 20 seeds unchanged and green, detekt, ktfmtCheck,
`:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
