# Stage 3 / Task 11 — `SyncApplier`: fetch, quarantine and apply, independent of the cycle

Blocks: task13, task14. Blocked by: task1, task6, task8, task9, task10.

## Goal

The orchestration of one apply step as a standalone class: given the files to apply, fetch them,
persist what could not be read, and commit them in batches with the repairs once at the end. The sync
cycle (task13) and the private join and convergence (tasks 14 and 19) both build one; it knows nothing
about `CycleContext`, pauses or statuses.

## Context

- [README — Sync cycle](../../README.md#sync-cycle) step 4, [Drive layout](../../README.md#drive-layout)
  (current bases first, then uncovered changes, never the protection base; unreadable files) and
  [tasks.md — Multi-writer rules](../tasks.md#multi-writer-rules).
- Pieces: `SyncFileFetcher` (task8), `SyncLocalStore.apply`/`runRepairs` (task9), `SyncRepairs.run`
  (task10), `Ready.toApply` and `analyze` (task6), `StampBound` and the quarantine API (task1).

## Behavior

- `core/data/sync/SyncApplier.kt` (internal). Inputs: `OwnerDrive`, `SyncFileFetcher`, `SyncLocalStore`,
  `SyncStateStore`, `ChangeClock`, `SyncCheckpoints`, `SyncTelemetry`, the repairs function.
  `suspend fun apply(toApply: List<SyncFile.Recognized>, serverTime: Instant): ApplyResult` with
  `ApplyResult = Applied(files, repaired, quarantined) | NothingToApply | Relist | Paused(pause, detail)
  | DriveFailure(call) | LocalFailure`:
  0. The applier does **not** release future-stamp quarantines: that is the listing step's job (task13,
     and the private applies of tasks 14 and 19), because a lone quarantined file leaves nothing to apply
     and a quarantined base would stop the cycle before any apply. By the time it runs, the files it is
     given exclude everything still quarantined.
  0b. **Oversized files are screened before any download.** The fetcher (task8) downloads with the codec
     cap `SyncCodec.DEFAULT_MAX_BYTES`, and a file above it makes the remote return `InvalidResponse`,
     which would surface as a `DriveFailure` on every cycle and never be quarantined. So the applier
     checks each input file's listed `SyncFile.Recognized.size` first: a file whose listed size is above
     the cap is never downloaded. A new `QuarantineReason.TooLarge("too_large")` (added to
     `QuarantineReason.kt`; a stored text code, no schema change) records it. An oversized **change** →
     `stateStore.quarantine(id, TooLarge)`, one `FILE_UNREADABLE` event (reason `too_large`, step
     `APPLY`), and the apply goes on without it, exactly like any other unreadable change (it blocks
     compaction through `unreadableChanges`, task6). An oversized **current base** → quarantined
     `TooLarge` and `Paused(ChoiceRequired, "UnreadableBase")`, exactly like an unreadable base. A file
     with no listed size is downloaded as today, and a download that still fails with `InvalidResponse`
     for size is mapped the same way (quarantine, not `DriveFailure`). Neither case is ever retried by
     later cycles (a quarantined file is excluded from the input until Back up now clears quarantine,
     and Back up now re-screens it the same way) and neither file is ever deleted: `TooLarge` is not a
     cleanup reason and a quarantined file is never in a manifest or cleanup set.
     The event's reason code needs a `SyncReasonCode` entry for `too_large` (task1's vocabulary file;
     this task adds the one entry) that `ReportScrub`'s allow-list keeps, with a scrub test. If the
     remote cannot tell a size overrun from another invalid response, only the listed-size screen
     applies and an unsized `InvalidResponse` stays a `DriveFailure`; say so in the report.
  1. Current bases first, one batch each (a base is at most 5 MB), then the remaining changes in batches
     of at most 12 MiB stored bytes. After each base: its manifest (`manifestSha256` verified by the
     fetcher) marks every file it includes as applied without a download; changes covered by an applied
     base are skipped. A covered ID that is not listed is recorded with kind `Change`, one that is listed
     with its listed kind.
  2. Per batch: `fetch`; `Missing` anywhere in the batch → stop with `Relist` (nothing of that batch is
     written; earlier committed batches stay: merge is idempotent); `UpdateRequired` →
     `Paused(UpdateRequired)` (and a `NEWER_FORMAT` event, step `APPLY`); an unreadable **base** → quarantine
     it with its reason and `Paused(ChoiceRequired, "UnreadableBase")`, or `"OtherOwner"` for `WrongOwner` —
     **except a `FutureStamp` base, which is quarantined (with its maximum stamp) and never paused**: the
     rest of the batch goes on and the base stays pending until the listing step releases it;
     an unreadable **change** → `stateStore.quarantine(id, reason, maxStampMillis)`, one `FILE_UNREADABLE`
     event (reason code, step `APPLY`, count 1), and the batch goes on without it; a `DriveFailure` is
     returned to the caller untouched. `checkpoints.reached(AfterApplyFetch)` before the first commit,
     `AfterApply` after each commit.
  3. `localStore.apply(batch, clock, repairs)`: `repairs` is passed **only for the last batch**, and only
     when this batch or an earlier batch of this step wrote something; a step whose last batch is empty
     (everything quarantined or covered) still runs `runRepairs` if an earlier batch wrote. A
     `DataOutcome.Failure` → `LocalFailure` (reported through the data-failure reporter); the
     stamp-beyond-bound guard (`observe` false) → `MERGE_INVARIANT` event and `LocalFailure`.
     Limit, documented in the KDoc: a kill between batches leaves the rest to the next apply (its last
     batch repairs); a remainder that is only a listing ghost leaves the repair for the next file that
     arrives (the README's incomplete-view limit).
  4. Breadcrumbs `Apply(files)` at the start and `ApplyDone(applied, repaired)` at the end.
- Telemetry carries counts and enum codes only (no file ID, no node, no stamp).

Tests (androidHostTest, file-backed DB, fake remote with a `ForeignWriter` fixture that encodes and
"uploads" envelopes as another node through the production codec): a foreign change applied once; a
foreign base with covered changes (covered changes are not downloaded, are marked applied, the manifest is
recorded); a protection base is never in the input and so never downloaded; a 404 mid-batch → `Relist`,
earlier batches kept; an unreadable change quarantined, the rest applies, one event; an unreadable or
wrong-owner current base → `Paused` with the detail; a file of a newer format → `Paused(UpdateRequired)`;
a change stamped above the bound is quarantined `FutureStamp` with its maximum stamp, the clock does not
move; a `FutureStamp` **base** is quarantined without a `Paused` result and the other files of its batch
still apply; one just inside the bound applies (the release itself is tested at cycle level, task13); **three batches (small `12 MiB` override)
run the repairs exactly once, in the last batch's commit, and a duplicate budget split across batch 1 and
batch 3 ends with the higher stamp kept and no wrong tombstone**; repairs run when only an earlier batch
wrote; a local write during a suspended download stays dirty; kills at `AfterApplyFetch` (nothing applied)
and `AfterApply` (applied); **an oversized change (listed size above the cap) is quarantined `TooLarge`
without any download call, one event, and the rest applies; an oversized current base is quarantined
`TooLarge` and returns `Paused(ChoiceRequired, "UnreadableBase")` with no download; a second apply over the
same listing makes no download call for either and returns the same result (no per-cycle retry); neither
is ever passed to a delete (fake remote asserts zero deletes); a file without a listed size whose download
fails with `InvalidResponse` for size is quarantined `TooLarge`, not returned as `DriveFailure`** — each
of these written and run first against a version without the screening, and failing there; no tag, log or
exception carries a file ID, node or row content.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
No device-visible change (nothing calls the applier yet).
