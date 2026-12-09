# Stage 2 / Task 28 — Deterministic sync simulation (single device)

Blocks: stage-2 exit, stage 3 (extended to several devices). Blocked by: task17, task18, task22.

## Goal

A seeded, reproducible harness that drives the real sync code against a fake Drive with faults, and
asserts the invariants unit tests cannot enumerate. Stage 3 adds devices to the same harness.

## Files

- `shared/src/androidHostTest/.../sync/simulation/`:
  - `FakeDrive`: an in-memory `SyncRemote` with an audit log of every create and delete, listing lag
    (a new file appears after k listings), 404 after delete, injected failures per call (timeout after
    success, 5xx, 401, storage full), a `Date` header, and the checksum branches of stage-1/task13.
  - `SimDevice`: a file-backed dataset with the production repositories, stores, `SyncCycle`,
    `SyncCompactor`, `SyncCoordinator` and a virtual clock. Kills use the production
    `SyncCheckpoints` hook: at a chosen checkpoint the test cancels the device's scope and reopens
    every store and driver from the files.
  - `Scenario(seed, steps)`: random edits, deletions, Undo, tag changes, currency changes, offline
    periods, clock jumps, kills, compaction thresholds lowered so compaction happens often.
- Invariants after each scenario quiesces (online, no faults, cycles until idle):
  1. `CanonicalContent.hash` of the merge of every listed file equals the device's local hash;
  2. every delete in the audit log targeted a file in the manifest of a base created and verified
     before the delete;
  3. no live row the device wrote is lost, except one it later overwrote or deleted itself;
  4. at most one current base remains after a final compaction; listing size is bounded by the
     thresholds; no stamp in Drive is ahead of the fake server time by more than 10 minutes.
- Seed count from a Gradle property: 20 by default (part of the host suite, under a minute), 200 at
  the stage exit (`-Ptallybook.simSeeds=200`). A failing seed prints its seed and step log and replays
  exactly.

## Checks

Full host suite, detekt, ktfmtCheck; the 200-seed run at the stage exit.

## As built

- `shared/src/androidHostTest/.../sync/simulation/`: `FakeDrive`, `SimDevice` (the production Koin
  graph over files; a kill is the `SyncCheckpoints` hook cancelling the session and reopening every
  store from the files), `Scenario`/`ScenarioRunner`, `SimInvariants`, `SyncSimulationTest`. Seeds come
  from `-Ptallybook.simSeeds` (20 by default); `-Ptallybook.simSeed=N` replays one seed and a failure
  prints the command. Extra checks beyond the four invariants: the device reaches idle after the
  world turns normal, the data layer reports no failure, and the scenario's own model of live rows
  equals both the device's rows and the rows Drive restores.
- Fixed by this task: the clock-repair restamp could land below a stamp the device had already
  published (seed 501 of a 1500-seed run). The repair now resets the clock to Google's time plus the
  tolerance (`ClockGuard`, README "Clock limits"), above every stamp the device ever published.
- Open, for the stage review: under listing lag a base uploaded while the previous first base is not
  yet listed is a second first base (two current bases, folded safely by the next compaction).
- Open, for the stage review: a staged upload that failed verification and was deleted still shows
  in a lagging listing, and the unapplied file pauses the device with Choice required until Back up
  now or the next foreground.
