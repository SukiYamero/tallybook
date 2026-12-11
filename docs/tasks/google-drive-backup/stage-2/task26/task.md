# Stage 2 / Task 26 — Debug sync tools

Blocks: stage-2 exit (device steps). Blocked by: task10, task16, task17.

## Goal

Make the stage's device evidence observable: Drive's hidden folder, compaction, crash windows and the
OS-backup exclusion, without shipping any of it in release builds.

## Files

- A "Sync tools" developer screen, reachable only when `developmentToolsEnabled` is true (next to the
  UI catalog entry):
  - Drive inspector over `SyncRemote.list`: per file kind, dataset (own / other), current or
    protection, applied or quarantined, size; counts only, no IDs on screen beyond the last 4
    characters;
  - local state: outbox size, verified base (last 4 characters), pause, compaction phase, last
    publish time;
  - overrides (debug builds only, in memory): compaction thresholds (e.g. 3 files), a delay at a
    chosen `SyncCheckpoint` (to kill the app in a known window), a forced canonical-hash mismatch;
  - "Run cycle now" and "Run compaction now".
- Debug implementations of `SyncCheckpoints` and of the threshold source bound only in debug builds;
  release binds the no-ops (a test asserts the release module has no debug binding).
- Logcat lines per cycle step and compaction step (counts and phases only, same privacy rules as
  telemetry).

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`;
Xiaomi: the inspector lists the files after a backup.
