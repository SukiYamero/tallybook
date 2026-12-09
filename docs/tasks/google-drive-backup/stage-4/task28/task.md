# Stage 4 / Task 28 — Single-device simulation: the erasure matrix reworked for the marker, the guest copy and auto-resume

Blocks: task29. Blocked by: task25. Reworks task12. Redesign: [erasure-redesign.md](../erasure-redesign.md) section 5.

## Goal

The Google erasure is proven, with the stage-2 kill mechanism (a real process restart), to write its marker first, to resume by itself from each of its nine checkpoints and at each delete, to wait offline and resume when the network returns, to delete a `Moved` guest copy first, to leave other accounts untouched and never to upload while unfinished, with the marker as the new oracle. Test sources only.

## Context

- The merged account-aware harness: `FakeDrive` (account registry, audit log, listing/delete lag, suspended uploads), `SimEnvironment` (`SimAccounts`), `SimDevice` (the production Koin graph over files, `KillPlan(point, nth)`, `arm`, `restart`, `boot`, `device.erase(reauthenticated = true)`), `ErasureMatrixSupport`, `ErasureCrashMatrixTest`, `ErasureInterruptionTest`,
  `ErasureAccountsTest`, `ErasePendingSimTest`, `GoogleAccountErasureSimTest`, `SimStoreFaults` (`failMarkWrites`, `failSignOuts`), the fake network monitor. A **kill is a process death**: `KillPlan` on a `SyncCheckpoint` followed by `restart()`; a throwing hook would run the transition rollback and prove nothing.
- Task24 already migrated every literal step to the `ErasureSteps` constants (the nine of redesign 5.2); this task uses only the constants. Oracle change: "zero files with any `tallybookKind`" becomes **"only erase markers"** (`assertDriveHoldsOnlyMarkers(expectedIds)`: every remaining file has kind `erase-marker`, its readable ids are a superset of the plan, no base, change, access-check or unknown file remains). A sync file is still a created
  `base` or `change`; the access-check file is the only other create the flow may make.

## Behavior (tests, deterministic, each failure prints the audit log)

1. **Marker first**: the audit shows the marker `Created` and read back **before the first `Deleted`**; its ids are exactly the persisted plan's (a P2 loser's included); no `Deleted` ever targets a marker; the local marker and the plan are persisted in one edit before any Drive write.
2. **Crash at each of the nine checkpoints and at each Drive delete** (`KillPlan` + `restart()`): after the restart the selection is `ErasePending` while the local marker holds (checkpoints 1 to 7); no Google session of the owner opens; **the erase resumes by itself** (the resumer runs once the monitor is online and the app in foreground), with **no re-authentication call**; across every kill the fake Drive saw
   **zero sync-file creates**; the guest file is byte-identical at every point when the claim is `None`; the final state is exactly: only markers on Drive (**one marker**, never two for the same ids across restarts), no Google database, protected copy, `convergedFrom` leftover or export of the owner, record and local marker gone, link signed out, `signOutPending` cleared. Killed inside the marker create (accepted, not read back): the resume
   probes the persisted ID and writes no duplicate.
2b. **The last window** (kills at `RecordCleared` and `SignedOut`): the restart ends with link `Undecided`, flag cleared, the selection `OpenGuest(offerAssociation = false)` (no association sheet, no `inspect`, no `createFromSeeds`), zero sync-file creates and zero Drive calls from recovery; a second restart changes nothing; with `signOut` failing once the flag stays and the next start finishes it.
3. **Offline waits, online resumes**: kill at `FirstDelete`, restart with the network down → no transition runs, the guest is open and usable and claim-free, the account's dataset does not open and nothing of it syncs, **zero Drive requests**; flip the monitor online → the resumer runs and completes; flip it offline mid-resume (a failing delete as `Offline`) → the marker stays, the next online event finishes it. A marked account that is **not** linked
   waits for its sign-in; B syncs and publishes meanwhile.
