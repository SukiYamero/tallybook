# Error Reporting Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Crashes and unexpected storage failures on Android reach Sentry (named by operation, critical
writes tagged), a Profile switch turns reports off, and "Reportar un problema" sends up to two
feedback messages a day.

**Architecture:** Repositories report through a small common interface at the two existing funnels;
a common `ErrorReporting` service applies consent, once-per-session dedupe and breadcrumbs, and
forwards to a platform `ErrorReportSink` (Sentry on Android, no-op on iOS). The Sentry SDK is an
`androidMain`-only dependency, so the iOS framework links nothing new.

**Tech Stack:** Kotlin 2.4.10, Compose Multiplatform 1.11.1, Koin 4.2.2, DataStore, Sentry Kotlin
Multiplatform SDK (Android artifact), SQLDelight 2.3.2.

**Spec:** `docs/superpowers/specs/2026-11-19-error-reporting-design.md`

## Global Constraints

- Code, identifiers, tests, comments in English; domain vocabulary stays Spanish.
- Comments only for a non-obvious "why" (AGENTS.md).
- Never `Dispatchers.*` directly; inject `CoroutineDispatcher`. Read "today" through `CivilToday`.
- No Android/iOS imports in `commonMain`; platform code only behind `expect`/`actual` or Koin
  platform modules.
- Never send montos, títulos, descripciones, category/account/tag names, sentences, learned rules,
  the installation node id or any database value. `sendDefaultPii` off; no screenshots, no view
  hierarchy, no replay, no tracing, no ordinary logs.
- Never report `DataError.InvalidInput`, domain outcomes or `CancellationException`.
- The DSN is a versioned Gradle property, never in `local.properties`; a blank DSN disables
  reporting. No Sentry auth token anywhere in the repo.
- Never edit `iosApp.xcodeproj/project.pbxproj`; iOS keeps building with no Xcode change.
- Copy per `docs/wording.md`: `values` (es, tú), `values-es-rAR` (voseo), `values-en`,
  `values-pt-rBR`. Fixed `es` copy: card "Tus movimientos se guardan en este dispositivo.", switch
  "Enviar reportes de errores", row "Reportar un problema".
- Every Kotlin task ends green on `./gradlew :shared:testAndroidHostTest detekt ktfmtCheck`, plus
  `:androidApp:assembleDebug` and `:shared:compileKotlinIosSimulatorArm64` when it touches build,
  DI, UI or platform code.

## Review Focus

- A storage exception whose message quotes SQL with a monto and a título: nothing of either leaves
  the device (Task 3 scrub test).
- The same write failing on every tap in one session: one report, not one per tap (Task 2).
- Switch turned off while reports are queued offline: queued reports are dropped, nothing is sent
  later (Task 2 gate test, Task 3 sink clears its cache).
- Third problem report on the same day, and the first one after midnight: refused, then allowed
  (Task 5, across a `CivilToday` change).
- A reporting call that throws inside the SDK: the save result the person sees is unchanged
  (Task 2: the service swallows sink failures; test with a throwing sink).

---

### Task 0: Docs

**Files:**
- Create: `docs/tasks/error-reporting.md` (from `docs/tasks/_template.md`: context linking the spec,
  one wave per task below, verification lines)
- Commit the spec and this plan.

- [ ] **Step 1: Write `docs/tasks/error-reporting.md`.**
- [ ] **Step 2: Commit** — `git add docs && git commit -m "docs: design and plan error reporting"`

### Task 1: Name every storage operation and report failures from the funnels

**Files:**
- Create: `shared/src/commonMain/kotlin/com/kurobello/tallybook/core/model/DataOperation.kt`
- Create: `shared/src/commonMain/kotlin/com/kurobello/tallybook/core/data/DataFailureReporter.kt`
- Modify: `core/data/LocalDataOperation.kt`, `core/data/FlowDataOperation.kt`, every repository that
  calls them (`Movimiento`, `Categoria`, `Cuenta`, `Etiqueta`, `Transferencia`, `Recurrencia`,
  `Presupuesto`, `CorreccionFrase`, `Saldo`, `StoredChangeStamp`, `StoredDefaultCuenta`,
  `RereadingQueries`, `export/DatabaseMovimientoExportSource`), `AppPreferencesRepositoryImpl`,
  `InstallationIdRepositoryImpl`, `di/RepositoryModule.kt`, `di/PreferencesModule.kt`,
  `di/ExportModule.kt` as needed
