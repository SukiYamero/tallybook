# Stage 3 / Task 21 — Former-dataset files: absorbed into the compaction manifest and deleted by it

Blocks: task27. Blocked by: task16, task19.

## Goal

The loser of a convergence deletes its former dataset's Drive files without a second deletion
authority: they join the winner dataset's next compaction manifest, are downloaded and folded like
every other file, and are deleted by the same cleanup, only after that base is verified.

## Context

- [README — Sync cycle, P2](../../README.md#sync-cycle): "its former dataset's files are deleted only
  after its rows are verified in the winner's next base". README gap (recorded in
  [tasks.md](../tasks.md#decisions-recorded-here)): the README's manifest is "every listed file of the
  dataset"; this task extends it with **absorbed** files (task6: listed files of another dataset whose
  ID is in this database's applied set, recorded by task19) so the one rule "a file is deleted only if it
  is in the manifest of a base this device uploaded and verified" still covers every Drive delete.
- Task6 already computes `absorbed`, `compactionDue` and the extended `CompactionPlan`; task16 made the
  fold (per-file dataset expectation), upload and cleanup correct for foreign and former-dataset files.

## Behavior

- `CompactionFold` already decodes each file against its own dataset (task16 moved that rule earlier so no
  build with convergence has the gap); absorbed bases and changes fold with `SyncMerge.merge` exactly like
  the rest (a former base is a complete copy of the former dataset; changes are its edits). This task
  proves the whole path end to end.
- Hash check unchanged: the fold of (current bases + uncovered changes + absorbed files) must equal
  `localHash()` with an empty outbox. It holds because every absorbed file's rows are in the local
  database (task19 merged the whole former database) and in the change the first cycle published or in
  the files already applied. A mismatch pauses `CouldNotVerify` with zero deletes (the absorbed files
  are not touched), like any other.
- `CompactionUpload.stagedPlan`: absorbed ids are in the manifest with the kinds the applied set holds
  (task19 recorded them); `cleanup` = manifest − current bases, so absorbed ids are in it and in no
  `supersedes`. `acknowledgeStaged` is unchanged: it records the manifest as applied and installs the
  cleanup set; `CompactionCleanup` deletes them under the same re-check (`verifiedBase` exists on Drive
  with the recorded `manifestSha256`).
- Telemetry counts include absorbed files in `CompactionStart(files)`; no Drive id or dataset id in any
  tag.
- A listed absorbed file that is gone at download time ends the compaction quietly
  (`DOWNLOAD_MISSING`, retried next cycle with a fresh listing, which no longer lists it).
- The debug inspector (task17) already marks the role `absorbed`; assert it.
- **The winner can absorb too, safely.** When the winner applies the loser's base, that base's manifest
  names the loser's former-dataset files, which therefore enter the winner's applied set (`covered`, kind
  from the listing) and are listed as another dataset's files the winner has applied: absorbed on the
  winner side as well, and no `ConvergeTo` fires (they are applied, and higher). A winner compaction then
  folds and deletes them like any absorbed file. This is safe because the fold *downloads* them and the
  hash check must still equal the local rows (their content is contained in the loser's base the winner
  applied); test it, including that the winner's cleanup and the loser's cleanup overlapping is 404 =
  done.
- Not done on purpose: other devices still on `X` keep their own `X` files; this device deletes only
  files its database applied. Files of `X` written by a device this database never saw are left for
  that device (accepted; a converged account may keep a few small orphan files — backlog candidate
  recorded in "As built").

Tests (androidHostTest, the P2 fixture of task19 plus the compactor fixtures): the full sequence — two
datasets, the loser converges, publishes, the next cycle compacts, the base is verified and `X`'s base
and changes (and the protection bases of `W` as usual) are deleted, `W`'s rows are the union; every
delete in the audit log is in the manifest of a base created and verified earlier by the deleting
device (including the `X` files); a base that fails the hash check leaves every `X` file on Drive; an
`X` file that is gone aborts without deleting anything else; kill at each checkpoint of that
compaction and restart → cleanup resumes, `X`'s files end deleted, nothing deleted early; a winner
device that has not applied the loser's base never lists `X` files as absorbed and deletes none, while one
that has applied it deletes them only through a verified fold (the paragraph above); an applied file of another dataset that is
**not** from a convergence (hand-inserted id) is only deleted if folded and in the verified base, never
without; two converging devices from the same `X` (both absorbed overlapping files) both delete and the
second gets 404.

- **Our verified base removed by another device's cleanup is normal, not a failure** (parent review of
  task16). Today an abandoned cleanup set ends the cycle `Failed("cleanup_unverified")` with one
  `COMPACTION_ABORTED` event, which Profile shows as an error. When the abandon happens **because our verified
  base is gone from Drive** and a listed current base supersedes it (its `supersedes` names it, or its known
  manifest names it), the cycle instead drops our cleanup set (leaving files on Drive is always safe), records
  a breadcrumb (enum only, e.g. `CleanupSuperseded`, no IDs), raises no `COMPACTION_ABORTED`, and ends
  `UpToDate`; Profile shows no error. Every other abandon reason (the base missing with no listed superseder,
  a manifest digest mismatch, a fresh-listing failure, …) keeps today's `Failed("cleanup_unverified")` and
  event. Tests (failing-first against the current code): both branches — superseded → `UpToDate`, cleanup set
  cleared, zero deletes, no event; missing without a superseder → `Failed` and the event as today; and a
  superseder listed only through its known manifest also counts. This touches `SyncCompactor` /
  `CompactionCleanup` / `CycleMaintenance` (task16's files, merged); no other task of this wave edits them.

## Checks

Full host suite, detekt, ktfmtCheck, the simulation (`-Ptallybook.simSeeds=20`),
`:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. No device-visible change on one device.

## As built

- **The path already held.** Task6's `absorbed`, task16's per-file dataset expectation and task19's recorded
  applied set were enough: no production change was needed for the absorbed files themselves. The work is
  the end-to-end proof in `SyncFormerDatasetCleanupTest` (a real convergence through the dataset test bed,
  then the production cycle over the winner database it leaves, with the fake Drive's delete audit):
  the first compaction deletes `X`'s base and changes and the winner's own changes, keeps the winner's
  protection base, and every delete is in the deleting device's verified manifest; a base that fails the
  hash check leaves every `X` file; an `X` file gone at download time ends the compaction quietly and the next
  cycle goes on without it; a kill at each checkpoint (both uploads, the acknowledgements, the first and the
  last cleanup delete) resumes and ends with only the winner's protection base and the new one; a device that
  has not applied `X`'s files never lists or deletes them; a winner that applies the converger's base lists
  `X`'s files as absorbed, downloads and folds them, verifies and deletes them, and the converger's resumed
  cleanup then answers 404 for each (done); two converging devices from the same `X` both delete with the
  second getting 404; an applied file of another dataset that no convergence recorded is deleted only when its
  rows are held (a hand-inserted one whose rows are not held ends `CouldNotVerify` with zero deletes).
- **Superseded verified base (parent review of task16).** `CompactionCleanup` now takes the `ListingInspector`.
  When `metadata(verifiedBase)` answers 404 it lists once more and, if a listed base of the dataset that is
  not quarantined or declined names the verified base (its `supersedes`, or the manifest this database
  recorded when it applied that base), it drops the cleanup set, records the breadcrumb
  `SyncBreadcrumb.CleanupSuperseded` (`sync:cleanup.superseded`, no IDs), raises no `COMPACTION_ABORTED` and
  the cycle ends `UpToDate`. Every other abandon (the base listed with another digest, missing with no base
  naming it, a listing that cannot be read or analysed) keeps `Failed("cleanup_unverified")` and the event.
  The superseder does not have to be a *current* base: a base a newer base already superseded still proves
  the verified base was replaced, and the wider rule avoids an error for two quick compactions by another
  device. This replaces the last bullet of task16's "As built".
- Test infrastructure: `CycleHarness` takes the dataset it runs for (default the usual one) and exposes
  `auditDelete`, so two devices on one fake Drive each audit their own deletes; `SyncLocalStoreFixture` can
  open a database that already holds the schema.
- Backlog candidate (as in the spec): files of `X` written by a device this database never saw stay on Drive.

