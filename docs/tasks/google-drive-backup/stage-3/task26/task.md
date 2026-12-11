# Stage 3 / Task 26 — Multi-device simulation: random worlds and the runner

Blocks: stage-3 exit. Blocked by: task3, task4, task7, task24, task25.

## Goal

Seeded random worlds of two or three devices — concurrent edits and deletions, offline devices that return
after compactions, clock skew inside the tolerance, repairs, derived occurrence IDs, kills at every step —
run against the invariants of task25.

## Context

- Harness: [task23](../task23/task.md), [task24](../task24/task.md) (gates, `onCall`),
  [task25](../task25/task.md) (`WriteLog`, `WorldInvariants`). Generator and runner to extend, not replace:
  `Scenario`/`ScenarioRunner`, `SyncSimulationTest` (stage 2, one device, untouched).

## Behavior

- `WorldScenario.generate(seed)`: 2 devices (2 in 3 seeds) or 3; device 0 associates (Move or Seeds) at the
  start; the others `join` at generated moments after device 0's first base (guest rows 0–4 each); one in
  four seeds has two devices race through `associateBoth` with prepared dataset IDs (either device may hold
  the lower one). Steps (each names its device; every random choice is baked in so a seed prints as a list
  and replays): Add / Edit / Delete / Undo, tag add/rename/delete, add/archive/delete cuenta,
  add/edit/delete presupuesto, primary currency, recurrencia confirm of a pending occurrence (two devices
  may confirm the same one), Wait, Offline(d), ClockOffset(d) within ±9 min (and sometimes beyond 10 min),
  Foreground/Background/BackUpNow(d), ProcessDeath(d), ArmKill(d, point) over every checkpoint including
  `AfterApplyFetch`, `AfterApply` and the join/convergence steps, FailNext(d, op, fault), Chaos, per-device
  Lag, Thresholds, DriveFull, and `Interleave(d1, point, nth, d2, action)` (hold `d1` at a checkpoint, let
  `d2` edit and upload, release; `nth` as in task24). Cuenta currency changes are not generated (refused by
  P1; one step asserts the refusal).
- **Weighting that makes the repairs reachable.** Random steps alone rarely build the two-device conditions
  the repairs need, so a seed with two or more devices also contains one **repair probe**, a composite step
  chosen by `seed mod 5` — (0) device A deletes a cuenta while device B, offline, adds a movimiento and a
  transferencia to it; (1) A deletes a custom categoría while B uses it and budgets it; (2) A deletes a tag
  while B links it; (3) both create a budget for the same `(categoria, moneda)`; (4) A and B each
  archive/delete a different one of the last two cuentas — followed by both returning online. Seeds 0–14
  therefore hit every repair three times. The coverage guard (below) asserts it.
- `WorldRunner` runs a scenario, restarts killed devices, and at the end quiesces: all devices online, no
  faults, clocks right, cycles (with the debounce and throttle windows advanced) until every device is
  idle, then a final compaction round and a final cycle round so the listing settles. A device that stays
  in a pause (`CheckDate` fixed, `ChoiceRequired`, `CouldNotVerify`) fails the run unless the scenario
  caused it deliberately. After every local step it updates the `WriteLog`; after quiesce it runs
  `WorldInvariants`.
- Coverage guards at 15+ seeds (the test fails if a guard never fires): some seed compacted on two devices,
  some seed interleaved an upload with a cleanup, some killed at `AfterApply`, some applied a foreign base,
  some raced the association in each direction, some hit each of the five repairs, some device ran with
  skew beyond 10 minutes.
- Seeds: `-Ptallybook.simWorldSeeds=N` (15 by default, part of the host suite and under a minute; 200 at the
  stage exit), `-Ptallybook.simWorldSeed=S` replays one; a failing seed prints the replay command. The
  existing `tallybook.simSeeds` property keeps driving the single-device suite.

Tests: `WorldSimulationTest` (the seeded run, replay equality, a failing world prints its seed and log, a
kill matrix over one fixed two-device scenario at every checkpoint, the coverage guards).

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`; the
200-seed multi-device run and the 200-seed single-device run at the stage exit
(`-Ptallybook.simWorldSeeds=200`, `-Ptallybook.simSeeds=200`). No device.
