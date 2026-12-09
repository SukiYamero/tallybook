# Stage 4 / Task 29 — Multi-device world: task17 re-based on the marker, the required flow, 200 seeds

Blocks: task30. Blocked by: task22, task23, task25, task28, task33. Replaces task17. Redesign: [erasure-redesign.md](../erasure-redesign.md) sections 4, 8 and 9.

## Goal

The deterministic multi-device simulation proves the protocol promises of the redesigned erasure across devices: other devices erase their own data for the account by themselves and never upload meanwhile (and survive a kill at every step of the reaction), an interrupted erasure converges, an old marker never touches a new dataset or a join, the publish race ends as specified
including its stated residual, a corrupt marker never erases, the sign-out lock holds, and D3 still appears for backups that vanish without a marker.

## First thing to fix: the harness blocker

The paused task17 branch `worktree-agent-a190abeaae32852c1` (commit `8a61303c`, **not merged, not green**) has 20 existing erasure tests failing with `NoSuchFieldError: FakeDrive$Account.$stable`, a Compose-compiler stability field that a class compiled in one pass does not have when another class compiled in a different pass references it (it appears with the branch's `FakeDrive` and
`SimDevice` edits). **Step 0, before any new test:** re-apply the branch's harness pieces onto the feature branch (below), run the existing erasure tests, and make them green. Reproduce on a clean build first (`./gradlew clean :shared:testAndroidHostTest --tests '*Erasure*'`) to rule out a stale incremental output; if it persists, bisect the WIP's `FakeDrive`/`SimDevice` edits to the one that introduces the reference to
`FakeDrive.Account` from a class compiled elsewhere and fix it at the source (the likeliest fixes, in order: make `Account` a top-level `internal class SimDriveAccount` in its own file so every referencing class is compiled against the same declaration; annotate it `@Stable`/`@Immutable` or move it out of the Compose-processed source set; check that no `internal` inline function exposes it across the module boundary). Record the cause
and fix in "As built". Nothing else in this task starts until those 20 tests pass.

## Context

- Reusable pieces on the WIP branch (`git show 8a61303c --stat`, `git show 8a61303c:<path>`; do not merge it, copy and adapt): `ErasureWindow` (per-device audit span with the marker position), `SimDevice.erasureWindows`/`erasing`, the `afterMarkWrite` hook in `SimStoreFaults`; `WorldInvariants` `ErasureOrder` and `ErasureSilence` and `DeleteEvidence.erasing`;
  `WorldScenario` `EraseAccount(device, kill)` and `ErasePlan`, `ErasureWorldScenarios` fixtures (`convergedTrio`, `syncFilesSince`, `advanceUntil`), `SimWorld.participants()`/`isExempt`, `WorldRunner` kill handling. **Rewrite** (they assume D3): every assertion that other devices reach `BackupsMissing`, `BackUpAgain` and `stuckPauses`. The WIP's `RECORD_CLEARED_STEP` becomes `ErasureSteps.RecordCleared`.
- `SimWorld` stays single-account (all devices share `SIM_ACCOUNT`); "a device signs in again after it reacted" is `SimDevice.linkAccount(SIM_ACCOUNT)`. Task28's marker oracle, fake `DeviceModel` and network monitor, `ErasureSteps`; task22's `ErasedElsewhere` status; task23's intent, notice and `acknowledgeErasedElsewhere`; task33's lock. Kills are `KillPlan` on a checkpoint + `restart()`.

## Behavior (named scenarios in `ErasureWorldScenarios.kt`, driven by `WorldRunner`; world seeds in the exit)

1. `EraseThenOthersReact`: A, B, C converged (C through `join(C, guestMovimientos = 3)`); A erases (`device.erase()`); B and C foreground: each ends `ErasedElsewhere`, persists its intent, finishes (no Google session, no record, files gone, link `Undecided`, the notice with A's fake device name); zero sync-file creates from B and C after the marker; Drive holds only markers; every guest file byte-identical when its claim is `None`;
   `acknowledge` clears the notice.
2. `ReactionKilledAtEveryStep`: B is killed (`KillPlan` + `restart`) after the intent, after the session close, **after the file deletes and before the clear (record present, file missing)**, after the clear, after the sign-out: every restart finishes the reaction with **zero Drive requests**, never raises `RetainedDatasetFileMissing`, keeps the notice until acknowledged, and ends on the welcome screen.
3. `EraseWithUnsentEdits`: C has unsent edits when A erases; it reacts, the edits are not published and are gone.
4. `EraseInterrupted`: A is killed at each `ErasureSteps` and at each delete; after the restart the erase **resumes by itself** and Drive ends with only markers (one marker), A holds nothing, made zero sync-file creates; **B and C react as soon as the marker exists**, including between `DriveMarker` and the deletes (they sweep the strays themselves; both deleting is fine, a 404 counts as done).
5. `EraseRaceUpload`, both orders: (a) B lists with no marker, A writes the marker and deletes, B's create is accepted after A's last listing, B's post-upload re-list sees the marker → B deletes its own file; (b) the create lands after B's re-list → the stray stays **hidden** and C's next cycle (or B's) deletes it (`ERASE_STRAY_REMOVED`); (c) **the residual**: B killed right after the create and never restarted: the stray remains on
   Drive, is hidden from every consumer, A's result stays `Erased`, and a device that lists later removes it. The test names the three outcomes and asserts the residual.
