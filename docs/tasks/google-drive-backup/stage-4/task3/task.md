# Stage 4 / Task 3 — Shared local erase: kinds, copy, exports eraser, protected copies, `RetainedDatasetEraser`

Blocks: task6, task7, task8, task11, task16. Blocked by: task1 (it rewrites `GoogleDataErasure`, whose `open`/`ensureOpen` calls task1 updates in wave A), stage 3.

## Goal

The pieces every erasure and replacement shares exist once: the transition kinds with their progress and
failure copy, an eraser for the files an account's data leaves on the phone besides the retained
database, and one function that removes it. The D3 erase keeps working and is rebuilt on top of them.

## Context

- Stage 2 task25 (`GoogleDataErasure`) holds today's only local erase; task21/22 own `TransitionKind` and
  the host; `AssociationStorage.delete` (sidecars first).
- What the account's data leaves on the phone, as of stage 3:
  1. the retained dataset `tallybook-<id>.db` (+ sidecars) in `noBackupFilesDir`;
  2. a former dataset left by a convergence (`record.convergedFrom`, deleted by recovery after the
     convergence but present until then and after a crash);
  3. **protected copies** `noBackupFilesDir/protected-copies/<datasetId>-<ts>.tallybook.gz` written by the
     whole-copy choice (stage-3 task18, `ProtectedCopyStore`): a full encoded copy of this phone's rows,
     deleted by nothing today;
  4. kept orphan databases (a `ready` Google file no record names, reported on every start by recovery);
  5. the newest CSV export: Android `cacheDir/exports/`, iOS `NSTemporaryDirectory()/tallybook-<date>.csv`
     (not tagged by dataset; a copy of whichever dataset was open).
  A file the user already shared from the CSV sheet is outside the app; the confirmations (tasks 14, 17)
  say so.

## Behavior

- `core/data/export/LocalArtifacts.kt` (commonMain interface) `suspend fun clearExports(): DataOutcome<Unit>`:
  Android deletes every file under `cacheDir/exports` (a missing directory is success); iOS deletes
  `tallybook-*.csv` in `NSTemporaryDirectory()`. Bound in `ExportModule.android.kt` / `.ios.kt`; operation
  key `EXPORT_CLEAR` (registry line). A failure is reported through `DataFailureReporter` and returned; the
  eraser treats it as best effort (an undeletable cache copy never blocks an erase).
- `ProtectedCopyStore` (stage-3 task18, `core/data/sync/choice`) already defines `save`, `list` and
  `deleteAll`; this task adds **no** interface method: "has a protected copy" is `list().isNotEmpty()` and the
  eraser calls `deleteAll()`. Stage 4 runs after stage 3, so this is unconditional. (The iOS actual keeps its
  failure for `save` and answers empty / success.)
- `ClearAuthority` is **not** introduced here: this task calls `retained.clear()` as today, and task7 adds
  the authority parameter together with the marker rule, updating every call site (this task's eraser and D3 erase included).
- `internal class RetainedDatasetEraser(datasets, retained, storage, artifacts, protectedCopies)` in
  `core/data/dataset`, a plain suspend function (it never starts a transition; callers hold one):
  `eraseLocal(record, scope: LocalEraseScope, alsoGuestCopy: Boolean = false, afterFile: suspend () -> Unit = {})`:
  1. close the session when the record's dataset is the open one (completes at the next foreground when the
     Activity is stopped, so only user actions call it);
  2. delete databases (sidecars first, **strict**: a failure throws so the caller's transition fails or the
     erasure stays pending): `LocalEraseScope.RetainedDataset` = `record.dataset` and `record.convergedFrom`;
     `LocalEraseScope.AllGoogleData` = every ID from `storage.googleDatasetIds()` (covers the retained one,
     convergence leftovers and kept orphans);
  3. `ProtectedCopyStore.deleteAll()` (strict, same reason; both scopes: the copies are this account's data);
  4. `storage.delete(Dataset.Guest)` only when `alsoGuestCopy`;
  5. `artifacts.clearExports()` (best effort);
  6. `afterFile()` (task11 puts its crash checkpoint exactly between the files and the record), then
     `retained.clear()`.
  The file goes before the record (a kill in between leaves a record whose file is missing, which selection
  reports and never replaces with a new dataset; task7 makes the Google-erase resume tolerate it).
  Idempotent: every step tolerates having already happened.
- `GoogleDataErasure.erase()` (D3, "Borrar de este teléfono") keeps its API and behavior, now
  `runTransition(EraseGoogleData) { eraser.eraseLocal(record, RetainedDataset); ensureOpen(Guest, Linked) }`, so it also clears the exports, protected copies and `convergedFrom`. New
  `GoogleDataErasure.discard()`: the same transition with `alsoGuestCopy = record.guestPendingErase`, used by
  the explicit destructive exit (tasks 15, 16, 17); task7 gives it the authority that lets it remove a record
  carrying the marker, and the guest-copy rule for the D3 erase.
- `TransitionKind` gains `EraseGuest`, `ReplaceRetainedAccount` and `EraseGoogleAccount`.
  `DatasetTransitionHost` maps their working and failure titles and bodies (typed `when` mapping); strings in
  a new `composeResources/values{,-en,-es-rAR,-pt-rBR}/erasure_strings.xml`, es as base, others per
  [wording](../../../../wording.md). Proposed es:
  - `EraseGuest`: working "Borrando los datos de este teléfono." / failed "No pudimos borrar los datos de
    este teléfono" + "Inténtalo de nuevo.";
  - `ReplaceRetainedAccount`: working "Quitando de este teléfono los datos de la otra cuenta." / failed "No
    pudimos quitar los datos de la otra cuenta" + "Siguen guardados; inténtalo de nuevo.";
  - `EraseGoogleAccount`: working "Borrando tus datos de Google. Puede tardar un momento." / failed "No
    pudimos terminar de borrar tus datos" + "Lo que falta sigue pendiente y nada se respalda mientras tanto.
    Inténtalo de nuevo.".
- No entry point is added.

## Tests

- `eraseLocal` `RetainedDataset`: file, sidecars, `convergedFrom` file and protected copies gone, record
  cleared, exports cleared, guest untouched, kept orphans untouched; `AllGoogleData`: the orphan and a
  convergence leftover are gone too; with `alsoGuestCopy` the guest file is gone; re-running after each
  partial state (file deleted and record kept, record cleared and file kept) succeeds; a failing
  `clearExports` is reported and does not stop the rest; a failing database or protected-copy delete throws
  and leaves the record.
- `GoogleDataErasureTest` passes unchanged; plus exports, protected copies and `convergedFrom` gone;
  `discard()` removes the record and, with the flag, the guest copy.
- `AndroidLocalArtifactsTest` (temp cache dir); the eraser against the real Android `ProtectedCopyStore` over a temp dir (`list` empty afterwards).
- The host maps every `TransitionKind` (a test iterates `TransitionKind.entries` and resolves each string).

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
