# Stage 4 / Task 29 — Multi-device world: task17 re-based on the marker, the required flow, 200 seeds

Blocks: task30. Blocked by: task22, task23, task25, task28. Replaces task17. Redesign: [erasure-redesign.md](../erasure-redesign.md#8-the-publish-race-what-can-and-cannot-be-guaranteed).

## Goal

The deterministic multi-device simulation proves the protocol promises of the redesigned erasure across devices: other devices erase their own data
for the account by themselves and never upload meanwhile, an interrupted erasure converges, an old marker never touches a new dataset or a join,
the publish race ends as specified (including its stated residual), a corrupt marker never erases, and D3 still appears for backups that vanish
without a marker.

## First thing to fix: the harness blocker

The paused task17 branch `worktree-agent-a190abeaae32852c1` (commit `8a61303c`, **not merged, not green**) has 20 existing erasure tests failing with
`NoSuchFieldError: FakeDrive$Account.$stable`, a Compose-compiler stability field that a class compiled in one pass does not have when another class
compiled in a different pass references it (it appears with the branch's `FakeDrive` and `SimDevice` edits). **Step 0 of this task, before any new test:**
re-apply the branch's harness pieces onto the feature branch (below), run the existing erasure tests, and make them green. Reproduce on a clean build first
(`./gradlew clean :shared:testAndroidHostTest --tests '*Erasure*'`) to rule out a stale incremental output; if it persists, bisect the WIP's `FakeDrive`/`SimDevice`
edits to the one that introduces the reference to `FakeDrive.Account` from a class compiled elsewhere, and fix it at the source (the likeliest fixes, in
order: make `Account` a top-level `internal class SimDriveAccount` in its own file so every referencing class is compiled against the same declaration;
annotate it `@Stable`/`@Immutable` or move it out of the Compose-processed source set; check that no `internal` inline function exposes it across the
module boundary). Record the cause and fix in the task's "As built". Nothing else in this task starts until those 20 tests pass.

## Context

- Reusable pieces on the WIP branch (`git show 8a61303c --stat`, `git show 8a61303c:<path>`; do not merge the branch, copy the pieces and adapt):
  - `ErasureWindow` (per-device audit span `[startSeq, clearedAt)` with `markedAt`); `SimDevice.erasureWindows`, `erasing`, the `afterMarkWrite` hook in
    `SimStoreFaults`, the `RECORD_CLEARED_STEP` hook (replace with `ErasureSteps.RecordCleared`);
  - `WorldInvariants`: `ErasureOrder` (an erasure's deletes follow the marker, bases first) and `ErasureSilence` (no sync-file create inside a window, except
    an in-flight create marked with `markInFlight`); `DeleteEvidence.erasing`;
  - `WorldScenario` steps `EraseAccount(device, kill)` and `BackUpAgain`, `ErasePlan`, `ErasureWorldScenarios` fixtures (`convergedTrio`, `syncFilesSince`,
    `advanceUntil`), `SimWorld.participants()` / `isExempt` / `driveHoldsBase`, `WorldRunner` kill handling.
- **Rewrite, they assume D3**: every assertion that other devices reach `BackupsMissing`, the `BackUpAgain` step, `stuckPauses`, and the exemption "a device that
  reaches `BackupsMissing` is deliberately paused".
- `SimWorld` stays single-account (all devices share `SIM_ACCOUNT`); "a device signs in again after it reacted" is `SimDevice.linkAccount(SIM_ACCOUNT)`.
- Task28's marker oracle (`assertDriveHoldsOnlyMarkers`), the fake `DeviceModel`, `ErasureSteps`; task22's `ErasedElsewhere` status; task23's notice and
  `acknowledgeErasedElsewhere`.
- Kills are `KillPlan` on a checkpoint + `restart()`.

## Behavior (named scenarios in `ErasureWorldScenarios.kt`, driven by `WorldRunner`; world seeds in the exit)

1. `EraseThenOthersReact`: A, B, C converged (C through `join(C, guestMovimientos = 3)`); A erases (`device.erase()`); B and C foreground: each ends
   `ErasedElsewhere` → reaction → no Google session, no record, files gone, link `Undecided`, the notice present with A's fake device name; zero sync-file creates
   from B and C after the marker; Drive holds only markers; every guest file byte-identical (including B's and C's guest data); the claims are gone with the
   records. `acknowledge` clears the notice.
2. `EraseWithUnsentEdits`: C has unsent edits when A erases; it reacts, the edits are not published and are gone; B's guest untouched.
3. `EraseInterrupted`: A is killed at each `ErasureSteps` 1..8 and at each delete; after the restart `erase()` completes; Drive ends with only markers (one marker
   set), A holds nothing, A's guest unchanged, A made zero sync-file creates; **B and C react as soon as the marker exists**, including between `DriveMarker` and the
   deletes (they sweep the strays themselves; both deleting is fine, a 404 counts as done).
4. `EraseRaceUpload`, both orders: (a) B lists with no marker, A writes the marker and deletes, B's create is accepted after A's last listing, B's post-upload re-list
   sees the marker → B deletes its own file; (b) the create lands after B's re-list → the stray stays **hidden** and C's next cycle (or B's) deletes it
   (`ERASE_STRAY_REMOVED`); (c) **the residual**: B killed right after the create and never restarted: the stray remains on Drive, is hidden from every consumer, A's
   result stays `Erased`, and a device that lists later removes it. The test names the three outcomes and asserts the residual rather than hiding it.
5. `EraseOldMarkerNewDataset` — **the required flow**: (1) device A erases, then starts fresh with the same account and creates a NEW dataset; (2) device B (old
   dataset, offline during all that) comes online: it reacts, shows the notice, the test acknowledges it ("Entendido") and the selection is the welcome screen;
   (3) B signs in with the same account: the association inspection returns the normal `Join` for the NEW dataset and the join succeeds; (4) the old marker never
   affects the new dataset: no device reacts to it, nobody is offered it as erased, its files are never hidden or swept, both devices converge on it. Run with the new
   dataset ID **lower** and **higher** than B's old one (`SimDatasetIds`): with it lower and no marker check, B would have converged into it and resurrected its erased
   data; the test asserts B's erased rows are absent from the new dataset's canonical content.
6. `EraseOfflineReturns`: C offline across the erasure and a fresh start; online later: it reacts (not `ConvergeTo`), its offline edits are lost, no row of its old
   dataset reaches the new one.
7. `EraseLeavesNoOtherDataset`: Drive holds files of two datasets (a convergence leftover) and a stray newer-format file; after the erase only markers remain; both
   datasets' ids are named; a dataset created afterwards (new ID) is untouched by a **resumed** erasure (frozen set).
8. `EraseBackgroundWindow`: the person taps Borrar and presses Home between the local marker and the session close, with a second device present: the open
   coordinator creates nothing; the other device is unaffected until the Drive marker exists.
9. `CorruptMarker`: a corrupt marker (planted) with a live dataset → no reaction, no pause, one `ERASE_MARKER_UNREADABLE` event; with the dataset's bases deleted and
   the corrupt marker → D3 (`BackupsMissing`) after two cycles, never an erase.
10. `BackupsVanishWithoutMarker`: bases deleted with no marker → B and C reach D3 on the second cycle, never `ErasedElsewhere`, never upload on their own, "Volver
    a respaldar" works as in stage 3 (the unchanged D3 scenario keeps its place).
11. `PausedDeviceReacts`: a device paused `TooLarge` or `CouldNotVerify` reacts at foreground through `MarkersOnly`.
12. Random walk: `EraseAccount(device)` (low probability, from the WIP's `ErasePlan` stream so every other step of a seed is unchanged), `FreshStart(device)` and
    `AcknowledgeNotice(device)` join the seeded action set.
    - Exemptions in `WorldRunner`'s quiesce and `WorldInvariants`: a device that **erased or reacted** is excluded from convergence, "outbox empty", "no pause" and the
      final compaction round from that moment until a scenario step signs it in again (then it is a normal device of the **new dataset epoch**); no device is exempt for
      `BackupsMissing` any more except in scenario 10.
    - New invariants (in addition to the WIP's `ErasureOrder` and `ErasureSilence`): **`MarkerFirst`**: the erasing device's first delete is preceded by its marker's
      create and read-back; **`MarkerKept`**: no marker is ever deleted (the audit has no `Deleted` of a marker, except by the debug wipe, which the world never runs);
      **`MarkerAuthority`**: every delete by a device that is not compacting is covered by a marker created earlier whose ids name the file's dataset (compaction
      deletes keep the stage-3 manifest authority); **`NoRevival`**: no sync-file create names a dataset a marker named earlier, except a create already in flight
      when the marker was written, and every such file is gone by quiesce unless the scenario is the stated residual; **`ReactionComplete`**: a device whose dataset a
      marker names ends, after quiesce, with no record, no database for it, link `Undecided` or re-signed-in to a new dataset, and no unacknowledged notice lost;
      **`GuestUntouched`**: no guest file changes across an erasure or a reaction.
    - Erasure deletes stay the explicit exception to "no unproven delete" and are asserted separately by the invariants above.

## Tests

- Each scenario as a named host test in `ErasureWorldTest`; the walk at the default world seeds and at **200** (`-Ptallybook.simWorldSeeds=200`); the single-device suite
  unchanged (`-Ptallybook.simSeeds=200` at the stage exit); a regression test for any seed that fails.
- Checker self-tests (`WorldInvariantsTest`): hand-made traces flag a delete before the marker, a marker delete, a sync-file create after a marker for a marked dataset, a
  delete not covered by a marker or a manifest, a revived dataset, and a missing reaction; and accept the stated residual only in the scenario that declares it.
- The WIP's `WorldInvariantsTest` cases for `ErasureOrder` and `ErasureSilence` are kept and adapted.

## Checks

Full host suite, the 200-seed world run, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. No device.
