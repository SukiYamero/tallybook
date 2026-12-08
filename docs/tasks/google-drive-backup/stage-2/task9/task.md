# Stage 2 / Task 9 — `GoogleApiTransport`

Blocks: task10, task11, task14. Blocked by: stage 1.

## Goal

One small, bounded HTTP layer for Google APIs that both the existing access check and the sync
client use, sized for multi-MiB payloads, exposing Google's clock for the date check.

## Context

- `core/network/google/GoogleDriveAccessVerifier.kt` holds the current plumbing: `createGoogleHttpClient`
  (15 s request timeout, 10 s connect/socket, no redirects, `expectSuccess = false`), a 16 KiB
  response cap, string bodies, a private `requireSuccess` mapping only status codes.
- Drive errors carry a `reason` in the JSON body; retryable: 429, 403 `rateLimitExceeded` /
  `userRateLimitExceeded`, 5xx ([errors](https://developers.google.com/workspace/drive/api/guides/handle-errors)).

## Files

- `core/network/google/GoogleApiTransport.kt` (internal): origin pinned to
  `https://www.googleapis.com` (paths only, never full URLs from data); bearer per call from a
  `DriveAccessGrant`; byte-array and multipart bodies; per-call response cap; per-call timeout
  (`timeoutFor(bytes)` = 15 s + 1 s per 64 KiB, max 180 s); maps status + parsed `reason` to
  `GoogleApiError` (`Unauthorized`, `PermissionDenied`, `StorageFull` (403 `storageQuotaExceeded`,
  distinct from rate limits), `RateLimited`, `Transient`,
  `NotFound`, `Conflict`, `Configuration`, `InvalidResponse`, `Network`) with a bounded error-body
  read; `GoogleApiResult<T>` (defined here: `Success(value, serverTime: Instant?)` | `Failure(error)`)
  carries the parsed `Date` response header (`serverTime: Instant?`). The
  bearer never appears in any error or `toString`.
- Refactor `GoogleDriveAccessVerifier` onto it with unchanged behavior; its existing tests stay green
  unmodified (add cases only).
- Tests (commonTest, MockEngine through `createGoogleHttpClient`): host pinning, cap enforcement,
  timeout scaling, reason mapping table, `Date` parsing (present, absent, malformed), token absent
  from errors.

## Checks

detekt, ktfmtCheck, targeted tests, `:shared:compileKotlinIosArm64`.
