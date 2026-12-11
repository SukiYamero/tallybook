# Stage 3 / Task 6 — Listing analysis for several writers (pure)

Blocks: task11, task12, task13, task16, task18. Blocked by: task1.

## Goal

Replace stage 2's `NotYetMergeable` stop and its one-dataset assumption with the decisions a second
writer needs, still as a pure, table-tested function: what to apply, what is absorbed from a former
dataset, when this dataset must converge into another, what a joining device may adopt, and how a
declined file is kept out of every computation.

## Context

- [Stage-2 task13](../../stage-2/task13/task.md) and `core/model/sync/ListingAnalysis.kt`,
  `ListingRules.kt`, `ListingFiles.kt`. In the code, "own files" means files of this dataset, whatever
  their node; this task keeps that meaning and calls the other devices' files of the same dataset
  foreign (see [tasks.md — Multi-writer rules](../tasks.md#multi-writer-rules)).
- Decision P2 ([README — Sync cycle](../../README.md#sync-cycle)): of two datasets the lower
  `DatasetId` wins.

## Behavior

- `DatasetId` becomes `Comparable<DatasetId>` (by `value`, code-unit order: IDs are `[a-z0-9-]`).
- `ListingInput.quarantined` becomes `Map<String, QuarantineReason>` (callers: `ListingInspector.input`,
  tests, the debug `inspectListing`, adapted minimally here).
- **Step 0 — declined files leave the input first.** Before any rule, every file whose ID is quarantined
  as `Declined` is removed from `files` — a `Recognized` base or change **and** a `SyncFile.Unreadable` /
  `Unrecognized` entry listed by ID. Everything below (current, protection, covered, uncovered, the
  unreadable-base rule) is computed from what remains. Why: a declined unreadable base `U` whose
  properties say it supersedes `b1` would otherwise make `b1` a protection base that is never applied,
  and "Use Drive's copy" (task18) would lose `b1`'s data; with `U` removed first, `b1` stays current.
  A quarantined **`FutureStamp` file is pending, not unreadable**: a `Recognized` base or change whose
  quarantine reason is `FutureStamp` is also taken out of the structural computation (so a poisoned base's
  `supersedes` list cannot turn a good base into a protection base that nobody applies), but it is still
  listed: it counts for `hasBase`/`ConfirmBasesMissing`, it blocks compaction (it is named in
  `unreadableChanges`, base or change), and it never enters a manifest or a cleanup set. It is released by
  the listing step once Google's time passes its stamp (task1, task13). Quarantined files of any other
  reason stay in the input (they raise Choice or block compaction as below).
- Rules, in precedence order; the first that applies decides:
  1. `UpdateRequired` — unchanged (any dataset).
  2. `ConvergeTo(winner: DatasetId)` — a `Recognized` file of another dataset that this database has
     not applied exists and the lowest such ID is below this dataset's. Files of a higher dataset are
     ignored entirely (that device converges into this one). Applied files of other datasets are
     absorbed (below), not "other".
  3. `ChoiceRequired(reason)` — `UnreadableBase`: an `Unreadable` base (or of unknown kind) listed, or
     a quarantined base of this dataset whose reason is neither `WrongOwner` nor `FutureStamp` (a
     `FutureStamp` base is pending, see step 0, and never raises a Choice); `OtherOwner`: a quarantined base
     of this dataset with reason `WrongOwner`. `ChoiceReason` is now `UnreadableBase | OtherOwner`
     (`OtherDataset` and `NotYetMergeable` are removed).
  4. `ConfirmBasesMissing` — unchanged: no base of this dataset listed (the staged file counts) and
     `lastKnownBases` not empty.
  5. `NeedsFirstBase(manifest, toApply)` — no base of this dataset listed and `lastKnownBases` empty.
     `toApply` as in rule 6 (so a device applies the dataset's changes first). **`manifest` = listed
     dataset files, not quarantined, that are in `applied` — nothing else.** It never contains a
     `toApply` file: a first base must not claim a file this database has not applied (the cycle may skip
     the apply, e.g. with no server time, and task13 also refuses to publish while `toApply` is not empty).
  6. `Ready` — as today plus: `toApply` = unapplied, non-quarantined dataset files **except protection
     bases** (a base superseded by a current one: the current base contains it), current bases first
     then changes, each group by `fileId` (deterministic); `absorbed: List<SyncFile.Recognized>` =
     listed, non-quarantined files of other datasets whose ID is in `applied` (a former dataset's files
     this database holds the rows of, task15/task19); `uncoveredChanges`, `unreadableChanges` (quarantined
     changes; declined ones were removed in step 0), `datasetFiles` as today.
- `compactionDue(ready, baseBytes, thresholds)` is also true when `ready.absorbed` is not empty **and when
  more than eight current bases are listed**, whatever the change count and bytes (the leftovers of a round
  that could supersede only eight would otherwise sit below the thresholds and never be folded).
- `planCompaction`: preconditions unchanged except the base cap (caught up = no `toApply`, no
  `unreadableChanges`, at least one current base). `manifest = datasetFiles + absorbed ids`,
  `download = all current bases + uncovered changes + absorbed ids`, `cleanup = manifest − all current
  bases`. **More than eight current bases no longer return `null` forever**: `supersedes` lists the first
  eight by `fileId` (a base file carries at most `sup0`…`sup7`); the others stay current, are folded
  (the fold must equal the local rows, which contain them), are not deleted, and are superseded by a
  later round. Each round therefore removes at least seven.
- `joinTarget(files, maxFormatVersion): JoinTarget` for a device that has no dataset yet:
  `Empty` (no file), `UpdateRequired` (rule 1), `Unreadable` (an unreadable base, or only unreadable
  files), `Dataset(id)` = the lowest dataset ID among recognized files.
- Compatibility shim so the app keeps working until task13 and task19 land: `ListingInspector.inspect`
  maps a `Ready` or `NeedsFirstBase` with a non-empty `toApply` to the stage-2 pause
  (`SyncPause.ChoiceRequired`, detail `NotYetMergeable`) and `ConvergeTo` to the same pause with
  detail `OtherDataset`; the debug `decision.code()` names the new variants. Task13 removes the shim.

Tests: one row per rule and per precedence pair (update before converge before choice before missing
before first base); a foreign change and a foreign current base in `toApply` while a protection base
is not; a foreign change covered by a known manifest is not uncovered; `ConvergeTo` picks the lowest
of three datasets and never fires for a higher one; an applied file of another dataset is absorbed,
not "other", and feeds the plan's manifest, download and cleanup; **a declined base `U` that supersedes
`b1`: `b1` is current and in `toApply`/`download`, and `U` appears nowhere** (also for a declined
`Unreadable` entry listed by ID and a declined change); a quarantined non-declined base raises Choice, **but a `FutureStamp`-quarantined base does not** (Ready, the
base listed in `unreadableChanges`, no plan, and a base it claims to supersede stays current);
the single-device life of task13 still passes unchanged (first base, changes, compaction, protection
kept, older protection in the next cleanup); two current bases folded; **`compactionDue` is true for nine current bases with no changes**; **ten current bases give a plan
that supersedes eight, downloads ten and deletes none of the ten, and the next round (two or more
current bases left) supersedes the rest**; `NeedsFirstBase` after foreign changes has an applied-only
manifest and a non-empty `toApply`; `joinTarget` table.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
The app is unchanged for the user (the shim keeps stage 2's pauses).
