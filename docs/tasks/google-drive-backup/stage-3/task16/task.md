# Stage 3 / Task 16 — Compaction and cleanup with a second writer

Blocks: task21, task23, task27. Blocked by: task6, task13.

## Goal

Every stage-2 compaction and cleanup invariant keeps holding once other devices' files are in the
listing and in the local rows, including a change another device uploads between this device's
listing and its cleanup. This task audits `SyncCompactor`, `CompactionFold`, `CompactionUpload`,
`CompactionCleanup` and `CycleMaintenance` against the rules in
[tasks.md — Multi-writer rules](../tasks.md#multi-writer-rules), fixes what a second writer breaks,
and pins each invariant with a test that fails without it.

## Context

- [README — Compaction and cleanup](../../README.md#compaction-and-cleanup) (preconditions, steps,
  concurrency, "why two checks") and the boundary-matrix rows "Compaction while another device
  uploads a change", "Two devices compact at once", "Download of a file deleted by another device's
  cleanup", "A change file fails its digest".
- Stage-2 code: the plan comes from `planCompaction` over the analysis; `CompactionFold` downloads
  `plan.download` and folds from Drive's bytes; `compare` requires the fold's canonical hash to equal
  `localHash()` with an empty outbox; `CompactionUpload.stagedPlan` refuses a plan whose manifest
  names a file this database has not applied (`kinds[it] ?: return null`); `CompactionCleanup`
  deletes only `sync_cleanup` ids that are in the verified base's recorded manifest, excluding that
  base, and only after `metadata(verifiedBase)` shows the same `manifestSha256`.

## Behavior

Nothing here adds a rule to the README; it makes the existing ones true for several writers.

0. **Per-file dataset expectation (moved here from the absorbed-files task so no build has the gap).**
   `CompactionFold.envelope` decodes with `SyncExpectation(subject, file.datasetId, sha256)` and requires
   the envelope's `datasetId` to equal the file's listed one, instead of always expecting the owner's
   dataset. For files of this dataset nothing changes; a file of another dataset (an absorbed former
   file, task21) no longer fails as `WrongDataset` and pauses the compaction the moment a convergence
   (task19) makes such a file reachable. Test with a fixture of another dataset's base folded into the
   plan (the plan comes from task6's `absorbed`).

1. **Manifest** = every listed dataset file that is not quarantined or declined (this device's and
   other devices'), all of them applied (the caught-up precondition). The check `manifest ⊆ applied`
   moves **before** anything is downloaded: `SyncCompactor.compact` reads the applied set and aborts
   with `COMPACTION_ABORTED` (`UNKNOWN`) when a manifest file is missing from it, so no fold is wasted;
   the existing `stagedPlan` refusal stays as the second guard. A protection base written by another device must be applied
   through its superseder's manifest (task9 records manifest entries with the kind from the
   listing): add the test that a foreign protection base, never downloaded, is in the manifest and
   in `cleanup` without tripping `stagedPlan`.
2. **Download set** = current bases + uncovered changes, taken from the cycle's analysis after apply
   (so `uncoveredChanges` already counts other devices' changes and `knownManifests` holds foreign
   bases' manifests). A file listed by the compactor's own fresh listing that is not in the plan
   (uploaded since) is simply outside the manifest: assert it is neither downloaded, nor in
   `supersedes`, nor in `cleanup`.
3. **Hash equality** after foreign files: local rows = merge of everything applied plus published own
   edits; with an empty outbox and every listed file applied or covered, the fold of the downloaded
   set equals them. Cover: rows that lost to a foreign row, rows that won, a repair this cycle wrote
   (published before compaction because the cycle publishes first and compaction re-lists), a file
   applied earlier and since deleted by another device's cleanup whose content is in a listed foreign
   base (equal), and the same file when the listing does not show that base yet (mismatch → one
   re-list → still lagging → `CouldNotVerify` with zero deletes; documented as the accepted lag
   case).
3b. **More than eight current bases** (task6): the plan supersedes eight and downloads all; test a world of
   ten current bases folding into one base that supersedes eight, deleting none of the ten, and the next
   round finishing the job; the hash check still equals the local rows.
4. **Cleanup ⊆ verified base manifest**: `cleanup = manifest − (bases current at step 1)`; protection
   bases are the plan's `supersedes`; `CompactionCleanup` re-reads the base from Drive and compares
   `manifestSha256`. New cases: another device compacts between this device's acknowledgement and its
   cleanup (both bases are current; ours still deletes only its own set, and the other device's files
   named in it are deleted only because our base contains them); the verified base
   itself missing on Drive (404) abandons the set; a base listed with a different manifest digest
   abandons it; ids already deleted by the other device count as done (404).
5. **A change uploaded by another device between this device's listing and its cleanup** (the case the
   parent review asked for): with the fake remote paused at `AfterAcknowledge` of the compaction, a
   foreign change `F` is created; the cleanup then deletes exactly the plan's set; `F` is still on
   Drive; the next cycle applies `F`; and `F` is deleted only by a later compaction whose verified
   manifest names it. Also `F` created between the fresh listing and the fold, and between
   `AfterCreate` and `AfterAcknowledge`. The same case is a directed scenario of the simulation (task27).
6. **Two compactors**: two devices compact the same listing: two current bases, each with `supersedes`
   = the bases it saw; the next plan folds both (`supersedes` lists both) and its cleanup includes the
   older protection base. **README correction (record, do not edit the README):** the two cleanup sets
   are *not* disjoint — both manifests name the same files, so both devices delete them and the second
   gets 404 (`counts as done`); what stays true is that each delete is covered by the deleting
   device's own verified base. Test both orders of the two cleanups.
7. **Starvation**: a foreign file arriving while this cycle runs makes the plan `null` (not caught
   up); the next cycle applies it first. Test that compaction proceeds on the following cycle, and
   note in "As built" that a writer uploading every cycle can postpone compaction (accepted; the
   uncovered-change count then grows and the foreground applies).
8. `CompactionFold` and `CycleMaintenance` KDoc state the multi-writer definitions (dataset file,
   foreign file, manifest, fold) in the same words as tasks.md.
9. Telemetry: no new event; the existing `COMPACTION_ABORTED`/`HASH_MISMATCH` counts stay counts only
   (assert no Drive id, no row content in the tags for the new cases).

Tests: androidHostTest with a real file-backed DB, the production `SyncCycle` over a fake remote and
the `ForeignWriter` fixture of task11; a `SyncCheckpoints` that suspends at a chosen point and runs a
callback (the same hook the simulation uses) for the interleavings above; every test asserts the fake
remote's audit log (each delete's id is in the manifest of a base created and verified earlier).

## Checks

Full host suite, detekt, ktfmtCheck, the simulation (`-Ptallybook.simSeeds=20`),
`:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. No device-visible change on one device.

## As built

- **Item 0.** `CompactionFold.envelope` decodes with `SyncExpectation(subject, file.datasetId, sha256)`, so an
  absorbed former-dataset file is checked against its own dataset's header. Test: an absorbed base of a
  lower dataset (applied here, rows in the database) folds, is in the manifest and the cleanup, and is
  deleted after the new base is verified; it failed as `WrongDataset` / `CouldNotVerify` before.
- **Item 1.** `SyncCompactor.compact` reads the applied set right after the preconditions and refuses a plan
  whose manifest names an unapplied file with `COMPACTION_ABORTED` (`UNKNOWN`), before any list or download
  (the retry plan after a re-list is checked too); `stagedPlan` stays as the second guard. It also refuses
  a manifest that names a file the compactor's fresh listing does not show (`DOWNLOAD_MISSING`), which the
  fold alone never noticed for files that are in the manifest but not downloaded (covered changes,
  protection bases).
- **Carry-over from task6 (unapplied protection base omitted from its superseder's manifest).** Chosen
  option: such a base is *applied*, not marked applied and not left to a refused plan. `ListingFiles`
  counts a `supersedes` entry as protection only when the superseding current base's recorded manifest
  names it (a base not applied yet has no manifest, so its claim stands until it is applied and the
  analysis is read again, which the apply loop does on the same listing). A base the manifest omits is
  neither current nor protection: it enters `toApply` like any base nobody covers, and once applied the
  plan names it and its content is in the local rows the fold must equal. Marking it applied on the
  strength of `supersedes` alone would let a new manifest claim content this database never held; a plain
  refusal would postpone every compaction forever. This narrows M1's "never a protection base" to "never
  a protection base its superseder's manifest names". An honest compactor always names every base it
  supersedes, so this only changes behavior for a malformed base; if that base's content is not in its
  superseder, the fold differs from the local rows and the device pauses with `CouldNotVerify`, deleting
  nothing.
- **Items 2–7** are pinned in `SyncMultiWriterCompactionTest` (production `SyncCycle` over `AuditedRemote`,
  real file-backed database, `ForeignWriter`); every test checks the delete audit. A file listed after the
  plan, a change created at the fresh listing, before the fold, after create, after acknowledge and after
  the first cleanup delete survives and is deleted only by a later compaction whose verified manifest names
  it; a foreign base compacting between our acknowledgement and cleanup, with the other device's deletes
  already done (our delete answers 404) or not yet; the verified base removed or re-listed with another
  manifest digest abandons the set; two current bases fold, with `supersedes` listing both and the shared
  protection base in the next cleanup; ten current bases fold into one that supersedes eight, deletes none
  and a second round finishes; a file another device's cleanup removed folds through the foreign base that
  holds it, and with that base not listed yet the cycle pauses with zero deletes; rows that lost to and
  won against a foreign row; a foreign protection base that was never downloaded is in the manifest and the
  cleanup. The same-cycle repair case already had `SyncCycleApplyTest` ("a repair is published by the same
  cycle and the compaction after it holds it").
- **README correction recorded (not edited):** "disjoint cleanup sets" should read "each delete is covered
  by the deleting device's own verified base" (tasks.md decision 2). Two compactors' sets overlap and the
  second delete answers 404.
- **Starvation (item 7).** A foreign file listed while the cycle runs makes the plan `null`; the next cycle
  applies it and compacts. A device that uploads on every cycle can therefore postpone another device's
  compaction; accepted, the uncovered-change count grows meanwhile and the foreground keeps applying.
- When the verified base was removed by another device's cleanup and a listed base names it, task21 drops the
  set quietly (`UpToDate`, no event). Any other abandon ends the cycle with `Failed("cleanup_unverified")` and
  one `COMPACTION_ABORTED` event, as in stage 2; the set is cleared, so the next cycle is normal.
- Test infrastructure: `AuditedRemote.onList` (runs when a listing starts) and `CycleHarness.compactor`.
