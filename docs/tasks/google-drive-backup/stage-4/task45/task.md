# Stage 4 / Task 45 — A refused erase always says why, unless another erase is really finishing

From the review of wave J (M1, M2, M3). No new copy.

## Behavior

- **M1.** `GoogleAccountErasure.lockAndClose` refuses a new plan with the silent `ErasureRefusal.ErasedElsewhere`
  whenever `gate.tryHold` returns null. If the hold belonged to an `ErasedElsewhereReaction` whose
  `markErasedElsewhere` then fails or is NotApplicable, the reaction releases its holds. The person's confirmed
  erase was dropped with no message and nothing erased, which breaks "errors show a snackbar".
  - Fix: return the silent `ErasedElsewhere` only when the record (re-read at that point) carries the
    erasedElsewhere intent. Otherwise refuse with the existing `CouldNotStart` path, which shows "No pudimos
    empezar el borrado. No se borró nada y tus respaldos siguen funcionando." Dialog 2's Erase becomes enabled
    again, as for any refusal.
  - Keep the existing silent paths for a record that does carry the intent (preflight and `eraseRecord`).
- **M2 (only if small).** `UpdateRequiredLedger` and `NewerAppHold` record the target's files from the first
  listing (`DatasetJoin.requireTarget`, convergence `revalidate`), not from the listing whose apply actually
  failed (`PrivateDriveApply.applyListing` re-lists). If carrying the failing listing's file IDs out through
  `PrivateApplyFailure.UpdateRequired` (and the join/convergence failure) is a small change, do it. Otherwise
  record it as a known limit in task40's "As built". It is unreachable today, since no path deletes a change file
  without compacting.
- **M3 (record only).** A Retry tap can wait with no visible progress while the resumer's collector holds its
  serial lock inside `resumeSilently()`. It is UX only, not a deadlock. Record it in task43's "As built".

## Tests (failing first)

- M1: a reaction holds the account, then the person confirms an erase (new plan, `tryHold` null), then the reaction
  fails to mark and releases. The erase result maps to `CouldNotStart` and a message is emitted (view-model level:
  the effect is `Refused(CouldNotStart)` and the step returns to `ConfirmFinal`). Nothing is erased and no plan is
  persisted. It must fail on the current code (silent close).
- M1 pin: when the record carries the intent, it is still silent.
- M2 (if done): the recorded files are those of the listing that failed.

## As built

- **M1.** `GoogleAccountErasure.lockAndClose` no longer returns the silent `ErasedElsewhere` for every held
  account: when `gate.tryHold` is null it re-reads the record and stays silent only if it carries the
  erasedElsewhere intent. Otherwise the erase refuses with `ErasureRefusal.LocalStorage` (documented as also
  meaning "a hold without the intent kept the erase from starting"), which already maps to
  `ErasureMessage.CouldNotStart`: nothing was written. No new refusal and no new copy.
  - Deviation from the spec text: the view model closes the flow on every refusal (`Idle` plus the snackbar), so
    the step does not return to `ConfirmFinal`; the person reopens the question to erase again. The spec's "as
    for any refusal" is read as that existing path.
  - The existing test that held the account without the intent now expects the refusal and its message; it
    failed with the silent refusal before the fix. The two tests where the record carries the intent still pass
    unchanged, which pins the silent paths.
- **M2 (done, small).** `PrivateApplyFailure.UpdateRequired` carries the dataset's files in the listing whose
  apply stopped (`PrivateDriveApply.applyListing`), and the join and the convergence record those instead of the
  first listing's. `requireTarget` no longer returns files and `Convergence` no longer has `winnerFiles`.
  `UpdateRequiredFailingListingTest` fails without the change.
- **M3.** Recorded in task43's As built.

