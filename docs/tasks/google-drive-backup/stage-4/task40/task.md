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

## As built

- **J1 mechanism: a per-account ledger in the device DataStore, not a header read.** Inspection reading the
  target base's header would download the base (the listing carries no schema, and the fetcher has no ranged
  read), which is the cost the task removes, and it would repeat on every launch. `UpdateRequiredLedger`
  (`DeviceUpdateRequiredLedger`) stores one preference per Google subject, valued `<schema>#<dataset ID>`.
  - `DatasetAssociation.join` records it when the join ends `JoinFailure.UpdateRequired` and forgets it when a
    join succeeds. `AssociationInspector` answers `AssociationInspection.UpdateRequired` for a listed target the
    ledger holds, so the view model needs no change: it already shows the sheet and never joins.
  - It is subject-keyed, so another account never sees it, and it holds only while the app's supported schema
    (`SyncCodec.CURRENT_SCHEMA_VERSION`) equals the recorded one and Drive names the same dataset. Any other
    inspection (another dataset, an empty Drive, a newer-schema app) drops the entry. An unreadable ledger reads
    as "not stuck": the worst case is the join that ended update-required before.
  - Sign-out does not clear it (it is keyed by subject and still true when the same account signs in again).
    The Google erasure of an account should call `forget(subject)`; that file belongs to task43, so the hook is
    left to the orchestrator. Until then the entry of an erased account is a subject and a dataset ID that
    inspection drops the next time that account is listed with another or no dataset.
- **J2: the cycle reports its listing.** `ConvergenceCheck.listed(files)` (default no-op) is called by
  `ListingInspector.inspect` with the listing it already took. `DatasetConvergence` records the IDs of the
  winner's files from the listing its `revalidate` read when it holds the winner as needing a newer app, and
  `listed` clears the finding when a later listing has none of them or a different set. The trigger forwards the
  listing and, when that cleared a hold, bumps its retry counter so a convergence that was waiting on the hold
  runs at the next request. No Drive call was added.
