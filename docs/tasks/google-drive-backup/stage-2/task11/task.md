# Stage 2 / Task 11 — Silent Drive token and owner verification

Blocks: task16, task22. Blocked by: task9.

## Goal

Common code obtains a Drive token for the dataset owner without UI, proves it belongs to that owner,
and can invalidate a rejected one; sign-out no longer races an in-flight authorization.

## Context

- `AndroidGoogleAccessClient.authorizeDrive` runs inside `guarded`, which needs a resumed Activity and
  returns `Busy` while another native operation holds the mutex.
- [Android authorization](https://developer.android.com/identity/authorization): `authorize()` returns
  a token without UI when the scopes were granted (`hasResolution()` false); an application-context
  client exists; tokens are cached ~1 h; `clearToken` evicts a token. Using `clearToken` after an HTTP
  401 is our inference — stage-1/task13 records it and its fallback (`ConsentRequired`).
- Backlog "Google linking follow-ups": sign-out does not wait for an in-flight authorization.

## Files

- `GoogleAccessClient`: add
  ```kotlin
  suspend fun driveToken(account: GoogleAccount): GoogleAccessResult<DriveAccessGrant> // never presents UI
  suspend fun invalidate(grant: DriveAccessGrant)
  ```
  and `GoogleAccessError.ConsentRequired`. `Unsupported` returns `Unavailable`.
- `AndroidGoogleAccessClient`: `driveToken` uses the application-context `AuthorizationClient`, no
  Activity, not the interactive mutex; `hasResolution()` → `ConsentRequired` via a pure, unit-tested
  mapping function. `signOut` cancels and awaits any in-flight authorization before clearing state.
  Remove the backlog item when done.
- `core/data/auth/VerifiedDriveTokens.kt`: `suspend fun forOwner(owner: Dataset.Google):
  GoogleAccessResult<DriveAccessGrant>` — takes the account from the link only when the link's subject
  equals `owner.subject` (else `IdentityMismatch`), calls `driveToken`, checks UserInfo `sub` against
  `owner.subject` once per issued token through `GoogleApiTransport`, caches verified grants in memory
  keyed by subject; `invalidate` drops the cache entry too.
- Tests: fake client + MockEngine: mismatch on link subject, mismatch on `sub`, cache hit makes no
  UserInfo call, invalidate forces re-verification, `ConsentRequired` propagates.

## Checks

detekt, ktfmtCheck, targeted tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
