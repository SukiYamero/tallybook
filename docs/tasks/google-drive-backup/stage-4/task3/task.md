# Stage 4 / Task 3 — Shared local erase: kinds, copy, exports eraser, owner-scoped eraser, protected copies

Blocks: task5, task8, task11, task15. Blocked by: task1, task2, task6 (it rewrites `GoogleDataErasure`, reads the per-subject record and edits the host after task6 removed its `Blocked` screen).

## Goal

The pieces every erasure shares exist once and are scoped to one account: the transition kinds with their
progress and failure copy, an eraser for the files an account's data leaves on the phone, protected copies that
can be attributed to an account, and the D3 local erase rebuilt on top. Nothing here ever touches another
account's data.

## Context

- Several accounts can have a dataset on the phone (task2). An erase is always of **one** account's data: the
  signed-in owner's (Google erasure) or the open dataset's (D3). Another subject's records, databases and
  protected copies are never deleted.
- What one account's data leaves on the phone, as of stage 3:
  1. its dataset `tallybook-<id>.db` (+ sidecars) in `noBackupFilesDir`;
  2. a former dataset left by a convergence (`record.convergedFrom`);
  3. **protected copies** written by the whole-copy choice (stage-3 task18, `ProtectedCopyStore { save; list }`): a full encoded copy of that dataset's rows, under `noBackupFilesDir/protected-copies/`;
  4. kept orphan databases (a `ready` Google file no record names, reported by recovery);
  5. the newest CSV export (Android `cacheDir/exports/`, iOS `NSTemporaryDirectory()/tallybook-<date>.csv`),
     not tagged by dataset or account.
- **Attribution of files to an account** (what "this account's" means):
  - recorded datasets and `convergedFrom` leftovers: by the record (task2);
  - **protected copies**: attributed by an **owner tag in the file name**, not by the record, so a copy stays
    attributable after a convergence (`X`→`W`, `convergedFrom` cleared) or after a record was forgotten. This needs a
    change to the stage-3 naming (stage-3 task18 is not implemented yet; the exact name is below and is to be folded
    into that spec). the store has no bulk delete (stage 3 removed `deleteAll`), so every removal names one owner;
  - **unrecorded orphans**: a `tallybook-<id>.db` that no record of any subject names is attributed to an
    account only on proof: it is opened through a private driver and its `sync_state.ownerSubject` equals the
    account's subject. A file that cannot be read, has no `sync_state` row or names another subject is **kept**
    (and reported by recovery as today). Protected copies of an orphan follow the orphan's attribution.
- A file the user already shared from the CSV sheet is outside the app; the confirmations say so.

## Behavior

- `core/data/export/LocalArtifacts.kt` (commonMain interface) `suspend fun clearExports(): DataOutcome<Unit>`:
  Android deletes every file under `cacheDir/exports` (a missing directory is success); iOS deletes
  `tallybook-*.csv` in `NSTemporaryDirectory()`. Bound in `ExportModule.android.kt` / `.ios.kt`; operation key
  `EXPORT_CLEAR` (registry line). The exports are not account-tagged, so any erase clears them (a copy of
  whichever dataset was open); a failure is reported and treated as best effort.
- **Protected-copy naming (exact, for stage-3 task18)**:
  `<noBackupFilesDir>/protected-copies/<ownerTag>-<datasetId>-<yyyyMMdd'T'HHmmss>.tallybook.gz` where
  `ownerTag` = the first 16 lowercase hex characters of `SHA-256(UTF-8 subject)` of the dataset's owner (a hash, so
  the account ID is not written into a file name), `datasetId` is the dataset the copy was taken from and the
  timestamp is the stage-3 one. Parsed with `^([0-9a-f]{16})-(.+)-(\d{8}T\d{6})\.tallybook\.gz$` (the dataset ID
  contains hyphens; the 16-hex tag and the fixed timestamp anchor both ends). `ProtectedCopyStore.save` therefore
  takes the owning `Dataset.Google` (it always has one: the whole-copy choice runs in a Google session), and `list()`
  returns each file's `(ownerTag, datasetId, timestamp)`. A pre-tag file name (`<datasetId>-<ts>…`, only possible
  from a development build) is attributed by dataset ID to the record that names it as `dataset` or `convergedFrom`
  and otherwise **kept**.
