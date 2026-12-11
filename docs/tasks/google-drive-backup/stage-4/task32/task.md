# Stage 4 / Task 32 — Claim simplification: `None | Moved`, migration, facts removal, D3 without refusals

Blocks: task23, task25, task33. Blocked by: —. Redesign: [erasure-redesign.md](../erasure-redesign.md) sections 6 and 7.

## Goal

The guest claim is only ever `None` or `Moved`; everything that existed to handle a diverged guest and to describe it in a confirmation is removed; D3's local erase always deletes a `Moved` guest copy and never refuses; and data from earlier builds is
migrated safely (keep the guest, release the claim). No guest data is ever deleted by the migration. The sign-out lock itself is task33.

## Context

- Merged claim code: `GuestClaim` (`None | Moved | Diverged`) on `RetainedRecord`, `RetainedDocument` (`StoredClaim`), `RetainedDatasetRepository` (`markGuestDiverged`, `clearGuestPendingErase`, `claimed`), `GuestErase.kt` (`GuestEraser.eraseIfBackedUp`, `KeptDivergedGuestException`,
  `GuestCopyState`, `guestCopyState`, `hasPendingErase`), `RetainedFacts.kt` (`RetainedFactsReader`, `RetainedFacts`), `StartupSelection.kt` (`mergeAllowed`), `DatasetTransitions.kt` (`mergeOffered`, `refreshMergeOffer`, `forgetStaleSignOut`), `DatasetRecovery.kt`,
  `AssociationInspector` (the claim flag), `GoogleDataErasure.kt` (`LocalEraseRefusal`, `LocalEraseResult.Refused`, `GuestCopyState` use), `GoogleAccountErasure.kt` (`ErasePreflight.Ready(owner, facts)`), `feature/sync` (`BackupsMissingGateway`, `BackupsMissingViewModel`, `BackupsMissingUiState`,
  `BackupsMissingSheet`, `BackupsMissingPreviews`), `sync_strings.xml` in four locales (`sync_backups_missing_erase_refused`, `_unchecked`), the merged `feature/erasure` files that read `RetainedFacts`.
- Tasks 5, 7 and 8 of this stage built the Diverged state, the guest-copy facts and the D3 refusal; this task removes them (redesign section 6 lists the impact).

## Behavior

- `GuestClaim = None | Moved`. The stored enum keeps parsing the old `diverged` value but **reads it as `None`**; no write ever produces it. `markGuestDiverged`, `KeptDivergedGuestException` and the Diverged merge entry / offer recompute are deleted.
- `mergeAllowed(claim, own)` is `claim == null`. `AssociationInspector`'s "guest claimed by another account" rule keeps working with the single `Moved` state. `DatasetTransitions.refreshMergeOffer` keeps one trigger: the claim being released.
- `GuestEraser.eraseIfBackedUp`: when the claiming record's first base is verified and nothing is left to upload, delete the guest copy and release the claim, as today; **defensive check kept**: if the guest holds more than the dataset (it can only happen through the fallbacks of
  the lock), keep the guest and release the claim, deleting nothing. `guestCopyState`, `GuestCopyState`, `RetainedFactsReader` and `RetainedFacts` are deleted. `GuestEraser.hasPendingErase` stays (a `Moved` claim exists and the record is not marked).
- **D3** (`GoogleDataErasure.erase()`): always `eraseLocal(..., alsoGuestCopy = record.guestClaim == Moved)`; the guest copy is deleted even if unreadable (the decision reads the persisted claim, not the dataset). `LocalEraseRefusal`, `LocalEraseResult.Refused` and the refusal paths are removed:
  `erase()` returns `Deferred<Unit?>`; `BackupsMissingGateway.erase`, its view model, state, sheet and previews adapt (the D3 sheet's second confirmation stays); the two strings `sync_backups_missing_erase_refused` and `_unchecked` are deleted from all four locales.
- `ErasePreflight.Ready(owner)` (no facts) and the **compile patch** of the merged erasure UI: `ErasureUiState.toStep`, `ErasureViewModel.eraseIfUnchanged` and `ErasureCopy` build their explain state from `Ready(owner)` with neutral values so the app compiles until task26 replaces them. `GoogleAccountErasure.kt` is edited only for this
  (task24 changes its checkpoint constants, task25 reworks it).
- **Migration** (startup recovery, once per start, idempotent, never throws): (1) a record whose stored claim was `Diverged` is now `None` by the read; (2) any claim held by a record that is **not** the linked account's (signed out, or another account's, allowed by earlier builds) is released
  (`retained.releaseClaim(subject)`, one edit); the guest file is never touched. A claim held by the linked account's record stays (the lock keeps it safe).
- Stage-3 claim tests are rewritten for the two-state model (grep `Diverged`, `markGuestDiverged`, `GuestCopyState`, `RetainedFacts`, `GuestCopyDiverged`).

## Tests (failing first)

- Repository: a stored `diverged` claim reads as `None` and is never written back as `diverged`; `releaseClaim` is one atomic edit and leaves every other field and record unchanged; a read failure is a failure.
- `GuestEraser`: first base verified → guest deleted, claim released; guest holding more than the dataset → guest kept, claim released, nothing deleted; no `Diverged` anywhere (a source assertion); `hasPendingErase` for a `Moved` and a released record.
- `mergeAllowed`: `null` claim offers; any claim does not; the offer appears after the release (`refreshMergeOffer`).
- **D3**: `Moved` claim → the guest copy is deleted with the account's data even when the guest file is unreadable (corrupt fixture); `None` → untouched; never refused; B's record, files and the guest of another claim untouched; the D3 sheet shows no refusal copy and the two strings do not exist in any locale.
- **Migration**: a store with a `Diverged` claim; a store with a `Moved` claim on a record that is not linked; a store with `Moved` on the linked record (unchanged); each with a guest holding data → guest bytes identical afterwards, claims as specified; running twice changes nothing; a store that cannot be read changes nothing.
- The merged erasure UI tests that mentioned guest facts still pass with the neutral facts; `RetainedFactsReader` tests are deleted with the class.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. Device (with the stage exit): D3 on the tablet erases without a refusal.
