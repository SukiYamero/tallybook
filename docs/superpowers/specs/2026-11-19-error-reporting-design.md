# Error reporting — design

Status: delivered.

## Intent

When the app fails, the team should find out instead of the user suffering it in silence. The case
that matters most is the core one: a person cannot create a movimiento. Today every storage failure
already becomes a `DataError` at two repository funnels (`runLocalDataOperation`,
`FlowDataOperation`) and the screen shows a message, but nobody outside the phone ever learns about
it, and a crash leaves no trace at all.

The app also gets a way for a person to say "something is wrong" in their own words, which reaches
the team with the technical context attached.

## Goals

- Crashes on Android reach Sentry with a readable stack trace, app version and device model. iOS
  gets a no-op reporter behind the same interface for now (see "iOS" below).
- Unexpected storage failures (`DataError.Local`, `DataError.Unknown`) reach Sentry as non-fatal
  errors that name the operation that failed and whether it was a write.
- Failures writing movimientos or transfers (create, edit, delete, Pagado/skip of a recurrence,
  transfer, card payment) are tagged critical, so they can be filtered and alerted on first.
- A new issue in Sentry emails the team's address.
- Profile has a switch, on by default, to stop sending error reports.
- Profile has "Report a problem": a short form whose text reaches Sentry as user feedback, limited to
  two per device per day.
- Nothing a person entered or owns ever leaves the device in a report.

## Non-goals (this version)

- Ordinary logs, info/debug logging, or a logging library (Kermit stays a stack decision for later).
- Usage analytics, performance tracing, profiling, session replay, screenshots.
- Remote banner, kill switches or forced updates.
- Replying to the person from inside the app.
- Symbol upload for minified Android builds (release minification is off today) and iOS dSYM upload
  (belongs to the iOS end-to-end pass).

## Anti-goals

- Sending montos, títulos, descripciones, category or account names, dictated or typed sentences,
  learned rules, the installation node id, or any database value. A report that leaks one of these
  is a failure even if everything else works.
- Reporting expected outcomes: invalid input (`DataError.InvalidInput`), a monto above the cap, a
  duplicate budget, an unknown categoria, a rejected cuenta, cancellation. These are the app working.
- A reporting path that can itself crash the app, block the UI, or change what the person sees.
- Flooding the quota: the same failure repeated within one app session, or feedback spam.

## Constraints

- Kotlin Multiplatform, Compose Multiplatform 1.11.1, Kotlin 2.4.10; reporting is called from
  `commonMain` through an interface; the SDK lives behind it. No `if (platform)` in shared logic.
- Sentry free Developer plan: 5,000 errors per month, 30-day retention, email alerts, one user.
  Excess events are dropped, so the design must not waste the quota.
- No backend of our own. The DSN is not a secret and may be versioned; it never goes in
  `local.properties`. Any Sentry auth token (only needed for symbol upload, out of scope) would be a
  secret and must never be committed.
- `iosApp.xcodeproj/project.pbxproj` is never edited by hand. If linking the Sentry Cocoa SDK needs a
  change to the Xcode project, the user makes it in Xcode; the builder documents the exact steps.
- iOS must keep compiling (`:shared:compileKotlinIosSimulatorArm64`); iOS runtime evidence belongs to
  the backlog's iOS end-to-end item. Android runtime evidence on the confirmed physical Xiaomi.
- Version-sensitive API: apply the evidence gate in `docs/README.md` (resolved version, primary
  source, proof at the integration point, run on target). Sentry labels its Compose Multiplatform
  support experimental.

## Approaches

| Decision | Considered | Picked |
| --- | --- | --- |
| Service | **Sentry** (official KMP SDK on top of its native Android/iOS SDKs; most proven for crashes; errors only). PostHog (official KMP SDK 0.x; one tool for errors, analytics and flags later; error tracking newer). Firebase Crashlytics (no official iOS KMP support). Datadog (enterprise pricing). OpenTelemetry Kotlin (no KMP crash capture yet, needs a receiving server). Measure.sh (self-hosted). | **Sentry**, chosen by the user after checking the free plan |
| What is sent | Errors and crashes only, filtered in the app. Errors plus ordinary logs. | **Errors only**, chosen by the user |
| Consent | On by default with a switch in Profile. Ask on first launch. Always on. | **On by default with a switch**, chosen by the user |
| Problem reports | **In-app form sent to Sentry as user feedback** (limit enforceable, technical context attached, no address exposed, no backend). Open the phone's mail app prefilled (limit not enforceable, address exposed, needs a mail app). Send mail through a mail service (a key inside the app could be extracted and abused). | **In-app form to Sentry**, chosen by the user |

## What gets reported

**Crashes.** Uncaught exceptions on Android and iOS, as captured by the SDK.

**Non-fatal errors.** Every place that turns a platform exception into `DataError.Local` or
`DataError.Unknown` reports it once: the two funnels and the remaining direct catch sites
(`AppPreferencesRepositoryImpl`, `InstallationIdRepositoryImpl`, and any other the builder finds that
produces `Local`/`Unknown`). `DataError.InvalidInput` and domain outcomes are never reported.

Each non-fatal report carries:

- the operation, as a stable name `<entity>.<action>` (for example `movimiento.create`,
  `presupuesto.history`), so the issue says what failed without reading the stack. The builder
  enumerates the names from the repository methods (designer's call: every public repository method
  that reaches a funnel gets one);
- `kind`: read or write;
- `critical: true` for writes of movimientos and transfers (the list in Goals), false otherwise;
- the exception type and stack trace of the cause.

**Breadcrumbs.** Screen changes (destination names) and the names of user actions on the critical
paths ("save tapped"), never their arguments, so an issue shows the steps before it.

