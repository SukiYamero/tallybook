# Error reporting

Crashes and unexpected storage failures, above all failing to save a movimiento, reach the team through
Sentry, and a person can report a problem in their own words. What is reported, privacy, the switch, the
feedback limit and the known gaps live in business logic:
[Error reporting](../business-logic.md#error-reporting). Approved design:
[spec](../superpowers/specs/2026-11-19-error-reporting-design.md). The SDK decision is in
[stack](../stack.md).

## Scope

Android crashes and storage failures, the Profile switch and "Reportar un problema". Not included: ordinary
logs, analytics, tracing, replay, screenshots, a remote banner, replying from inside the app, mapping upload to
Sentry and anything on iOS (see the backlog's iOS item). Release builds run R8 without obfuscation: class and method
names in a report are readable, but line numbers are remapped and need that build's `mapping.txt` to retrace.

## Integration

- `core.model.DataOperation` names every storage operation a repository exposes (`<entity>.<action>`,
  read or write); twelve writes of movimientos, transferencias and recurrence confirm, skip and Undo are
  critical. Repositories report `DataError.Local` and `DataError.Unknown` through `DataFailureReporter`,
  and call `onWrite` on writes to leave a breadcrumb.
- `core.reporting.ErrorReporting` implements `DataFailureReporter` over an `ErrorReportSink`. It holds
  events (at most 50) until the consent preference resolves, drops them if off, sends each
  `(operation, exception type)` once per process, adds breadcrumbs (write operation keys and
  `screen:<destination>` from `TallybookNavHost`) and never throws.
- Android (`androidMain` only): `SentryErrorReportSink` over Sentry Kotlin Multiplatform 0.30.0
  (sentry-android 8.64.0). The SDK starts on the first consent resolution so events replayed from disk
  meet the stored choice. A native `beforeSend` scrub (`ReportScrub`) replaces every exception value
  with the operation name, removes messages, request and extras, keeps an allow-list of contexts and
  only the app's own breadcrumbs. While off, only problem-report events pass and cached non-problem
  envelopes are deleted. Sessions, client reports, tracing, replay, logs, screenshots and view hierarchy
  are off.
- Configuration: `tallybook.sentry.dsn` in the root `gradle.properties` (not secret; blank disables
  reporting). Release builds send to `production`; debug builds use `development` and send only with
  `-Ptallybook.sentry.debug=true`.
- iOS: `ReportingModule.ios.kt` binds a no-op sink; the shared service, switch and limit are common code.
  A sink that cannot send (`ErrorReportSink.canSendFeedback`) hides "Reportar un problema".
- Profile: `ErrorReportsSwitch` and `ProblemReportSheet` (layout in [Profile](profile.md)); the daily
  count lives in the device store (`ProblemReportRepository`) and is recorded when the send is handed
  to the SDK.

## Backup and erasure signals

`ErrorReporting` is also the `SyncTelemetry` of the backup engine, with the same consent gate and per-process
dedupe; the full list of sync events lives in the
[Google access and Drive backup](google-drive-backup.md). The erasure adds, as enums, reason
codes and counts only (never row content, amounts, names, emails, subjects, tokens, dataset or file IDs, and never
the name of the erasing device, which is shown to the person and kept out of every payload):

- `sync.erase.markerUnreadable`: a listing holds an erase marker that cannot be read (reason `marker_invalid`, a
  `count.markers`), at most once per process; the marker never erases and sync goes on.
- `sync.erase.strayRemoved`: a sweep deleted files of a marked dataset (a file count).
- `sync.erase.incomplete`: the Drive half of an erase did not finish; its reason codes include `marker_missing`
  (the marker could not be read back) and `drive_full`, next to the existing ones.
- Cycle outcome `erased_elsewhere` and breadcrumb `sync:erased.elsewhere`: a marker named this device's dataset and
  the reaction was recorded.
- Failures of the persisted reaction and of the silent resume are reported as storage operations
  (`dataset.erasedElsewhere`, `dataset.googleEraseResume`) with fixed messages.

## Verification boundaries

Host tests cover which failures are reported, the hold-until-resolved queue, once-per-session dedupe,
the switch, failed preference reads, the scrub, cached-envelope deletion, and the feedback limit across
a day change. No test reaches the network.

Accepted by the user on the Xiaomi M2012K11AG with the real DSN and `-Ptallybook.sentry.debug=true`:
a shell-forced crash arrived as a fatal issue; a movimiento save forced to fail by a database trigger
whose message held a título and a monto arrived as `movimiento.create`, critical, with that message
replaced and only app breadcrumbs; two problem reports arrived as user feedback and the third was
refused in the app; with the switch off neither a crash nor a failed save arrived; SDK
initialization off the main thread did not crash the app; the new-issue email alert reached the team
address.

Not covered: whether every problem report (not only the first issue) notifies the team, envelopes
already queued in the transport when the switch is turned off, and iOS runtime.
