# Stage 2 / Task 14 — Clock guard and stamp repair

Blocks: task16. Blocked by: task7, task8, task9.

## Goal

A wrong device clock never puts a future stamp into Drive, and rows stamped while it was wrong are
repaired once it is right ([README — Merge, clock limits](../../README.md#merge)).

## Files

- `ChangeClock`: add `suspend fun resetTo(now: Instant)` — sets the clock's last value to `now`
  (allowed to move backward only through this call) — and, for stage 3,
  `fun observe(stamp: ChangeStamp, bound: Instant)` that advances like `prepare` but never past
  `bound` (it returns whether the stamp was within it).
- `core/data/sync/ClockGuard.kt` (dataset-scoped):
  ```kotlin
  suspend fun check(serverTime: Instant?): ClockCheck // Ok | DeviceClockOff | Unknown (no Date header: proceed, record)
  suspend fun repairFutureStamps(serverTime: Instant): DataOutcome<Int>
  ```
  - `DeviceClockOff` when `|device now − serverTime| > 10 min`.
  - `repairFutureStamps`: if any own outbox row is stamped more than 10 minutes after `serverTime`,
    in one transaction: `resetTo(serverTime)`, then give each such row a fresh stamp (tombstones keep
    `deleted_at = updated_at`). Rows not in the outbox are never future-stamped by this device,
    because publishing was blocked while its clock was off; the function asserts it and reports a
    violation instead of rewriting a published row.
- Tests (androidHostTest, virtual clock): clock off both ways → `DeviceClockOff`; missing `Date`
  header → `Unknown`; a device that wrote rows with its clock a year ahead, then corrected, gets them
  restamped below `serverTime + 10 min` and the next local write is above them; a tombstone's
  `deleted_at` follows its new stamp; `observe` stops at the bound.

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