- Test: `shared/src/androidHostTest/.../core/data/DataFailureReportingTest.kt`,
  `shared/src/commonTest/.../core/model/DataOperationTest.kt`

**Interfaces:**
- Produces:
  - `enum class DataOperation(val key: String, val kind: OperationKind, val critical: Boolean)` and
    `enum class OperationKind { READ, WRITE }`. One entry per public repository method that reaches a
    funnel; `key` is `<entity>.<action>` (lower camel action), e.g. `movimiento.create`.
  - `critical = true` exactly for: `movimiento.create`, `movimiento.createAll`, `movimiento.update`,
    `movimiento.delete`, `movimiento.restore`, `transferencia.create`, `transferencia.update`,
    `transferencia.delete`, `transferencia.restore`, `recurrencia.confirm`, `recurrencia.skip`,
    `recurrencia.undo`. Every other entry is `false`.
  - `interface DataFailureReporter { fun onWrite(operation: DataOperation); fun onFailure(operation: DataOperation, cause: Throwable) }`
    with `companion object { val None: DataFailureReporter }` (does nothing).
  - `runLocalDataOperation(dispatcher, failures: DataFailureReporter, operation: DataOperation, block)`:
    calls `failures.onWrite(operation)` before `block` when `kind == WRITE`, and
    `failures.onFailure(operation, error)` on the existing `DataError.Local` path (never on
    `CancellationException`).
  - `Flow<T>.asLocalDataOutcome(failures: DataFailureReporter, operation: DataOperation)`: reports in
    its `catch`, same rules.
  - Each repository impl takes `failures: DataFailureReporter = DataFailureReporter.None` as its
    last constructor parameter; DI passes `get<DataFailureReporter>()`. Until Task 2 registers the
    real one, `RepositoryModule` binds `single<DataFailureReporter> { DataFailureReporter.None }`.

- [ ] **Step 1: Write failing tests.**
  - `DataOperationTest.keysAreUniqueAndShaped` — all keys unique and match `^[a-z]+\.[a-z][A-Za-z]*$`.
  - `DataOperationTest.criticalSetIsExact` — the set of critical keys equals the list above.
  - `DataFailureReportingTest` (host, in-memory SQLite like `PresupuestoRepositoryTest`):
    - `` `a failed movimiento insert reports movimiento create once` `` — close the driver, call
      `insert`, assert the fake received exactly `onWrite(MOVIMIENTO_CREATE)` then
      `onFailure(MOVIMIENTO_CREATE, any)` and the outcome is `Failure(DataError.Local)`.
    - `` `a cancelled operation is not reported` ``.
    - `` `a failing observe flow reports its read operation` `` (one `asLocalDataOutcome` site).
    - `` `koin wires one reporter into every repository` `` — start the real modules with a fake
      `DataFailureReporter` registered, close the database, call one write on Movimiento,
      Transferencia and Recurrencia, assert each reached the fake.
- [ ] **Step 2: Run** `./gradlew :shared:testAndroidHostTest --tests '*DataOperation*' --tests '*DataFailureReporting*'` — expect compile failure / FAIL.
- [ ] **Step 3: Implement** the types, funnel signatures and every call site; `AppPreferencesRepositoryImpl`
  and `InstallationIdRepositoryImpl` report their `DataError.Local` paths with their own operations.
- [ ] **Step 4: Run** the focused tests, then `./gradlew :shared:testAndroidHostTest detekt ktfmtCheck` — all PASS.
- [ ] **Step 5: Commit** — `feat: name storage operations and report their failures`

### Task 2: Common reporting service, consent and breadcrumbs

