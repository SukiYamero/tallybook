# Stage 4 / Task 8 — `AccountReplacement`: assess, then replace the retained account

Blocks: task15. Blocked by: task3, task4, task7.

## Goal

When this phone retains account A's dataset and the person signs in as B, the app can say exactly what may
happen, and an explicit replacement removes A's local data only when it is protected by a verified backup,
leaving A's Drive files untouched and never leaving A's rows behind to be offered into B.

## Context

- Product rule: "signing in as B while A's data is retained: offer reconnecting A or an explicit
  replacement, allowed only when A's data is protected by a verified backup." The mismatch guard in
  `connectDrive` (stage-2 task20, `AnotherAccountRetained`) stays as defense in depth: replacement clears
  the record *first*, then the normal link follows (task15).
- The retained record holds the owner's subject only, never an email, so copy cannot name account A (flagged
  for the user in tasks.md).
- `RetainedProtectionReader` (task4), `RetainedDatasetEraser`, `ProtectedCopyStore.list`/`deleteAll`
  and the `ReplaceRetainedAccount` kind (task3), the marker, `ClearAuthority`, `RetainedFactsReader` (facts: protected copy and `guestCopyState`) and
  `GuestEraser.guestCopyState` (task7), `DatasetTransitions.runTransition`.
- **The flagged guest copy**: with `guestPendingErase` the guest file still holds A's moved rows. If it
  survived a replacement, B's association would offer to move A's rows into B. So: guest copy `Moved` →
  deleted with the replacement; `Diverged` (or unreadable) → replacement is refused (`GuestCopyDiverged`)
  because deleting would lose data the person created after the move and keeping it would leak A's rows
  into B; the way out is the explicit destructive exit (task16/17) or signing in as A to finish the merge.
- **Protected copies** (stage-3 whole-copy choice) hold A's data on this phone only; replacement deletes them
  and tells the person (user decision recorded in tasks.md; alternative: refuse).

## Behavior

- `core/data/dataset/AccountReplacement.kt` (app-level, bound in `datasetModule`):
  - `suspend fun assess(newSubject: String): ReplacementAssessment`, read-only: `NothingRetained` · `SameAccount`
    (the normal link proceeds and the dataset reopens) · `Replaceable(lastBackupAt: Instant?,
    facts: RetainedFacts)` (task4 `Protected`, or `Absent`: the record's file
    is gone, so only the record needs clearing; `guestCopy` is `NotPending` or `Moved`) ·
    `Refused(refusal, facts)` · `Unreadable(error, facts)` (record, protection or guest-copy read failed, or the session is
    closing: never replaceable, the caller offers Retry).
  - `sealed interface ReplacementRefusal`: `Unprotected(reason: UnprotectedReason, pause: SyncPause?)` ·
    `SameAccount` · `GuestCopyDiverged` · `ErasePending` is a `Unprotected` reason from task7.
  - `fun replace(newSubject: String): Deferred<ReplacementResult?>` through `runTransition(ReplaceRetainedAccount)`;
    the block returns `Replaced` or `Refused(refusal)` (a refusal is a result, not a failure; every refusal
    kind above, including `SameAccount`) and the transition ends `Idle`:
    1. remember the open session's (dataset, access) if it is the retained dataset's;
    2. close the retained session if open (stops writes before the check);
    3. **re-assess now**, under the transition lock with no session writing: only `Replaceable` / `Absent` /
       `NothingRetained` goes on; anything else restores step 1's session (`ensureOpen(dataset, remembered
       access)`) and returns `Refused(...)`; **if that restore is itself refused or fails** (the open policy,
       an unreadable file) the guest is opened (`ensureOpen(Guest, Linked)`) and the result is still `Refused`,
       so the person never ends with no dataset open. The earlier `assess` was advice; this one decides;
    4. `RetainedDatasetEraser.eraseLocal(record, RetainedDataset, alsoGuestCopy = (guestCopy == Moved),
       authority = Replacement)` (file, sidecars, `convergedFrom`, protected copies, the moved guest copy,
       exports, record);
    5. `datasets.ensureOpen(Dataset.Guest, Linked)`.
  - `Refused` and `Unreadable` carry the same `RetainedFacts` (task7's reader) so the destructive exit's
    confirmation (task15) names the diverged guest copy and the protected copies even when replacement was
    refused (a facts read that itself fails is reported as "unknown", never as "nothing to delete").
  - Drive is never touched: A's files stay, and A's data comes back by signing in as A later (stage-3 join).
- The link of the new account is **not** written here: task15 continues with the normal Drive consent and
  `connectDrive(B)`, which now passes the guard because the record is gone. If that consent is cancelled the
  person is a guest with an empty guest dataset; A's data is safe in Drive.
- Offline: assessment and replacement are local and work offline; the following B sign-in, Drive consent and
  association need the network and fail on their own.
- A crash after step 4's file delete and before the record clear leaves a record whose file is missing: the
  next `assess` gives `Replaceable` (`Absent`) and the existing selection reports `RetainedDatasetFileMissing`,
  never a new dataset.

## Tests (androidHostTest, real controller, file-backed datasets, task4's real reader)

- `assess` for each outcome: no record; same subject; protected (date from `lastPublishAt`, null date);
  `hasProtectedCopy` true/false; each unprotected reason (unsent change, staged file, pause, building, erase
  pending, `missingStreak` 1); file missing → `Replaceable`; record read failure, unreadable database and a
  closing session → `Unreadable`; flagged guest `Moved` → `Replaceable(guestCopy = Moved)`, `Diverged` and
  unreadable guest → `Refused(GuestCopyDiverged)`.
- `replace` happy path: retained dataset open `SignedOut` (and separately closed behind the guest): file and
  sidecars, `convergedFrom`, protected copies gone, record cleared, guest open and its rows untouched, no
  Drive call (fake remote that fails on any call), link unchanged; with a moved guest copy the guest file is
  deleted and B's later `inspect` does **not** offer a merge of A's rows (`guestHasUserData` false).
- Race: `assess` says `Replaceable`, then a row is written in the open signed-out session, then `replace` →
  `Refused(Unprotected(UnsentChanges))`, the same dataset and access are open again, the row is still there.
- A refused `replace` whose restore of the previous session is itself refused (open policy) or fails opens the
  guest and still returns `Refused`; `Refused`/`Unreadable` carry facts equal to the files on disk.
- `replace` for the same subject returns `Refused(SameAccount)` and with no record changes nothing; a failure
  in step 4 → `Failed(Retry)`, guest reopened, retry completes.
- After `replace`, `connectDrive` for B (fake client/verifier) succeeds where it was rejected before; for a
  third account with the record still present it is still rejected.
- Killed between steps 4 and 5, restart: `RetainedDatasetFileMissing` is reported and `replace` can be re-run.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
