# Stage 3 / Task 1 — Foreign-stamp bound, file screening, quarantine retry and the stage-3 telemetry vocabulary

Blocks: task6, task8, task9, task11. Blocked by: stage 2.

## Goal

Everything stage 3 needs to keep a poisoned stamp out of the dataset, as small tested pieces: the
receive bound, the quarantine reasons (a future-stamp quarantine that the listing step releases once the time has passed), the
telemetry names the later tasks use, and a publish-limit repair that cannot churn when a received row
is ahead. Nothing here applies a file.

## Context

- [README — Clock limits](../../README.md#merge) (stage 3 rule) and `ChangeClock.observe(stamp, bound)`,
  which already exists (`HybridChangeClock`, `ChangeClockTest`): it advances the clock to a received
  stamp and returns `false`, leaving the clock untouched, when the stamp's millis exceed the bound.
- Stage-2 task14 `ClockGuard`: stamps more than 10 minutes ahead of Google's time never leave the
  device; `SyncLocalStore.restampFutureStamps` restamps own unpublished rows above that limit.
- Shared vocabulary lives here so that no two later tasks edit `SyncReport.kt`, `QuarantineReason.kt`
  or `SyncTypes.kt` in the same wave.

## Behavior

- `core/model/sync/StampBound.kt` (pure):
  ```kotlin
  object StampBound {
    val RECEIVE_TOLERANCE: Duration = 15.minutes
    fun limit(serverTime: Instant): Instant          // serverTime + RECEIVE_TOLERANCE, capped at the stamp format maximum
    fun maxStamp(aggregates: Collection<SyncAggregate>): ChangeStamp?  // roots only, ignores SEED; null when none
    fun exceeds(aggregates: Collection<SyncAggregate>, serverTime: Instant): Boolean
  }
  ```
  A child row carries no stamp, so only roots count; `SEED` never exceeds.
- **The bound is 15 minutes, not the README's 24 h (decided by the product owner; the README is changed
  accordingly, see [tasks.md](../tasks.md#decisions-recorded-here)).** An honest stamp is at most the
  sender's server time + 10 minutes at upload (stage-2 task14 holds back anything above it), and the
  receiver's server time is later than the sender's, so a legitimate file is never above the receiver's
  server time + 10 minutes; 15 minutes leaves five minutes for the `Date` header's granularity and a slow
  cycle. Why tight: a received stamp inside the bound is applied and observed, after which this device
  cannot publish new edits until Google's time passes it (the publisher holds back stamps above the
  10-minute limit), so **every margin minute is a minute a receiving device can be held from publishing**
  by one bad file; the quarantine releases itself (below), which makes a tight bound cheap: a file that
  was merely early is fetched again as soon as the time has passed it.
- `QuarantineReason` gains `FutureStamp("future_stamp")`, `WrongOwner("wrong_owner")` and
  `Declined("declined")` (a file the person chose to leave out, task18: never applied, never in a
  manifest, never deleted, and, unlike every other reason, it never blocks compaction or raises a
  Choice). The stored value is text, so there is no schema change.
- **A future-stamp quarantine expires by itself.** `SyncStateStore` gains
  `quarantine(fileId, reason, maxStampMillis: Long? = null)`; for `FutureStamp` the stored text is
  `future_stamp@<millis>` (a number, never content or an ID), parsed back by `quarantined()` (which still
  returns the reason) and `quarantinedStamps(): Map<String, Long>`; `releaseFutureStamps(limitMillis)`
  deletes the `FutureStamp` entries whose recorded maximum is at or below `limitMillis`. **The release is
  called from the listing step, not from the applier**: `CycleChecks.listing` (task13) calls it right
  after the listing and before the analysis with `StampBound.limit(serverTime)`, and the private applies of
  the join and the convergence (tasks 14 and 19) call it before their analysis. It must not live in the
  applier: a lone quarantined file leaves nothing to apply, so the applier would never run, and a
  quarantined base would stop the cycle at the analysis before any apply. So once Google's time has passed
  `stamp − tolerance`, the next cycle (foreground, connectivity or change) fetches the file again without
  anyone pressing Back up now.
- `SyncReasonCode`: `FUTURE_STAMP("future_stamp")`, `WRONG_OWNER("wrong_owner")`. `SyncStep`:
  `APPLY("apply")`. `SyncCountKey`: `APPLIED("applied")`, `QUARANTINED("quarantined")`,
  `REPAIRED("repaired")`. `SyncBreadcrumb`: `Apply(files)` (`sync:apply:files=n`), `ApplyDone(applied,
  repaired)` (`sync:apply.done:applied=n:repaired=n`), `data object Join` (`sync:join`) and
  `data object Converge` (`sync:converge`). `SyncCheckpoint`: `AfterApplyFetch` (every file
  downloaded and decoded, nothing written) and `AfterApply` (an apply transaction committed). The Android
  `ReportScrub` allow-list already accepts these tag keys and value shapes; extend its test.
- `SyncLocalStore.restampFutureStamps`: when the scan's `floor` (the highest stamp of every row that
  stays, foreign rows included) already has millis above `limitMillis`, return `Success(0)` without
  resetting the clock or rewriting anything. Why: a restamped row would land above the floor, hence
  above the limit again, and every run would rewrite the same rows (each rewrite is a table change that
  wakes the coordinator). The publisher already holds such rows back (`Pending`) until Google's time
  passes the floor; the next repair then restamps them for real. (Which rows count as unpublished is
  task9's rule.)

Tests (commonTest unless noted): `StampBound` table (exactly at the limit, one ms above, the format
maximum, `SEED`, empty, children ignored); real `HybridChangeClock` with `observe(limit)` leaving
`next()` above the observed stamp, a refused stamp leaving the clock where it was, a counter at its
maximum carrying into the millis; `QuarantineReason` code round trip; the `future_stamp@millis`
encoding round trip, `releaseFutureStamps` releasing only entries at or below the limit and leaving every
other reason alone (androidHostTest); `SyncReportTest` grammar for the new breadcrumbs and the privacy
fixture for the new reason codes; androidHostTest: a foreign row stamped 12 minutes ahead (inside the bound, above the publish limit) plus an own
unpublished edit above the limit → `restampFutureStamps` returns 0 twice and rewrites no row (no
`updated_at` change, no outbox growth), and after virtual time passes the floor the third run restamps.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
The app is unchanged for the user.
