# Stage 2 / Task 19 — Sync telemetry through error reporting

Blocks: task15, task16, task17, task18, stage 3. Blocked by: task1 (`SyncStatus`).

## Goal

The team learns about data-safety signals in backup, merge and compaction through the existing
consent-aware error reporting, with payloads that cannot carry user data by construction. No new
backend, SDK or analytics.

## Context

- [Error reporting](../../../../features/error-reporting.md) and
  [Business logic — Error reporting](../../../../business-logic.md#error-reporting): `ErrorReporting`
  holds events until consent resolves, drops them when the switch is off, dedupes per process and
  never throws; Android `SentryErrorReportSink` + `ReportScrub` replace messages, drop extras and keep
  an allow-list of contexts and the app's own breadcrumbs; iOS binds a no-op sink.
- Events and breadcrumbs: [README — Observability](../../README.md#observability).

## Files

- `core/model/sync/SyncReport.kt` (commonMain, pure):
  ```kotlin
  enum class SyncEventKey(val key: String) { // DataOperation-style: names the signal only
    HASH_MISMATCH("sync.compaction.hashMismatch"), COMPACTION_ABORTED("sync.compaction.aborted"),
    MERGE_INVARIANT("sync.merge.invariant"), UPLOAD_VERIFY_FAILED("sync.upload.verifyFailed"),
    FILE_UNREADABLE("sync.file.unreadable"), NEWER_FORMAT("sync.file.newerFormat"),
    BASE_SIZE_2MIB("sync.base.size2MiB"), BASE_SIZE_4MIB("sync.base.size4MiB"),
    REPEATED_FAILURE("sync.failure.repeated"), DRIVE_FULL("sync.drive.full"),
  }
  data class SyncReport(
    val key: SyncEventKey, val reason: SyncReasonCode? = null, val step: SyncStep? = null,
    val counts: Map<SyncCountKey, Int> = emptyMap(), val sizeBucket: SizeBucket? = null,
    val durationBucket: DurationBucket? = null, val formatVersion: Int? = null, val schemaVersion: Int? = null,
  ) { fun tags(): Map<String, String> } // only enum names, bucket labels and small integers
  sealed interface SyncBreadcrumb { fun message(): String } // CycleStart, CycleEnd(step, status), CompactionStart(files), CompactionVerified, Cleanup(deleted, pending), Pause(reason)
  interface SyncTelemetry { fun event(report: SyncReport); fun breadcrumb(crumb: SyncBreadcrumb) }
  ```
  Every type is an enum, a bucket or an `Int`; there is no `String` field a caller could fill with
  content. Buckets: size `<256KiB, <1MiB, <2MiB, <4MiB, <5MiB, ≥5MiB`; duration `<1s, <5s, <30s,
  <2min, ≥2min`.
- `core/reporting/ErrorReporting.kt`: add `syncEvent(report)` and `syncBreadcrumb(crumb)` (an
  implementation of `SyncTelemetry` bound app-wide), reusing the consent hold queue; dedupe once per
  `(key, reason)` per process (a second `REPEATED_FAILURE` streak with the same reason in the same
  process is not re-sent; accepted, the first already signals the bug).
- Shared registries: this task is the only one editing `core/reporting` and `ErrorReportSink`; its
  Koin line in `di/AppModules.kt` is applied by the orchestrator at integration.
- `ErrorReportSink`: add `captureEvent(key: String, tags: Map<String, String>)`; the no-op and iOS
  sinks ignore it.
- Android: `SentryErrorReportSink.captureEvent` sends a warning-level message event whose message is
  the key and whose tags are the map; `ReportScrub` keeps a message only if it is a known
  `SyncEventKey`, and keeps only allow-listed tag keys (`reason`, `step`, `count.*`, `size`,
  `duration`, `formatVersion`, `schemaVersion`) whose values match `[A-Za-z0-9_.<≥]{1,32}`.
- Decision: no local sync log for "Report a problem". Sync breadcrumbs already reach the SDK scope and
  travel with events and with problem reports sent while reporting is on; a persisted log would add a
  new local store and an attachment path through the scrub for a need not yet observed. Backlog item
  with trigger: a real problem report about sync that the breadcrumbs could not explain.
- Tests: every `SyncEventKey` with a fixture whose surrounding state holds a Drive file ID, an email,
  a Google subject, a token, an amount and a category name — the produced tags contain none of them
  and only allow-listed keys and value shapes; consent hold and off-switch drop apply to sync events;
  dedupe per `(key, reason)`; breadcrumb messages match a fixed grammar; `ReportScrubTest` extended
  (unknown message dropped, unknown tag dropped, oversized value dropped).

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
