# Stage 4 / Task 1 — `DatasetAccess` in sessions

> **Superseded (user decision 2026-12-09):** sign-out goes to the welcome screen and the signed-out account's data stays
> hidden, so no session is ever opened `SignedOut`. `DatasetAccess`, the session's `access`, the `SignedOut` gating and
> its tests were removed; `ActiveDatasetController.open`/`ensureOpen` take only the dataset. The text below is the
> original plan.

Blocks: task2, task3, task6, task13. Blocked by: stage 3.

## Goal

A Google dataset can be open without an account behind it: a session opened `SignedOut` has the same
database and screens as a linked one, no sync coordinator, and nothing in it can ask Google for a
token. Nothing reachable changes yet (every caller opens `Linked`, now explicitly).

## Context

- The product's "local access after sign-out"
  ([Access, association and backup](../../../../business-logic.md#access-association-and-backup)) keeps
  the retained dataset open with backup stopped. The cleanest way to stop it is to never build the
  coordinator, rather than build it and rely on its link check (`VerifiedDriveTokens.forOwner` already
  rejects a non-Google link before calling the client, but a built coordinator still runs cycles, shows a
  status and holds listeners).
- `ActiveDatasetController` and `DatasetSession` (stage-1 task8), `datasetScopeModule` and
  `syncScopeModule` (`di/DatasetScope.kt`, `di/SyncModule.kt`), and the places that resolve a
  `SyncCoordinator`.

## Behavior

- `core/model/dataset/DatasetAccess.kt`: `enum class DatasetAccess { Linked, SignedOut }`. `SignedOut` is
  valid only for a `Dataset.Google`; opening the guest `SignedOut` fails with
  `DataOutcome.Failure(DataError.InvalidInput(...))` and opens nothing.
- `ActiveDatasetController.open(dataset, access)` and `ensureOpen(dataset, access)`: **`access` is a
  required parameter, no default**, so every path that opens or restores a session must choose
  (a default would silently reopen a signed-out dataset as linked on a restore path). The access is stored
  on `DatasetSession.access` and declared in the Koin scope next to `Dataset`. `ensureOpen` reuses the open
  session only when dataset **and** access match; a different access closes and reopens the same database
  file (new epoch, so the shell re-keys). The guest passes `Linked` by convention (a `Dataset.Guest` with
  `Linked` is the only valid guest session).
- Update every call site **and test**, stage 2 and stage 3 alike (grep `\.open(` and `ensureOpen(` on the controller; this
  wave runs no other task that edits the controller or `GoogleDataErasure`, whose guest reopen is one of them):
  startup/selection (`DatasetTransitions`), `TransitionRunner.rollback` and `GoogleDataErasure` (guest),
  association (`move`, `createFromSeeds`, `openRetained`, `mergeGuestInto`), stage-3 `join`, the
  convergence's `onFailure { datasets.ensureOpen(X) }` and its final `open(W)`, the whole-copy choice's
  re-open paths; each passes `Linked` explicitly unless it is restoring a session it remembered (then it
  passes the remembered access). List the call sites found in the task's As built.
- Gating, in one place per consumer, all keyed on `DatasetAccess.Linked`:
  - `syncScopeModule`: the sync `SessionLifecycleListener` is the coordinator only for a Google dataset
    opened `Linked`; otherwise `SessionLifecycleListener.None`.
  - `backupSourceOrNull()` (Profile) and `SessionBackupsMissingGateway.coordinator()` return nothing for
    `SignedOut`, and must not resolve (and so construct) a `SyncCoordinator` there; `getOrNull` on a scoped
    definition builds it.
  - Grep every other resolution of `SyncCoordinator`, `SyncCycle`, `OwnerDrive`, `CycleContext`,
    `VerifiedDriveTokens`, `ListingInspector` and the debug module, and in particular the stage-3
    consumers: the whole-copy choice gateway and its `WholeCopyChoice`, `SyncCoordinator.exclusive`, the
    update-required status/`StoreLink` wiring in Profile, and `DatasetConvergenceTrigger`; gate each the
    same way (a `SignedOut` session has no pause to choose about, no cycle to exclude and nothing to
    converge). List what was found in As built.
- A `SignedOut` session is fully editable: repository writes land in the dataset and its triggers enqueue
  them in `sync_outbox`, exactly as when linked (they publish later, after the same account signs in). It
  never creates a Drive request or a `GoogleAccessClient` call.
- Closing a `Linked` session while a cycle runs already cancels and joins its jobs (`closeCurrent`); the
  switch to `SignedOut` goes through that same close, so an in-flight upload ends in the persisted staged
  state that the next linked cycle reconciles.

## Tests (androidHostTest, real controller and file-backed test driver factory)

- `open(google, SignedOut)`: `session.access == SignedOut`, `scope.getAll<SessionLifecycleListener>()`
  contains no coordinator, no definition of `SyncCoordinator`/`WholeCopyChoice` is ever built (assert
  through definitions that fail if built), Profile's view model has no `backupSource`, the D3 gateway
  reports no status.
- A fake `GoogleAccessClient` and fake Drive remote that fail the test on any call: open a `SignedOut`
  session, run foreground/background/connectivity events through `SessionForegroundRelay`, edit rows →
  zero client calls, zero remote calls; the edit is in `sync_outbox`.
- `ensureOpen(same dataset, other access)` reopens (new epoch, old scope closed, same rows);
  `ensureOpen(same, same)` returns the same session; `open(Guest, SignedOut)` fails and leaves the previous
  session untouched.
- Regression: a `Linked` Google session still builds its coordinator and starts it on `onOpen`; stage-3
  convergence failure restores the `Linked` session it had.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
