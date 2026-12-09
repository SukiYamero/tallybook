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
  3. **protected copies** `noBackupFilesDir/protected-copies/<datasetId>-<yyyyMMdd'T'HHmmss>.tallybook.gz`
     written by the whole-copy choice (stage-3 task18, `ProtectedCopyStore { save; list; deleteAll }`): a full
     encoded copy of that dataset's rows;
  4. kept orphan databases (a `ready` Google file no record names, reported by recovery);
  5. the newest CSV export (Android `cacheDir/exports/`, iOS `NSTemporaryDirectory()/tallybook-<date>.csv`),
     not tagged by dataset or account.
- **Attribution of files to an account** (what "this account's" means):
  - recorded datasets and `convergedFrom` leftovers: by the record (task2);
  - **protected copies**: the file name starts with the dataset ID and ends with a fixed 15-character timestamp
    (`-\d{8}T\d{6}\.tallybook\.gz`), so the dataset ID is parsed from the name by that suffix (dataset IDs
    contain hyphens; the timestamp does not), and a copy belongs to the account whose record names that ID as
    `dataset` or `convergedFrom` at the time of the erase. `deleteAll()` (stage 3) deletes every account's copies
    and **must not be used** by any stage-4 code;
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
- `ProtectedCopyStore` (stage 3) gains `suspend fun deleteFor(datasetIds: Set<DatasetId>): DataOutcome<Unit>` and
  `list()` exposes (or this task adds a `datasetIdOf(name)` helper over) the parsed dataset ID of each file; the
  Android actual deletes exactly the files whose parsed ID is in the set (a missing directory is success); the
  iOS actual answers success. "Has a protected copy for these IDs" is `list()` filtered by ID.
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
  4. `protectedCopies.deleteFor(ids)` (strict, same reason; both scopes; only the copies of the IDs deleted in step 3);
  5. `storage.delete(Dataset.Guest)` only when `alsoGuestCopy`;
  6. `artifacts.clearExports()` (best effort);
  7. `afterFile()` (task11's crash checkpoint sits exactly between the files and the record), then
     `retained.clear(subject)`.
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
  - `EraseGoogleAccount`: working "Borrando tus datos de Google. Puede tardar un momento." / failed "No pudimos
    terminar de borrar tus datos" + "Lo que falta sigue pendiente y nada se respalda mientras tanto. Inténtalo de
    nuevo.".
- No entry point is added.

## Tests

- Two accounts A and B, each with a database, a `convergedFrom` leftover and protected copies; `eraseLocal(A,
  OwnerData)` removes A's databases, leftover and copies and A's record, leaves **every** file and record of B
  byte-identical, and `last` follows rule of task2; `RetainedDataset` leaves A's orphans; `alsoGuestCopy` deletes
  the guest file; re-running after each partial state succeeds; a failing database or protected-copy delete throws
  and keeps the record; a failing `clearExports` is reported and does not stop the rest.
- Orphan attribution: an unrecorded database whose `sync_state.ownerSubject` is A is deleted by A's `OwnerData`
  erase; one owned by B, one with no `sync_state`, one unreadable and one that is another record's
  `convergedFrom` are kept; B's `OwnerData` erase never deletes A's orphan.
- `ProtectedCopyStore.deleteFor`: parses IDs containing hyphens; deletes only the named IDs; the file name regex is
  pinned by a test against `save`'s naming.
- `GoogleDataErasureTest` passes unchanged in meaning (single account); plus B untouched; exports and A's
  protected copies gone.
- The host maps every `TransitionKind` (a test iterates `TransitionKind.entries` and resolves each string).

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