4. **Background between `Persisted` and `SessionClosed`**: hold `Persisted` with a suspended gate, send `onBackground` (the ON_STOP flush), a foreground and a connectivity event to the open linked session of a dirty dataset, release: no sync-file create, no compaction create; the dirty rows stay local until the erase deletes them.
5. **In-flight create**: a publish suspended after its `create` was sent; the erasure cancels the session, writes the marker, deletes; the suspended create is accepted later and stays hidden from the next two listings (lag) → `Erased` only after it was deleted by its staged ID. A create accepted **after** the final clean listing (the residual of redesign section 8) is not deleted by this run, is hidden by `OwnerDrive.listing()` and is
   swept by the next listing (a fresh `SimDevice` sign-in).
6. **Partial failure**: delete #k fails (5xx beyond backoff, offline, 403) → `Incomplete`, `ErasePending` after restart; a **consent failure** on resume → the failure screen state whose Retry (a user action) runs the interactive fallback once; wrong account refused and nothing changed; the marker create failing (401 twice, 403, offline) → `Incomplete` with zero deletes; the Drive-full case (`StorageFull` at the create) deletes one own change file,
   never a base, then succeeds.
7. **Block, scoped to the erased account**: with A's marker set and the link still A, foreground/background/connectivity and A's association entry points do nothing to Drive; every attempt to open A's dataset fails; **B's dataset opens, syncs and publishes** while A stays pending (unchanged from task12).
8. **Another account and its exports are never touched**: databases, `convergedFrom` leftovers, protected copies, a proven-B orphan, an unprovable orphan, **B's export and the guest's export**: after A's erasure every B file is byte-identical and B's parsed record equal; A's own export is gone.
9. **What is deleted for A**: the retained database, `convergedFrom`, a proven-A orphan, two protected copies, A's export: none remains.
10. **The guest copy (user decision D)**: claim `Moved` with a readable guest and, separately, a **corrupt** guest file → deleted at `GuestCopyErased`, **before the first Drive request** (audit order), the claim released, the open guest a new epoch over a fresh file; claim `None` → the guest file byte-identical and the session the same epoch; a claim held by B's record leaves the guest and B untouched; a kill right after `Persisted` or
    `SessionClosed` resumes with the guest-copy step done first, also **offline** (recovery runs it with no network).
11. **Resume with the files already gone** (killed after `LocalFiles`): `ErasePending`, the resume completes with no error and no second marker.
12. **Gate scope after a restart and a failure**: a failed local-marker write is `Refused(LocalStorage)`, the gate released, the session still publishing, the next tap completes; a failure after the marker is `Failed` and its Retry resumes; an `Incomplete` erasure leaves the process able to open B's dataset and to create a new account's dataset.
13. **`TooManyDatasets`**: a Drive with 61 datasets refuses before any change (no marker, no gate, session intact).
14. **Marker removed mid-erasure**: rewritten once; a second removal → `Incomplete(MarkerMissing)`.
15. **A fresh start after the erasure**: the same account links again on the same device: Drive holds only a marker, `JoinTarget.Empty` → a **new** dataset with a new ID is created and publishes; the old marker never matches it; the next cycle is `UpToDate`, never `ErasedElsewhere`.
16. **Frozen set**: a dataset created by another device after the plan is neither deleted by the run nor by its resume.
17. Telemetry privacy for every event these runs raise (no ID, device name, email, subject, token), including the marker events.

## Harness changes (test sources only)

- `FakeDrive`: `DriveEvent.Created.isMarker`, `markers()`, `files(excludingMarkers)`, real marker behavior in its `SyncRemote` (the paused task17's `DeleteEvidence.erasing` and `ErasureWindow` belong to task29); `SimPhone` real marker behavior. `SimDevice`: a fake `DeviceModel` with a settable name; the fake network monitor drives `PendingErasureResumer`.
- The old "zero Drive files" helpers are replaced, not kept beside the new oracle.

## Checks

Full host suite, the single-device simulation at **200 seeds** (`-Ptallybook.simSeeds=200`, extended with an erase-and-fresh-start action and the marker oracle), detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. No device.
