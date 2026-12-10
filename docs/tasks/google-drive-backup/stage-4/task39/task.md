# Stage 4 / Task 39 — Interactive Google calls wait for the activity to resume

Found on the device run (nubia tablet, 2026-12-10, step 9). Approved by the parent session (not user-visible).

## Goal

An interactive Google call that starts while the app's activity is briefly not RESUMED (just after a Google
screen closed) waits for it to resume instead of failing with `Unavailable`. Interactive auth failures leave an
Info-level log line with no personal data, so the cause can be seen on a device.

## Context

- `OwnerReauthentication.confirm()` calls `client.signIn()` and then, as soon as the subject matches,
  `client.authorizeDrive()`.
- `AndroidGoogleAccessClient.guarded {}` returns `GoogleAccessError.Unavailable` at once when
  `host?.takeIf { it.isPresentable() }` is null, which includes "not RESUMED yet".
- On the tablet (large-screen assisted sign-in: `GoogleSignInActivity`, then a translucent
  `CredentialChooserActivity`), the credential arrived at .655 and MainActivity only reached RESUMED at .687.
  Google logged no `AuthorizeOperation`: the app refused locally, and the erase showed
  `google_access_error_unavailable`. On the phone, `AuthorizeOperation` follows sign-in by 125 ms and works.

## Behavior

Two commits, in this order, so the device can show the failure before the fix.

**Commit A, the log (no behavior change):**
- When an interactive `guarded {}` operation fails, log one `android.util.Log.i` line under a fixed tag (e.g.
  `TallybookAuth`). It names the operation (`signIn`, `authorizeDrive`, `signOut` or the existing equivalents),
  the `GoogleAccessError` category, and the host state at failure: the lifecycle state name, or `none`, plus
  `finishing` and `destroyed` flags.
- It never logs an account, email, subject, token, display name or status message text. A numeric
  `ApiException.statusCode` is fine.
- Info level so that devices with `log.tag=I` show it. Keep it in release, since it holds no personal data.
- Note it in "As built", and check it against the
  telemetry rules in `docs/tasks/google-drive-backup/README.md`. If those rules forbid release logs, make it
  debug-only and say so.

**Commit B, the fix (approach revised by the parent after commit A was specified):**
- `OwnerReauthentication.confirm()` keeps `signIn()` and the subject match unchanged, then gets the Drive grant
  with the silent `driveToken(account)` and falls back to the interactive `authorizeDrive(account)` only when the
  silent result is `ConsentRequired`. Other silent failures are returned as they are. `verifier.verify` is
  unchanged. The race disappears for the common case because no Google screen is launched.
- The bounded wait below stays as the fallback for the interactive paths that remain.
- In `guarded {}` (interactive operations only, not `driveToken`'s silent path), when the host exists but is not
  yet RESUMED and not finishing or destroyed, suspend until it is RESUMED using the lifecycle's own suspending API
  (`withStateAtLeast(Lifecycle.State.RESUMED) {}` / `withResumed {}`) under
  `withTimeoutOrNull(<about 5s>)`. Then run the block.
- On timeout, finishing or destroyed: `Unavailable`, as today, with the commit-A log line.
- The wait runs on the main dispatcher. It is cancellation-safe: if the caller is cancelled (the person backs
  out), the wait ends with cancellation and nothing runs.
- The `operation` lock: decide whether the wait happens before `tryLock()`, so a waiting call doesn't block
  others needlessly, or after it, so two interactive calls can't both wait and then race. Prefer after `tryLock`,
  and justify the choice in one comment line.
- `resolve()`'s own presentability check for launching consent gets the same wait, if it can hit the same race.

## Tests (failing first)

- Robolectric (androidHostTest), with an activity driven through lifecycle states via `ActivityScenario` or
  `ActivityController`:
  - an `authorizeDrive` (fake `AuthorizationClient`) started while PAUSED, then RESUMED 200 ms later, succeeds
    and calls the client once. It fails on the current code (returns `Unavailable`, client never called);
  - never resumed within the bound: `Unavailable`, client never called;
  - the caller cancelled during the wait: cancellation propagates, the client is never called, the lock is
    released;
  - already RESUMED: no wait, the behavior is unchanged.
- The log line: a test captures it through Robolectric's `ShadowLog` and asserts its fields contain no email or
  subject from the test account.
- Existing `AndroidGoogleAccessClient` tests stay green with unweakened assertions.

## As built

Commit A (log only):
- `AndroidGoogleAccessClient.guarded` logs one `Log.i` line under tag `TallybookAuth` for every interactive
  failure (`signIn`, `authorizeDrive`): `op=<name> error=<GoogleAccessError> state=<lifecycle state|none>
  finishing=<bool> destroyed=<bool>` plus ` status=<n>` when Play services threw an `ApiException`. No account,
  subject, email, display name, token or message text. The README's telemetry rule forbids exactly those in logs
  and reports, so the line stays in release builds.
- The client's `CredentialManager` and `AuthorizationClient` are now constructor parameters (defaulting to the
  platform ones) so host tests can pass a fake.

Commit B:
- `OwnerReauthentication.driveGrant` asks `driveToken` first; only `ConsentRequired` leads to `authorizeDrive`.
- `AndroidGoogleAccessClient.guarded` calls `awaitPresentable`: when the host exists, is not finishing or
  destroyed and is not RESUMED, it suspends in `Lifecycle.withStateAtLeast(RESUMED)` under
  `withTimeoutOrNull(5s)` and re-reads the host afterwards (the activity may have been recreated). A finishing or
  destroyed host, a timeout, or a `LifecycleDestroyedException` ends as `Unavailable` with the commit-A log line.
  `resolve()` uses the same wait before launching consent. `driveToken`'s silent path is untouched.
- Lock order: the wait happens after `tryLock()`. A call that is `Busy` anyway never waits, and two interactive
  calls cannot both wait and then race for the lock. The cost is that `signOut`, which takes the same lock,
  can wait at most the 5 s bound behind a call that is still waiting for the activity.
- The host test drives a real `ComponentActivity` through lifecycle states with Robolectric and a test
  dispatcher installed as `Dispatchers.Main`, so the 5 s bound runs in virtual time.

Review follow-ups:
- `OwnerReauthentication` mirrors `VerifiedDriveTokens.checkOwner`: an `Unauthorized` verification invalidates
  the grant (under `NonCancellable`), gets the grant again (silent first, same fallback) and verifies once more;
  the second result is returned as it is.
- `awaitPresentable` waits against one 5 s deadline in a loop that re-reads the host each pass: a null or ending
  host is re-checked every 50 ms (a recreated activity attaches a replacement), a not-yet-RESUMED host is awaited
  with `withStateAtLeast`, and `LifecycleDestroyedException` loops. The check before `tryLock` still answers
  `Unavailable` at once to a call that starts with no host or an ending one.
