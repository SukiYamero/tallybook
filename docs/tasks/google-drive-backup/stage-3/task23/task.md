# Stage 3 / Task 23 — Multi-device simulation: the world, device identities and a smoke test

Blocks: task24, task25. Blocked by: task13, task14, task16, task17, task19.

## Goal

Extend the stage-2 harness ([task28](../../stage-2/task28/task.md)) from one device to a world of two or
three devices that share one fake Drive and one virtual clock, joined through the production association
and join code, with deterministic identities and dataset IDs. The single-device simulation keeps working
and replays exactly as before. Gates, hooks, the write log and the invariants are tasks 24 and 25.

## Context

- `shared/src/androidHostTest/.../core/data/sync/simulation/`: `FakeDrive` (a `SyncRemote` with an audit
  log, listing and delete lag, per-op faults, checksum branches, `Date`), `SimDevice` (the production Koin
  graph over files, kill via the `SyncCheckpoints` hook, `boot/kill/restart`, `linkAccount`,
  `association()`), `Scenario`/`ScenarioRunner` (single device), `SimInvariants`, `SimEnvironment`
  (`SIM_NODE`, `SimIds`, `SimInstallation` object, `SimClock`, `SimNetwork`, `SimFailures`),
  `SyncSimulationTest`.
- Single-device assumptions to lift: one node constant, one id sequence, one `deleteProbe`, one
  `failNext` queue and one lag counter, an audit log without a device, a runner that owns the device, and
  random dataset IDs (`DatasetId.random()` made a replay differ and the P2 winner unfixable; task12 added
  `DatasetIdFactory`).

## Behavior

- **`SimWorld`** (new): one `TestCoroutineScheduler`, one `FakeDrive`, 2–3 `SimDevice`s on separate
  directories, all linked to `SIM_ACCOUNT`. Each device has an identity: `index`, a distinct 16-hex `node`
  (device 0 keeps `SIM_NODE`), a `SimIds` with a device prefix (`id-0001` for device 0 as today, `b-0001`,
  `c-0001` for the others so row IDs never collide across devices), its own `SimClock` skew, its own
  `SimNetwork`, `SimFailures`, `RecordingSyncTelemetry` and `KillPlan`. `SimInstallation` becomes a class
  taking the node.
- **Dataset IDs**: `SimDatasetIds(vararg ordered: String)` implements `DatasetIdFactory` per device and
  hands out the prepared IDs in order (`"a…"` before `"b…"`, so the device given the lower one wins a
  race); the default per device keeps replays byte-identical. Single-device mode supplies a fixed ID.
- **FakeDrive per device**: `fakeDrive.view(device)` is the `SyncRemote` a device's graph gets. Calls are
  attributed (`calls`, `audit`: `DriveEvent.Created/Deleted` gain `device`), the delete probe is per view
  (the evidence of the deleting device's own database), faults and `down` are per view
  (`failNext(device, op, fault)`; `down` for one device only), and listing/delete lag counters are per view
  so one device can see a stale listing while another sees the new one. Single-device mode uses view 0 and
  behaves as before (the `FakeDriveTest` cases still pass unchanged).
- **Entering the account**: `SimWorld.associateFirst(Association.Move | Seeds)` runs the existing
  onboarding path on device 0; `SimWorld.join(device, guestMovimientos)` runs the production path on
  another device: link, `association().inspect()` must be `Join`, then `join(datasetId)`. `associateBoth()`
  (two devices inspect an empty Drive, then both create: the two-copies race) uses the production
  `createFromSeeds`/`move` with the two prepared IDs.
- **Smoke tests** (`SimWorldTest`): two devices, device 1 joins, an edit on either side reaches the other
  and both hashes are equal and equal the merge of Drive's files; a three-device world; two devices race to
  create (`associateBoth`) and, after a foreground on each, both end on one retained dataset with the union
  of their rows — run **twice, with device 0 and then device 1 holding the lower ID** (task19; deleting the
  former files is task27's); per-device lag and faults are independent; a seed replays byte-identically
  (log, dataset IDs and Drive history).
- Not here: gates and the `onCall` hook (task24), the write log and the global invariants (task25), random
  generation (task26), directed scenarios (task27).

## Checks

Full host suite (the single-device simulation and `FakeDriveTest` unchanged and green at 20 seeds), detekt,
ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. No device.
