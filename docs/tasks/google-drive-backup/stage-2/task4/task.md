# Stage 2 / Task 4 — `GoogleApiTransport`

Blocks: task5, task6. Blocked by: stage 1.

## Goal

One small, bounded HTTP layer for Google APIs that both the existing access check and the snapshot
client use, sized for multi-MiB payloads.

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
  `GoogleApiError` (`Unauthorized`, `PermissionDenied`, `QuotaExceeded`, `RateLimited`, `Transient`,
  `NotFound`, `Conflict`, `Configuration`, `InvalidResponse`, `Network`) with a bounded error-body
  read. The bearer never appears in any error or `toString`.
- Refactor `GoogleDriveAccessVerifier` onto it with unchanged behavior; its existing tests stay green
  unmodified (add cases only).
- Tests (commonTest, MockEngine through `createGoogleHttpClient`): host pinning, cap enforcement,
  timeout scaling, reason mapping table, token absent from errors.

## Checks

detekt, ktfmtCheck, targeted tests, `:shared:compileKotlinIosArm64`.
