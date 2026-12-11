# Stage 4 / Task 42 — Auth log no-PII tests, and narrow the lock-file catch

From the final review of increment B (J4, J8.4, J9 in part). No behavior change for users.

## Behavior and tests

- **J4.** `AndroidGoogleAccessClientTest`'s "no account data" check only covers the no-host path. Add cases with
  an attached activity (STARTED and RESUMED) and with an `ApiException` failure (status code present). Each
  asserts the captured `TallybookAuth` line contains the operation, the error and the state, and contains none of
  the test account's email, subject, display name or any token string.
- **J8.4.** In `AndroidDatabaseDriverFactory.deleteDatabase`, narrow task37's `runCatching` around the lock-file
  delete to `catch (_: IOException)`. Keep the existing test that a lock which can't be removed doesn't fail the
  deletion green.
- **J9 (part).** Add `@OptIn(ExperimentalCoroutinesApi::class)` where the compiler warns in
  `AccountDriveToolsTest`.