**Context.** App version, build, OS version, device model, locale, light/dark theme. Sentry's
anonymous install id may be used; the app's own installation node id is never sent.

## Privacy rules

- `sendDefaultPii` off; no user, no IP-derived user, no screenshots, no view hierarchy.
- Exception messages from storage can quote SQL or values: a report keeps the exception type and
  stack frames and replaces or drops any message that could contain a value. The builder decides the
  mechanism (for example a `beforeSend` scrub) and proves it with a test that feeds a message
  containing a monto and a título and asserts neither leaves.
- Breadcrumbs are built only from an allow-list of destination and action names.

## Avoiding noise

- In the app, the same operation failing with the same exception type is reported once per app
  session.
- Sentry groups repeats into one issue; the team sets one email alert for new issues and may add a
  filtered alert for `critical:true`.
- Debug builds send nothing by default. A deliberate, documented switch (for example a Gradle
  property passed on the command line) lets a debug build send to a `development` environment so the
  device verification can run; release builds send to `production`.
- The app's own code never sends ordinary logs.

## The switch in Profile

The "Tus datos" card loses its title and keeps one line (the user's wording); the card is revisited
with the Drive settings later:

> Tus movimientos se guardan en este dispositivo.

The switch sits at the very end of Profile, below everything else:

> [switch] Enviar reportes de errores

- `es-AR`: same sentence ("se guardan" has no voseo form); switch "Enviar reportes de errores".
- `en`: "Your movimientos are stored on this device." / "Send error reports" — the builder writes
  `en` and `pt-BR` per `docs/wording.md` (idiomatic, not literal; `en` says "transactions" the way the
  rest of the `en` copy does).
- The switch is on by default, stored in the existing app preferences, and takes effect immediately:
  off means no event leaves the device and reports still waiting to be sent are dropped; on resumes
  without restarting the app. Designer's call: the SDK stays initialized (its crash handler
  installed) and a gate before sending discards everything while the switch is off; re-initializing
  or uninstalling the SDK is not required.

The card's current title ("Guardados en este dispositivo") is removed, as the user confirmed; the
section heading "Tus datos" stays.

## Report a problem

- A row in Profile near "Acerca de", with a bug icon (Lucide `Bug`) and the label "Reportar un
  problema", opens a sheet built like the other editor sheets (`TallybookSheetForm`).
- Fields: what happened (required, up to 1,000 characters) and an optional email for a reply,
  validated as an email. Send and Cancel in the footer.
- On send, the text goes to Sentry as user feedback (the KMP SDK's feedback API; resolve the current
  name, `captureUserFeedback` or its successor, under the evidence gate) with the same context and
  breadcrumbs as an error. The person sees a short confirmation snackbar.
- Two sends per device per calendar day (`CivilToday` at the moment of sending), counted in app
  preferences when the feedback is handed to the SDK (offline included), not on delivery. When the limit is
  reached the row stays visible and the sheet explains, in a calm line, that another report can be
  sent tomorrow; Send is disabled.
- Sending without a connection: the SDK keeps the feedback and sends it later; the confirmation says
  it was received, not that it arrived.
- It works even when the error-report switch is off: the person is explicitly choosing to send this
  one message. In that case it carries the text, optional email, app version and device model, and no
  breadcrumbs. (Builder's call how to send one feedback without enabling crash capture.)
- The text the person writes is their own choice to share; the app adds nothing else of theirs.

## iOS

Designer's call: linking the Sentry Cocoa SDK would need an Xcode project change that only the user
can make, and iOS runtime work is deferred to the backlog's iOS end-to-end pass. So `iosMain` ships a
no-op reporter now, the iOS app keeps building and launching with no Xcode change, and wiring the
real iOS reporter (with the user's Xcode step and dSYM upload) becomes part of that pass. The shared
interface, filtering, scrub, switch and feedback limit are common code and already cover iOS.

## DSN and environments

Designer's call: one Sentry project, environments `development` and `production`. The DSN is a
versioned build constant (not `local.properties`). A blank DSN means reporting is disabled and the
app behaves exactly as today, so the work can be built and tested before the DSN exists; the Xiaomi
verification step needs the real DSN.

## Prerequisites from the user

- A Sentry account and project (Kotlin Multiplatform), its DSN, and the alert email set to the
  team's address for reports. Account creation and the email are the user's. Needed before the
  device verification, not before building.

## Verification

- Host tests: which `DataError`s are reported and which are not; once-per-session dedupe; the scrub
  of messages; the switch turning capture off and on; the feedback limit across a day change; the
  reporter is an interface with a fake in tests, so no test reaches Sentry.
- Xiaomi, with the documented debug switch: a forced crash, a forced storage failure while creating a
  movimiento (arrives tagged critical with its operation name and breadcrumbs, no user values), a
  feedback sent and the third of the day refused, and with the switch off nothing arrives.
- `./gradlew :shared:testAndroidHostTest :androidApp:assembleDebug :shared:compileKotlinIosSimulatorArm64 detekt ktfmtCheck`.

## Docs to update

`docs/stack.md` (Sentry decision and version), `docs/business-logic.md` (what is reported, privacy,
the switch, the feedback limit), a feature doc and its row in `docs/features/README.md`,
`docs/wording.md` only if new glossary terms appear.

## Left to the builder

The SDK version and its compatibility with Kotlin 2.4.10 and Compose Multiplatform 1.11.1; how the
reporter interface is wired through Koin; how operation names reach the funnels (a parameter, a
wrapper, or the repository method); the scrub mechanism; how the Sentry Cocoa SDK is linked on iOS
(documenting any Xcode step for the user); the debug switch's exact form; package layout; the
`en`/`pt-BR` strings.
