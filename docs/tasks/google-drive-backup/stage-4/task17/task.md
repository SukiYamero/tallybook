# Stage 4 / Task 17 — After-erasure scenarios in the multi-device simulation

> **Superseded or reworked:** Replaced by [task29](../task29/task.md), re-based on the Drive erase marker. See [erasure-redesign.md](../erasure-redesign.md).

Blocks: task18. Blocked by: task11, task12 (it edits the shared fake Drive/`SimDevice` that `SimWorld` uses), stage-3 simulation tasks 23–27.

## Goal

The deterministic multi-device simulation proves the protocol-level promises of the Google erasure across
devices: other devices end in the D3 choice and never upload by themselves, interrupted erasures converge,
and no sync file is created while an erasure is unfinished.

## Context

- Stage-3 harness (stage-3 tasks 23–27): `SimWorld` (two and three `SimDevice`s over one `FakeDrive` and a virtual clock;
  `associateFirst`, `join(device, guestMovimientos)`, `associateBoth`, `suspendAt` gates, `WriteLog`),
  `WorldScenario` (seeded steps incl. `ArmKill`, `ProcessDeath`, `Interleave`), `WorldRunner` (restarts killed
  devices, quiesces), `WorldInvariants`, `DirectedWorldScenarios`/`DirectedWorldTest`, and the properties
  `-Ptallybook.simWorldSeeds` (default 15) / `-Ptallybook.simWorldSeed=S`. Single-device: `-Ptallybook.simSeeds`.
- **`SimWorld` stays single-account** (all devices share `SIM_ACCOUNT`; task12 adds account-awareness only to the
  single-device harness, and its multi-account cases are tested there, not here). Task11's `SimDevice` binding of the erasure pieces and `device.erase(...)` helper (the only place the graph
  binding lives) (the single-device matrix is task12); stage 4 adds nothing to `FakeDrive` except what an assertion below needs.
- **Kills are `KillPlan` on a `SyncCheckpoint` followed by `restart()`** (a process death through the
  harness's mechanism), including `ErasureStep(n)`; a throwing hook would trigger the transition runner's
  rollback and prove nothing.
- The reauthentication's access-check file (task9) carries `tallybookKind: access-check` and is listed, but
  is not a sync file: in this task a **sync file** is a created file whose `tallybookKind` is `base` or `change`,
  and "no upload" assertions are about sync files only; the erasure's own oracle is zero files with any `tallybookKind` (a stranded check file included; files without one are never touched). There is no revoke operation in this stage (the grant is kept so other devices see D3);
  the fake client implements only `signOut`.

## Behavior (named scenarios in a new `ErasureWorldScenarios.kt`, driven by `WorldRunner`; world seeds in the exit)

1. `EraseThenOthersPause`: devices A, B converged (three devices with `join(C, guestMovimientos = 3)` after
   A's first base, the production join path, then converged again); A erases (`device.erase()`); B and C each
   run two cycles → both `BackupsMissing`, zero sync-file `create` from either, B's local data intact;
   "Volver a respaldar" on B uploads a fresh base and C, after a foreground, applies it (C remains a device
   of the dataset because it never erased or replaced anything); erasing on B afterward leaves Drive empty again.
2. `EraseWithUnsentEdits`: C has unsent edits when A erases and syncs after: it pauses, keeps its edits locally,
   uploads nothing until the D3 choice.
3. `EraseInterrupted`: A is killed (`KillPlan` + `restart`) at each `ErasureStep(1..7)` and at each delete;
   after restart `erase()` completes; Drive ends with zero `tallybookKind` files, A holds no dataset, protected copy or leftover, A made
   zero sync-file creates at any point, A's guest data is unchanged, B and C reach `BackupsMissing`.
4. `EraseRaceUpload`: B publishes a change during A's erasure (before and between the two verification
   listings) and, separately, a publish of A itself is suspended after its create was sent and accepted only
   after the cancel: either the file is deleted by a verification round or by its staged ID, or the erasure
   reports `Incomplete` with the marker kept and a retry removes it; never `Erased` with a Tallybook file in
   Drive.
5. `EraseLeavesNoOtherDataset`: Drive holds files of two datasets (leftover of a convergence) and a stray
   newer-format file, ordered deterministically with the stage-3 `SimDatasetIds` (stage-3 task23, the per-device
   `DatasetIdFactory` of stage-3 task12, so the lower ID wins and the leftover is the higher one); after the erase none remains, and a device that joins the account afterwards sees an
   empty Drive and creates a fresh dataset.
6. `EraseBackgroundWindow`: the person taps Borrar and presses Home between the marker and the session close
   (gate scenario of task12, with a second device present): the open coordinator creates nothing, the other
   device is unaffected until the files go.
7. Random walk: `EraseAccount(device)` joins the seeded action set at low probability.
   - Exemptions in `WorldRunner`'s quiesce and in `WorldInvariants`: a device that **deliberately erased**
     is excluded from convergence, "outbox empty" and "no pause" checks and from the final compaction round
     from the moment it erased; a device that then reaches `BackupsMissing` is a **deliberately paused**
     device (the same exemption class as `CheckDate` caused by a scenario step) until a scenario step picks
     "Volver a respaldar" or erase on it. The remaining devices must still satisfy every stage-3 invariant
     on the files that exist after the erase (an empty Drive and devices that backed up again count as a new
     dataset epoch).
   - New invariants: "no delete by the erasing device precedes its marker" and "no sync-file create by a
     device whose record carries the marker or whose gate is held". Erasure deletes are the explicit
     exception to the stage-3 "no unproven delete" invariant and are asserted separately (they are the
     erasing device's, after its marker, bases first).

## Tests

- Each scenario as a named host test in `ErasureWorldTest`; the walk at the default world seeds and at 200
  (`-Ptallybook.simWorldSeeds=200`); the single-device suite unchanged (`-Ptallybook.simSeeds=200` at the stage
  exit); a regression test for any seed that fails.
- Checker self-test: a hand-made create-after-marker and a delete-before-marker are flagged.

## Checks

Full host suite, the 200-seed world run, detekt, ktfmtCheck, `:androidApp:assembleDebug`,
`:shared:compileKotlinIosArm64`. No device.