**Files:**
- Create: `shared/src/commonMain/.../core/reporting/ErrorReportSink.kt`, `ErrorReporting.kt`,
  `ReportedFailure.kt`
- Create: `shared/src/commonMain/.../di/ReportingModule.kt` (`expect val errorReportSinkModule: Module`
  plus the common `ErrorReporting` binding); `androidMain`/`iosMain` actuals bind a no-op sink for
  now (Task 3 replaces Android's)
- Modify: `core/model/AppPreferences.kt` (`errorReportsEnabled: Boolean = true`),
  `core/data/AppPreferencesRepository(.kt, Impl.kt)` (`suspend fun setErrorReportsEnabled(enabled: Boolean): DataOutcome<Unit>`,
  key `error_reports_enabled`, absent = true), `di/AppModules.kt`, `di/RepositoryModule.kt` (bind
  `DataFailureReporter` to `ErrorReporting`), the navigation host where the current destination
  changes (`core/ui/navigation/TallybookNavHost.kt`)
- Test: `shared/src/commonTest/.../core/reporting/ErrorReportingTest.kt`, extend the preferences
  repository test

**Interfaces:**
- Produces:
  - `data class ReportedFailure(val operation: DataOperation, val cause: Throwable)`.
  - `interface ErrorReportSink { fun setEnabled(enabled: Boolean); fun breadcrumb(message: String); fun capture(failure: ReportedFailure); suspend fun sendFeedback(feedback: ProblemReport, includeContext: Boolean): Boolean }`
    — `setEnabled(false)` must also drop anything still queued.
  - `data class ProblemReport(val message: String, val email: String?)` (in `core.model`).
  - `class ErrorReporting(sink: ErrorReportSink, preferences: AppPreferencesRepository, scope: CoroutineScope) : DataFailureReporter`
    - collects `errorReportsEnabled` (failure or uninitialized preferences count as enabled) and
      calls `sink.setEnabled`;
    - `onWrite` → `sink.breadcrumb(operation.key)`; `onFailure` → `sink.capture` once per
      `(operation, cause::class)` per process;
    - `fun navigated(destination: String)` → `sink.breadcrumb("screen:$destination")`;
    - `suspend fun sendProblemReport(report: ProblemReport): Boolean` → `sink.sendFeedback(report, includeContext = enabled)`;
    - any exception thrown by the sink is caught and dropped (`@Suppress("TooGenericExceptionCaught")`
      with the why).
  - The navigation host calls `navigated` with a stable destination name (a lookup from
    `Destination` to name, not `toString()`).

- [ ] **Step 1: Write failing tests** in `ErrorReportingTest` with a recording fake sink and a fake
  preferences flow: `enabledByDefaultWhenPreferenceAbsent`, `turningOffDisablesSink`,
  `sameOperationAndCauseTypeCapturedOnce`, `differentCauseTypeCapturedAgain`,
  `writeAddsBreadcrumb`, `readAddsNoBreadcrumb`, `throwingSinkDoesNotPropagate`,
  `problemReportWithoutContextWhenDisabled`; preferences test `errorReportsEnabledRoundTrips`.
- [ ] **Step 2: Run** focused tests — FAIL.
- [ ] **Step 3: Implement**; the application scope comes from DI (reuse an existing app-scope
  binding if one exists, otherwise `CoroutineScope(SupervisorJob() + default dispatcher)` bound once).
- [ ] **Step 4: Run** `./gradlew :shared:testAndroidHostTest :androidApp:assembleDebug :shared:compileKotlinIosSimulatorArm64 detekt ktfmtCheck` — PASS.
- [ ] **Step 5: Commit** — `feat: route failures through a consent-aware reporting service`

### Task 3: Sentry on Android

**Files:**
- Modify: `gradle/libs.versions.toml` (`sentry-kmp`; resolve under the evidence gate in
  `docs/README.md`: 0.30.0 is the newest (2026-11-17), 0.29.0 the previous; pin the newest that
  builds with Kotlin 2.4.10 and record the evidence in the task report), `shared/build.gradle.kts`
  (dependency in `androidMain` only), root `gradle.properties` (`tallybook.sentry.dsn=` blank),
  `androidApp/build.gradle.kts` (`buildConfigField`s `SENTRY_DSN`, `SENTRY_ENVIRONMENT`
  = `production`/`development`, `SENTRY_ENABLED` = true for release, true for debug only when
  `-Ptallybook.sentry.debug=true`), `androidApp/src/main/AndroidManifest.xml` (INTERNET),
  `TallybookApplication.kt`, `shared/src/androidMain/.../di/KoinInit.android.kt`
  (`initKoinAndroid(context, config: ErrorReportingConfig)`)
- Create: `shared/src/commonMain/.../core/reporting/ErrorReportingConfig.kt`
  (`data class ErrorReportingConfig(val dsn: String, val environment: String, val enabled: Boolean, val release: String)`),
  `shared/src/androidMain/.../core/reporting/SentryErrorReportSink.kt`,
  `shared/src/androidMain/.../core/reporting/ReportScrub.kt`; `androidMain` actual of
  `errorReportSinkModule` binds the Sentry sink when `config.enabled && dsn.isNotBlank()`, else no-op
- Test: `shared/src/androidHostTest/.../core/reporting/ReportScrubTest.kt`

**Interfaces:**
- Consumes: `ErrorReportSink`, `ReportedFailure`, `ProblemReport` (Task 2).
- Sentry options: DSN, environment, release, `sendDefaultPii = false`, no tracing/replay/
  screenshots/view hierarchy; `beforeSend` applies `ReportScrub` and returns `null` while disabled
  unless the event is a problem report; `beforeBreadcrumb` keeps only breadcrumbs the app added.
- `capture` sends the cause with tags `operation`, `kind`, `critical`. Version, device, OS and
  locale come from the SDK's default contexts; the theme is not sent (the sink has no preferences).
- The spec's "action" breadcrumbs ("save tapped") are realized as the write operation's key added
  by `onWrite` just before it runs, so no ViewModel needs the reporter.
- `sendFeedback` captures a message event tagged `problem_report=true` (no breadcrumbs when
  `includeContext` is false) and attaches the feedback via the SDK's current user-feedback API
  (`captureUserFeedback` in 0.28+; confirm in the pinned version).
- `ReportScrub`: every exception value/message in an event is replaced by the operation key (or
  removed); event message, request, user, extra and contexts carrying app data are removed.

- [ ] **Step 1: Write failing test** `ReportScrubTest` — `` `a storage message with a monto and a título leaves neither` ``:
  build an event from `SQLiteConstraintException("INSERT ... 'Almuerzo' 12345")`, scrub, assert no
  string field contains `Almuerzo` or `12345` and the type and frames remain. If the SDK's event
  types cannot be constructed in host tests, make `ReportScrub` operate on the strings it rewrites
  and test that seam; state which in the report.
- [ ] **Step 2: Run** `./gradlew :shared:testAndroidHostTest --tests '*ReportScrub*'` — FAIL.
- [ ] **Step 3: Implement** the sink, config wiring and build fields.
- [ ] **Step 4: Run** `./gradlew :shared:testAndroidHostTest :androidApp:assembleDebug :shared:compileKotlinIosSimulatorArm64 detekt ktfmtCheck` — PASS; confirm the iOS framework task did not
  pull Sentry (`./gradlew :shared:dependencies --configuration iosSimulatorArm64CompileKlibraries`
  shows no `sentry`).
- [ ] **Step 5: Commit** — `feat: send crashes and storage failures to Sentry on Android`

### Task 4: Profile card and switch

**Files:**
- Modify: `feature/profile/ui/ProfileScreen.kt` (`LocalDataCard` without title, body
  `profile_local_body`; new last element of the scrolling column: `TallybookSwitchRow` "Enviar
  reportes de errores"), `feature/profile/viewmodel/ProfileUiState.kt`
  (`errorReportsEnabled: Boolean`), `ProfileViewModel.kt` (`ProfileActions.onErrorReportsChanged(enabled: Boolean)`
  → `setErrorReportsEnabled`), strings in the four locales (remove `profile_local_title`, rewrite
  `profile_local_body`, add `profile_error_reports`)
- Test: `ProfileViewModelTest` (extend), the existing Profile resources host test (extend)

- [ ] **Step 1: Failing tests** — `errorReportsSwitchReflectsPreference`,
  `togglingErrorReportsWritesPreference`, `failedWriteKeepsPreviousValue` (follow how theme writes
  handle failure); resources: new key present in all four locales, `profile_local_title` gone.
- [ ] **Step 2: Run** focused — FAIL. **Step 3: Implement.** **Step 4: Run** full Kotlin checks + assemble — PASS.
- [ ] **Step 5: Commit** — `feat: let people turn error reports off`

### Task 5: Report a problem

**Files:**
- Create: `shared/src/commonMain/.../core/model/ProblemReportLimit.kt`
  (`const val PROBLEM_REPORTS_PER_DAY = 2`; `fun canSendProblemReport(sent: ProblemReportCount?, today: LocalDate): Boolean`;
  `data class ProblemReportCount(val date: LocalDate, val count: Int)`),
  `core/data/ProblemReportRepository(.kt, Impl.kt)` over the device DataStore
  (`named(PreferencesFile.DEVICE)`; `suspend fun count(): DataOutcome<ProblemReportCount?>`,
  `suspend fun recordSent(today: LocalDate): DataOutcome<Unit>`),
  `feature/profile/ui/ProblemReportSheet.kt`
- Modify: `ProfileScreen.kt` (row with `Lucide.Bug` and "Reportar un problema" in the About section,
  after the version), `ProfileUiState`/`ProfileViewModel` (sheet kind `ProblemReport`; draft
  message ≤ 1,000 chars, optional email validated; `onSendProblemReport()`), the feedback queue
  (`ManagementSubject.ProblemReport` + a `Sent` presentation) so the confirmation snackbar shows after
  the sheet hides, strings in four locales (title, field labels, Send, limit line, confirmation)
- Test: `ProblemReportLimitTest` (common), `ProblemReportRepositoryTest` (host),
  `ProfileViewModelTest` (extend)

**Interfaces:**
- Consumes: `ErrorReporting.sendProblemReport(report): Boolean` (Task 2), `CivilToday`.
- The count is recorded when `sendProblemReport` returns (offline included); a `false` return keeps
  the sheet open with an error line and records nothing.

- [ ] **Step 1: Failing tests** — `firstAndSecondAllowedThirdRefused`, `newDayResetsCount`
  (count for yesterday = 2 → allowed today), `emptyMessageCannotBeSent`, `overLongMessageRejected`,
  `invalidEmailRejectedBlankAllowed`, `sendRecordsCountAndQueuesConfirmation`,
  `limitReachedDisablesSendAndShowsLine`, `sinkFailureKeepsSheetOpenAndRecordsNothing`.
- [ ] **Step 2: Run** focused — FAIL. **Step 3: Implement.** **Step 4: Run** full Kotlin checks, assemble, iOS compile — PASS.
- [ ] **Step 5: Commit** — `feat: let people report a problem`

### Task 6: Docs and device acceptance

**Files:** `docs/stack.md` (Sentry, pinned version, Android-only for now), `docs/business-logic.md`
(new "Error reporting" section: what is reported, privacy, switch, limit), `docs/features/error-reporting.md`
+ row `IN_PROGRESS` in `docs/features/README.md`, `docs/backlog.md` (iOS end-to-end item gains:
link Sentry Cocoa via Xcode, real iOS sink, dSYM upload).

- [ ] **Step 1: Docs**, commit `docs: describe error reporting`.
- [ ] **Step 2: Device acceptance (controller with the user, needs the user's Sentry project, its
  DSN in `gradle.properties`, and an issue alert emailing the team's address)** on the Xiaomi with `-Ptallybook.sentry.debug=true`: forced crash;
  forced storage failure while creating a movimiento arrives as `movimiento.create`,
  `critical=true`, with breadcrumbs and no user values; two problem reports arrive and the third is
  refused; with the switch off nothing arrives.