6. `EraseOldMarkerNewDataset` — **the required flow**: (1) device A erases, then starts fresh with the same account and creates a NEW dataset; (2) device B (old dataset, offline during all that) comes online: it reacts, shows the notice, the test acknowledges it ("Entendido") and the selection is the welcome screen; (3) B signs in with the same account: the association inspection returns the normal `Join` for the NEW dataset and the join
   succeeds; (4) the old marker never affects the new dataset: no device reacts to it, nobody is offered it as erased, its files are never hidden or swept, both devices converge on it. Run with the new dataset ID **lower** and **higher** than B's old one (`SimDatasetIds`): with it lower and no marker check B would have converged into it and resurrected its erased data; the test asserts B's erased rows are absent from the new
   dataset's canonical content. **B's guest (claim `None`, holding its own rows) is byte-identical at every step of the flow.**
7. `EraseOfflineReturns`: C offline across the erasure and a fresh start; online later: it reacts (not `ConvergeTo`), its offline edits are lost, no row of its old dataset reaches the new one.
8. `EraseLeavesNoOtherDataset`: Drive holds files of two datasets (a convergence leftover), an unreadable base of a third and a stray newer-format file with a `datasetId`; the plan names them; after the erase only markers remain; a dataset created afterwards is untouched by a **resumed** erasure (frozen set); **an unreadable file of the new dataset does not raise Choice required on a device that joins it**.
9. `EraseBackgroundWindow`: the person taps Borrar and presses Home between the local marker and the session close, with a second device present: the open coordinator creates nothing; the other device is unaffected until the Drive marker exists.
10. `CorruptMarker`: a planted corrupt marker with a live dataset → no reaction, no pause, one `ERASE_MARKER_UNREADABLE` event; with the dataset's bases deleted and the corrupt marker → D3 (`BackupsMissing`) after two cycles, never an erase. A planted newer-format marker pauses with Update required and is never deleted by a sweep or an erasure.
11. `BackupsVanishWithoutMarker`: bases deleted with no marker → B and C reach D3 on the second cycle, never `ErasedElsewhere`, never upload on their own, "Volver a respaldar" works as in stage 3; D3's erase never refuses and deletes a `Moved` guest copy.
12. `PausedDeviceReacts`: a device paused `TooLarge` or `CouldNotVerify` reacts at foreground through `MarkersOnly`, and without a marker keeps its pause and writes nothing.
13. `GuestLock`: A moves guest data (the first base held): sign-out and a switch are refused online and offline; A's erasure while the claim is held deletes the guest copy first and completes; the first base verifying clears the claim and the guest copy and unlocks sign-out; a device that reacts with a `Moved` claim deletes the guest copy.
14. Random walk: `EraseAccount(device)` (low probability, from the WIP's `ErasePlan` stream so every other step of a seed is unchanged), `FreshStart(device)`, `GoOffline(device)`/`GoOnline(device)` and `AcknowledgeNotice(device)` join the seeded action set.
    - Exemptions in `WorldRunner`'s quiesce and `WorldInvariants`: a device that **erased or reacted** is excluded from convergence, "outbox empty", "no pause" and the final compaction round from that moment until a scenario step signs it in again (then it is a normal device of the **new dataset epoch**); no device is exempt for `BackupsMissing` any more except in scenario 11.
    - New invariants (with the WIP's `ErasureOrder` and `ErasureSilence`): **`MarkerFirst`** (the erasing device's first Drive delete is preceded by its marker's create and read-back); **`MarkerKept`** (no marker is ever deleted, except by the debug wipe, which the world never runs); **`MarkerAuthority`** (every delete by a device that is not compacting is covered by a marker created earlier naming the file's dataset; compaction
      deletes keep the stage-3 manifest authority); **`NoRevival`** (no sync-file create names a dataset a marker named earlier, except one already in flight when the marker was written, and every such file is gone by quiesce unless the scenario is the stated residual); **`ReactionComplete`** (a device whose dataset a marker names ends, after quiesce, with no record, no database for it, link `Undecided` or re-signed-in to a new dataset);
      **`GuestUntouched`** (no guest file changes across an erasure or a reaction when its claim is `None`; a `Moved` copy is deleted, nothing else).

## Tests

- Each scenario as a named host test in `ErasureWorldTest`; the walk at the default world seeds and at **200** (`-Ptallybook.simWorldSeeds=200`); the single-device suite unchanged (`-Ptallybook.simSeeds=200` at the stage exit); a regression test for any seed that fails.
- Checker self-tests (`WorldInvariantsTest`): hand-made traces flag a delete before the marker, a marker delete, a sync-file create after a marker for a marked dataset, a delete not covered by a marker or a manifest, a revived dataset, a missing reaction and a guest change; and accept the stated residual only in the scenario that declares it. The WIP's `ErasureOrder`/`ErasureSilence` cases are kept and adapted.

## Checks

Full host suite, the 200-seed world run, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. No device.
