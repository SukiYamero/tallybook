# Stage 4 / Task 8 — Erase marker, per-account gate, open policy, `ErasePending`, sign-out pending, clear authority

> **Superseded or reworked:** Partly superseded by [task32](../task32/task.md) (guest-copy state, facts reader, the D3 refusal and its strings removed; D3's erase never refuses) and reworked by [task23](../task23/task.md) and [task25](../task25/task.md) (the marker carries the persisted plan). See [erasure-redesign.md](../erasure-redesign.md).

Blocks: task11, task12, task15. Blocked by: task3, task6, task7.

## Goal

An unfinished Google erasure is a persisted fact on the device (per account) and an in-process fact from the moment
the person confirms. While either holds **for that account**, its dataset cannot be opened, none of its cycles can
create or compact, and nothing can upload; every other account's dataset opens and syncs normally. The only way
forward is finishing the erasure. The sign-out that ends an erasure cannot be lost to a crash.

## Context

- Product rule: "Partial deletion stays visibly incomplete and cannot be followed by automatic re-upload."
- The marker is the `googleErasePending` field of the account's `RetainedRecord` (task2), so one edit covers the
  record and its marker and `clear(subject)` removes both; no state "record gone, marker alive".
- **The window the marker alone leaves open**: between the confirmation and the moment the session's jobs are
  cancelled, the open coordinator is alive (an ON_STOP flush after the person taps Borrar would publish). The gate
  closes it; the controller refuses to open, and the cycle refuses to create or compact, while it is held.
- With several accounts both locks are **scoped to the account being erased**: A's pending erase must not stop B's
  dataset from opening or syncing (task6 selects B normally).
- `selectStartup` (task6), `GuestEraser` (task7), `DatasetRecovery` (task7), `DatasetAssociation` (`openRetained`,
  `move`, `mergeGuestInto`, `createFromSeeds`, stage-3 `join`), `DatasetConvergence`, `SyncSession`,
  `CycleContext.sessionIsCurrent`.

## Behavior

- **Marker writes**: `RetainedDatasetRepository.markGoogleErasePending(subject)` (fails with `InvalidInput` without
  that record; idempotent; one edit). `retain`/`convergeTo` of a record that carries the marker are refused with
  `ErasePendingException`; `convergeTo`, `clearConvergedFrom` and flag edits preserve it (tested). Operation key
  `RETAINED_DATASET_MARK_GOOGLE_ERASE_PENDING` (registry line).
- **Clear authority** (introduced here; task3 and task7 call `clear(subject)` without it): `enum class ClearAuthority
  { LocalErase, ErasureCompleted }` and `clear(subject, authority)`. On a record that carries the marker it succeeds
  only for `ErasureCompleted` (task11); `LocalErase` (the D3 local erase and
  `DatasetTransitions.forgetRetainedWithoutFile`, the `retrySelection` path for a record whose file is gone, which
  never reaches a marked record because selection returns `ErasePending` first) gets `ErasePendingException` and
  changes nothing. There is **no other authority and no discard**: a marked record can only be finished.
  **Every `retained.clear` call site is updated here** (grep); `RetainedDatasetEraser.eraseLocal` gains a required
  `authority` parameter and passes it. Without the marker every authority clears as before.
- **Sign-out pending**: the device DataStore gains `retained_sign_out_pending` (a separate **string** key, not part of
  the record document) holding **the subject whose erasure owes a sign-out**, and the repository gains
  `signOutPending: Flow<DataOutcome<String?>>` and `clearSignOutPending()`. `clear(subject, ErasureCompleted)` sets it to
  that subject **in the same DataStore edit** that removes that record and its marker (other authorities never set
  it), so there is no instant at which the record is gone and the sign-out is not recorded as owed. A failed read is a
  failure, never "none". Why a flag and not "clear the
  marker after the sign-out": the marker means "Drive may still hold data, resume the Drive part", which would need
  the owner's token after sign-out; the flag says only "finish the sign-out" and is crash-safe because it is written
  atomically with the clear.
  - `selectStartup(...)` takes it: **link `Google(S)` with `S == signOutPending` → `OpenGuest(offerAssociation = false)`
    before any other link-based branch** (a read failure still gives `GuestWithError`), so a phone whose link is still
    the erased account's, with no record, never offers an association and never creates anything while the sign-out is
    owed. The override is for that subject only: a link to any other account is selected normally.
  - `DatasetRecovery` (it runs first inside the startup transition, before selection) finishes it: when the flag names
    `S` it calls `accountLinks.signOut()` **only if the link is still `Google(S)`**, then `clearSignOutPending()`; a link
    that is `guest`, undecided or another account just clears the flag (the person already signed out, or signed into
    someone else, and must not be signed out of that account); a failing sign-out is reported, keeps the flag and is
    retried at the next start. It never throws. A successful `DatasetTransitions.signOut()` (and `connectDrive` of
    another account) also clears a stale flag.
  - `GoogleAccountErasure` (task11) does the same inline right after the clear.
- `StartupSelection.ErasePending(val dataset: Dataset.Google)`: chosen when the **dataset that would open** carries the
  marker: link `Google(X)` and X's record marked (whatever else is stored), or link `Guest`, setting on, and `last`'s
  record marked. It opens the guest and offers nothing (no association, no merge). Linked as B with only A marked
  selects B normally (`OpenGoogle(B)` or B's association): A's pending state is shown by the UI through the store
  (task16), never by blocking B. The marker takes precedence over the file-missing check for its own subject (the
  crash window of task11). Exhaustive `when`s over `StartupSelection` that this variant breaks, updated here:
  `DatasetTransitions.dataset()`, `DatasetTransitionHost` (draws nothing; task16 draws the pending sheet) and
  `AssociationViewModel.offerTarget()` (no offer), plus any stage-3 consumer the grep finds.
- **`ErasureGate`** (`core/data/dataset`, app-level singleton): `hold(subject)`, `release(subject)` (idempotent),
  `isHeld(subject)`, a thread-safe set of subjects. `SyncSession` takes it and knows its own session's subject:
  `pin()` returns false and `isCurrent()` returns false while **that subject** is held, so `SyncCoordinator.execute`
  starts no cycle and the check "right before a file is created" (publish and compaction upload, both through
  `sessionIsCurrent`) stops any cycle already running; another subject's sessions are unaffected. A compaction's
  cleanup deletes may finish. Bindings in `syncScopeModule` and `datasetModule` (registry lines).
  **The gate is scoped to the erasure transition, never to the process.** It covers only the window in which the
  marker or the close is not yet in place; afterwards the persisted marker (and the `Closing` state, which
  `SyncSession.isCurrent()` already treats as not current) is the lock. `GoogleAccountErasure` (task11) holds it
  first and releases it in a `finally`: (a) on **any exit before the marker is persisted** (failed marker write,
  refusal, cancellation); (b) once the marker is persisted and the retained session is no longer `Open`. Also
  released, defensively and idempotently, by `RetainedDatasetEraser.eraseLocal` after a clear with `ErasureCompleted`
  (the repository knows nothing about the gate).
- **The open choke point, per account**: `ActiveDatasetController` takes an `OpenPolicy` (a `fun interface` returning a
  `DataError?` for a dataset); `open` and `ensureOpen` consult it first, inside their lock, for every
  `Dataset.Google` and return `DataOutcome.Failure` when it refuses. The bound policy refuses a Google dataset when
  its **own subject** is gated or its **own record** carries the marker, and refuses every Google dataset when the
  store cannot be read (an unreadable store is never "no marker"). The guest is never refused, and another account's
  dataset is never refused because of A's marker. Private short-lived drivers (`AssociationStorage.withDatabase`) are
  not sessions and are not refused. Consequently no caller can reopen A's dataset by any path, stage 2 or stage 3
  (association, join, convergence, whole-copy choice, a restore after a failed transition); the implementer greps
  every `open`/`ensureOpen` with a Google dataset and lists them in As built. The explicit guards on the
  `DatasetAssociation` operations for a marked subject (`openRetained`, `move`, `mergeGuestInto`, `createFromSeeds`,
  `join`) throw `ErasePendingException` first so the user-facing error is typed.
- `GuestEraser`: `eraseIfBackedUp()` returns without deleting while the **claiming** record carries the marker (the
  guest copy of moved data is erased by the Google erasure itself); new `suspend fun guestCopyState(record):
  GuestCopyState` = `NotPending` (claim `None`) · `Moved` (claim set and `guestHoldsMoreThan` false) · `Diverged` (the
  claim is `Diverged`, or the guest holds data the dataset would still change) · `Unknown` (an unreadable guest or
  dataset). A `Diverged` or `Unknown` copy never licenses a delete in the D3 rule below. **It reads the record's
  dataset through a private driver whenever that dataset is not the open session** (including while the guest is
  open, which is the state of a resumed erasure; `readGoogle`'s "guest open → null" rule exists to protect the guest
  file from deletion and does not apply to reading the Google database), reusing `guestHoldsMoreThan` over that read; a
  closing session answers `Unknown`.
- `RetainedFactsReader.read(record): RetainedFacts` (`hasProtectedCopy` = `ProtectedCopyStore.hasAny(subject)` (copies tagged with this account's hash, task3); `guestCopy` = `guestCopyState(record)`):
  the one place that says what an erasure of this account would also delete. The erasure preflight (task11) and its
  confirmation (tasks 15, 16) show exactly these facts, so no confirmation hides a diverged guest copy or a
  protected copy.
- **D3 local erase and the flagged guest copy**: `GoogleDataErasure.erase()` applies the guest-copy rule so account rows
  are never left in the guest: `Moved` → the guest copy is deleted with it (`alsoGuestCopy`), `NotPending` → as
  before, `Diverged`/`Unknown` → the erase is **refused** (`Deferred<LocalEraseResult?>`: `Erased` |
  `Refused(GuestCopyDiverged)`; not a transition failure), nothing changes, and the D3 sheet says "Hay datos del modo
  invitado que todavía no pasaron a tu cuenta. Vuelve a respaldar para terminar de pasarlos." (new key in
  `sync_strings.xml`, four locales, owned by this task; `BackupsMissingGateway.erase()` and its view model are
  adapted to the result). There is no way to delete a diverged copy knowingly: backing up again finishes passing it
  on, and the claim clears when the first base verifies.
- `DatasetRecovery` keeps its orphan rule (task7); a record naming the file is never an orphan, marker or not.
  `retrySelection`'s "forget a record without a file" path never runs for a marked record.
- `AccountLinkRepositoryImpl.connectDrive` is unaffected (task6): the same account can always link, which is how a
  pending erase is resumed.

## Tests

- Repository: default false for stage-2, stage-3 and two-account stores; mark then read per record (the other
  record unmarked); mark without a record fails; `clear` with each authority with and without the marker;
  `retain`/`convergeTo` refused while marked; `convergeTo`, `clearConvergedFrom` and the flag edits preserve it;
  `clear(ErasureCompleted)` sets `signOutPending` to the erased subject atomically (a simulated DataStore failure
  leaves both unchanged); `LocalErase` never sets it.
- `StartupSelectionTest`: marker with each link (Guest + setting + `last`, Google of the marked owner, Undecided);
  linked as **B with only A marked** → B selected normally; marker with the file missing → `ErasePending`; no marker
  with the file missing → unchanged; `signOutPending = A` with link `Google(A)` and no record → `OpenGuest(false)`; with link `Google(B)` → B selected
  normally (the override is A-only).
- Recovery: the flag naming A with link `Google(A)` calls `signOut` once and clears it; with a `guest` link or with
  link `Google(B)` it only clears it and **never signs B out**; a successful `DatasetTransitions.signOut()` clears a
  stale flag; a
  failing `signOut` keeps the flag and the next start retries; a flag read failure → `GuestWithError`.
- Choke point: with A's marker set, `open`/`ensureOpen(A, any access)` fail without creating a scope; **B's dataset
  opens and its coordinator runs a cycle and publishes**; the guest opens; an unreadable store refuses Google; with
  A gated and no marker A's open is refused and works after `release(A)`.
- Gate: a real linked coordinator of A over a dirty dataset with A gated: foreground, **background (ON_STOP flush)**,
  connectivity and Back up now create nothing and compact nothing; a cycle paused between listing and create sees the
  gate held and creates nothing; a second coordinator for B (gated only for A) is unaffected.
- **Gate scope** (the process must never stay unable to open): (a) the marker write fails after the gate was taken →
  the erasure is **refused** (`Refused(LocalStorage)`, task11: nothing was changed, so this is not a pending
  erasure), gate released, the linked session still open and a foreground cycle publishes again; the person's next tap
  re-holds and completes; (b) an erasure that ends `Incomplete` releases the gate (the marker keeps A closed); (c) a `clear` with
  `ErasureCompleted` releases a held gate; (d) a cancelled erasure before the marker releases it.
- Zero-upload property (real controller, fake Drive that records every call): with A's marker set, run startup,
  foreground, background, connectivity events, association entry points for A (including join and convergence entry
  points) and `GuestEraser` → no **sync-file** `create` for A at all (a sync file is a created file whose
  `tallybookKind` is `base` or `change`; the verifier's access-check file is not one, see task9), no coordinator
  constructed for A, A's session never opened, guest data untouched; B's operations proceed.
- `guestCopyState`: each of the four outcomes (`Unknown` when unreadable); **on resume** (guest session open, the
  claimed dataset not open) it reads the Google database through a private driver and reports `Moved`/`Diverged`
  correctly instead of `Unknown`. D3 erase: `Moved` deletes the guest
  copy; `Diverged` and `Unknown` refuse and change nothing; `RetainedFactsReader` agrees with the files on
  disk and ignores B's copies.
- Clear authority: every call site passes the intended authority (a test per site: D3, `retrySelection`,
  `GoogleAccountErasure`).
- Each guard has a direct test (`ErasePendingException` from each association operation; guest erase skipped).

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
