# Stage 4 / Task 40 — An update-required dataset is remembered across launches, and forgotten when Drive changes

From the final review of increment B (J1, J2). Builds on task34. No new user copy.

## Behavior

- **J1, join loop across launches.** Today inspection (`AssociationInspector`, `joinTarget`) only checks the
  sync-file format version. A newer-schema dataset is therefore offered and joined on every launch:
  `AssociationViewModel.joinFromSeeds` auto-joins a seeds-only guest, and a guest with data gets the Join sheet
  again. Each join closes the guest, shows the blocking screen and downloads everything, only to end on
  `UpdateRequired`.
  - Make the outcome stick: once a join for dataset D ended `UpdateRequired`, later inspections that still name D
    go straight to the existing `AssociationSheet.UpdateRequired`. No download, no guest close, no blocking screen.
  - It stays stuck until the app's supported schema changes (an app update) or Drive names a different dataset.
  - Choose the smallest correct mechanism and justify it in "As built". Options:
    - persist the dataset id plus the app's supported schema version, on the device or alongside the link, and
      clear it on sign-out and on a dataset change;
    - or have inspection read the target base's header (its `schemaVersion`), if that's cheap and already
      possible with the existing fetcher.
  - Must not hide a dataset that has become joinable, and must not leak across accounts.
- **J2, the in-process newer-app hold clears when Drive changes.** `DatasetConvergence.newerAppWinner` and
  `DatasetConvergenceTrigger.isFutile` keep skipping a winner for the whole process. If the listing no longer names
  that winner (erased or replaced), or its files change, the hold clears and convergence is judged afresh. Use the
  listing the cycle already has; add no extra Drive calls.

## Tests (failing first)

- J1:
  - A seeds-only guest, a join ends UpdateRequired, then a new process (a new view model and inspector over the
    same persisted state) shows the sheet with zero downloads, no `AssociationJoin` transition, and the guest
    never closed.
  - The same for a guest with data: the sheet, not the Join offer.
  - A changed app supported version, or a different dataset in Drive, gets normal inspection again.
  - Another account never sees the first account's stuck state.
- J2:
  - With the hold set for winner W, a listing without W (erased, or a marker naming W) clears it, and the next
    request converges or doesn't per the normal rules.
  - A listing where W's base changed clears it.