- `ProtectedCopyStore` (stage 3, as renamed above) gains `suspend fun deleteFor(subject: String)` (deletes every file
  whose `ownerTag` is that subject's tag, whatever the dataset ID) and `suspend fun hasAny(subject: String): Boolean`; the
  Android actual lists the directory (a missing directory is success / false); the iOS actual answers success / false.
- `internal class RetainedDatasetEraser(datasets, retained, storage, artifacts, protectedCopies)` in
  `core/data/dataset`, a plain suspend function (it never starts a transition; callers hold one):
  `eraseLocal(subject: String, scope: LocalEraseScope, alsoGuestCopy: Boolean = false, afterFile: suspend () -> Unit =
  {})`:
  1. read the subject's record; close the session when it is the open one (completes at the next foreground when
     the Activity is stopped, so only user actions call it);
  2. compute the dataset IDs to delete: `LocalEraseScope.RetainedDataset` = the record's `dataset` and
     `convergedFrom`; `LocalEraseScope.OwnerData` = those plus every **proven** orphan of this subject (above);
  3. delete those databases (sidecars first, **strict**: a failure throws so the caller's transition fails or the
     erasure stays pending);
  4. `protectedCopies.deleteFor(subject)` (strict, same reason; both scopes: every copy tagged with this subject,
     including copies taken from a dataset that a convergence since replaced);
  5. only when `alsoGuestCopy`: if the guest session is open, **close it first** (`closeCurrent`), then
     `storage.delete(Dataset.Guest)`, and at the end of `eraseLocal` (after the record is cleared) `ensureOpen(Guest,
     Linked)` again, so the open guest is a new epoch over a recreated, bootstrapped, seed-only file and no stale
     handle keeps showing the deleted rows;
  6. `artifacts.clearExports()` (best effort);
  7. `afterFile()` (task11's crash checkpoint sits exactly between the files and the record), then
     `retained.clear(subject)`, then the guest reopen of step 5 when it applies.
  The file goes before the record (a kill in between leaves a record whose file is missing, which selection
  reports and never replaces with a new dataset; task8 makes the Google-erase resume tolerate it). Idempotent.
  It never reads, deletes or reorders another subject's record, database or copy (tested).
- `GoogleDataErasure.erase()` (D3, "Borrar de este teléfono") keeps its API and behavior for the open Google
  dataset's account: `runTransition(EraseGoogleData) { eraser.eraseLocal(openSubject, RetainedDataset);
  ensureOpen(Guest, Linked) }`, so it also clears the exports, protected copies and `convergedFrom` of that
  account only. There is no `discard()` and no other local-removal entry: the product offers no destructive local
  exit (the D3 sheet is the only local erase). Task8 adds the guest-copy rule and the clear authority.
- `TransitionKind` gains `EraseGuest` and `EraseGoogleAccount`. `DatasetTransitionHost` maps their working and
  failure titles and bodies (typed `when` mapping); strings in a new
  `composeResources/values{,-en,-es-rAR,-pt-rBR}/erasure_strings.xml`, es as base, others per
  [wording](../../../../wording.md). Proposed es:
  - `EraseGuest`: working "Borrando los datos de este teléfono." / failed "No pudimos borrar los datos de este
    teléfono" + "Inténtalo de nuevo.";
  - `EraseGoogleAccount` (superseded: task25/task26 removed its failure screen and the `erasure_google_failed_*` keys; only the
    working text survives, as `erasure_google_working`): working "Borrando tus datos de Google. Puede tardar un momento." / failed "No pudimos
    terminar de borrar tus datos" + "Lo que falta sigue pendiente y nada se respalda mientras tanto. Inténtalo de
    nuevo." This failure copy is only correct **after** the erase marker is persisted; a failure before it (the marker
    write) is a refusal that changes nothing, with its own message ("No pudimos empezar el borrado. No se borró nada y
    tus respaldos siguen funcionando.", task16), see task11.
- No entry point is added.

## Tests

- Two accounts A and B, each with a database, a `convergedFrom` leftover and protected copies; `eraseLocal(A,
  OwnerData)` removes A's databases, leftover and copies and A's record, leaves **B's parsed record and every B
  file** (databases, leftover, copies) unchanged (the tests compare B's parsed record and B's files, not the whole
  DataStore document), and `last` follows rule of task2; `RetainedDataset` leaves A's orphans; `alsoGuestCopy` with the guest session open closes
  it, deletes the file and reopens it: the open guest is a **new epoch** over a recreated seed-only file, never a
  stale handle (flagged record, erase, then read the open guest); re-running after each partial state succeeds; a failing database or protected-copy delete throws
  and keeps the record; a failing `clearExports` is reported and does not stop the rest.
- Orphan attribution: an unrecorded database whose `sync_state.ownerSubject` is A is deleted by A's `OwnerData`
  erase; one owned by B, one with no `sync_state`, one unreadable and one that is another record's
  `convergedFrom` are kept; B's `OwnerData` erase never deletes A's orphan.
- `ProtectedCopyStore`: `deleteFor(subject)` deletes exactly the files tagged with that subject's hash, whatever the
  dataset ID; the name regex is pinned against `save`'s naming (IDs with hyphens parse); `hasAny(subject)`; a
  pre-tag name is attributed by dataset ID or kept. **Convergence then erase**: copies taken while on dataset `X`,
  then `X`→`W` (`convergedFrom` later cleared), then A's erase or D3 erase deletes them; B's copies survive.
- `GoogleDataErasureTest` passes unchanged in meaning (single account); plus B untouched; exports and A's
  protected copies gone.
- The host maps every `TransitionKind` (a test iterates `TransitionKind.entries` and resolves each string).

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
