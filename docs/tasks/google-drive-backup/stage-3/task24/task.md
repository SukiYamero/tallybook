# Stage 3 / Task 24 — Multi-device simulation: gates, call hooks and per-device delete evidence

Blocks: task26, task27. Blocked by: task23.

## Goal

Let a scenario stop one device at an exact point of the protocol, run another device meanwhile, and then
release the first — including at a Drive call — and record, for every delete, the evidence of the device
that made it.

## Context

- [task23](../task23/task.md) (`SimWorld`, per-device views). `SyncCheckpoints` is the production hook
  (`AfterStage`, `AfterCreate`, `AfterAcknowledge`, `AfterStagedDelete`, `AfterCleanupDelete`,
  `AfterApplyFetch`, `AfterApply`, association steps 1–6, 11–17, 21–27); kills use `KillPlan(point, nth)`.

## Behavior

- **Gates** — `SimDevice.suspendAt(point: SyncCheckpoint, nth: Int): Gate`. `nth` is the 1-based count of
  times that device reaches `point` **counted from the moment the gate is armed** (the count resets at
  arming, exactly like `KillPlan.nth`), so "the second `AfterAcknowledge`" is unambiguous. When reached the
  nth time the device's checkpoint hook awaits a `CompletableDeferred` (no timers); the world runs other
  devices (`world.run(other) { edit; backUpNow; settle }`, which advances the shared scheduler) and then
  `gate.release()`. A gate and a kill plan may both be armed; a gate released after the device was killed
  is a no-op. Works at every `SyncCheckpoint`.
- **Call hook** — `FakeDrive.onCall(device, op: DriveOp, nth: Int, action: suspend () -> Unit)`: runs
  `action` before the nth call of that operation by that device proceeds (same arming rule). It exists for
  the case a checkpoint cannot reach: **a foreign change created between a compactor's fresh listing and
  its fold download** (`onCall(A, Download, 1) { createForeignChange() }`), and between the `list()` of a
  cycle and the `metadata` re-read of the cleanup (`onCall(A, Metadata, 1)`). `action` may call the
  foreign writer fixture directly (a synchronous create in the fake) or run another device.
- **Per-device evidence**: `DriveEvent.Deleted.evidence` is read from the deleting device's database
  (verified base, its manifest, staged id) and also carries the deleting device's index; `DriveEvent.Created`
  keeps `storedBytes` so a checker can decode any file through the production codec.
- **Tests** (`SimGateTest`): a gate held at `AfterAcknowledge` lets a second device upload and the first
  resumes and completes; `nth` counts from arming (arm after one hit, the next hit is nth = 1); two gates
  on two devices released in both orders; `onCall(Download, 1)` creates a file that the fold then does not
  contain and the cleanup does not delete; evidence names the right device when two devices delete; a kill
  and a gate on the same device; a gate never released fails the test at the end instead of hanging.

## Checks

Full host suite (single-device simulation unchanged at 20 seeds), detekt, ktfmtCheck,
`:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. No device.
