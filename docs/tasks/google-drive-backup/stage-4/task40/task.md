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
  (`DeviceUpdateRequiredLedger`) stores one JSON preference per Google subject: the app's supported schema, a
  build identifier, the dataset ID, and the target's file IDs and which of them are bases, taken from the
  listing the refused join was made from.
  - `DatasetJoin` carries those files in `JoinFailure.UpdateRequired`, taken from the listing whose apply
    found the files unreadable (`PrivateApplyFailure.UpdateRequired.files`, not the first listing
    `requireTarget` read). `DatasetAssociation.join` records the entry when the join ends update-required,
    unless the effective link is no longer that account's, and forgets it when a join succeeds. `move`,
    `createFromSeeds` and an inspection that finds Drive empty forget it too. `AssociationInspector` answers
    `AssociationInspection.UpdateRequired` for a listed target the ledger holds, so the view model needs no
    change: it already shows the sheet and never joins.
  - The entry is only a hint and never blocks a dataset this app can read. It holds only while the schema and
    the build are the recorded ones, the dataset ID is the same, every recorded file is still listed and no
    other base has appeared. A replaced base or a new one (a compaction) or an erased dataset ends it; a change
    file that merely appears next to the recorded ones (every edit of the newer device adds one) does not, or
    each edit would cost a join. Schema alone is not enough: an unknown enum value in a row fails at the same
    schema, and an app update that learns it or a compaction that rewrites the row would otherwise stay hidden
    forever. A malformed or unreadable value, or a build that cannot be read, never matches and records nothing.
  - The build identifier is `AppInfo.buildId()`: on Android the version name, `longVersionCode` and the
    package's `lastUpdateTime`, so any install over the app invalidates the entry even when the version never
    moves; on iOS `CFBundleShortVersionString` and `CFBundleVersion`.
  - The person can always bypass it: `AssociationViewModel.onOpenOffer` (the user opening the offer) inspects
    with `ignoreStuck`, which offers the dataset and attempts a real join.
  - It is subject-keyed, so another account never sees it. It is dropped on a successful join, by
    `DatasetTransitions.signOut` before the client sign-out, and by a sweep, `forgetExcept(linkedSubject)`, run
    from `DatasetTransitions.start()` and on every link change: every entry whose subject is not the linked
    Google account goes (a guest or undecided link keeps none). The sweep is what makes the forget survive a
    kill after the link cleared, a failed write, and every other way a link ends (the guest erase, the sign-out
    an erasure owes, a silent erase). Stuck accounts have no retained record, so an erase hook would almost
    never fire and none is planned.
  - Known minor limit: a bad file that appears after the recorded listing (the newer device wrote one the
    join never saw) is not in the recorded set, so the entry stands until the next compaction replaces the
    base.
- **J2: the cycle reports its listing.** `ConvergenceCheck.listed(files)` (default no-op) is called by
  `ListingInspector.inspect` with the listing it already took (a cycle that only checks for erase markers does
  not report; the next full cycle does). `NewerAppHold` keeps the winner together with its files in the listing
  whose apply failed (`PrivateApplyFailure.UpdateRequired.files`), in one state, and `listed` clears it when a later listing lacks one of
  them or shows another base (compaction, erase or replacement). A change file next to them keeps it: clearing
  on any change would run the blocking convergence again once per round of edits. The trigger forwards the
  listing and, when that cleared a hold, bumps its retry counter so a convergence that was waiting on the hold
  runs at the next request. No Drive call was added.
