# Stage 1 / Task 13 — Drive contract probe on the device

Blocks: stage-2/task10, stage-2/task15 (their verification step depends on the evidence). Blocked by:
nothing; runs in wave A.

## Goal

Prove on the Xiaomi, before anything is built on them, the four Drive/auth behaviors stage 2 relies
on, using non-financial bytes in the linked account's `appDataFolder`, and record the results.

## Behaviors to record

1. A multipart create in `appDataFolder` with `fields=id,md5Checksum,sha256Checksum,size,appProperties`
   returns `md5Checksum` (and/or `sha256Checksum`) and `size` matching the local bytes.
2. Repeating the same create with the same pre-generated ID returns 409 and no second file.
3. `files.list` with `spaces=appDataFolder` and `q=appProperties has { key='tallybookKind' and
   value='probe' }` returns the probe file (also check right after the create, to observe listing lag);
   also record whether a key-only form (`appProperties has { key='tallybookKind' }`) is accepted, and
   whether an `or` of two `has` clauses works, since stage 2 must also list unknown future kinds.
4. `clearToken` on the current token followed by a new `authorize()` returns a working token (a
   request with the cleared token is also tried and its status recorded).
5. Drive responses carry a `Date` header (stage 2's clock check compares the device clock with it).

## Implementation

- Debug-only developer tool, reachable only when `developmentToolsEnabled` is true (next to the UI
  catalog entry). It uses the linked account and the existing interactive `authorizeDrive` from a tap
  (no consent UI if already granted), `createGoogleHttpClient` and plain Ktor calls in
  `core/network/google/DriveContractProbe.kt`. Files carry `tallybookKind=probe`, contain a fixed
  non-financial JSON, and are deleted at the end (and at the start, if a previous run left any).
- Output: a result list on screen (no tokens, no emails) and one `Logcat` line per behavior.
- The probe is removed in stage-2/task10 once `DriveSyncRemote` and its tests cover the same calls.
- Tests: MockEngine test of the probe's request sequence (so it is reviewed code, not a script).

## Evidence and fallbacks

Run on 2026-12-08 on the Xiaomi (debug build of the stage-1 branch at 8ac01ec7, the user's linked
account, grant still valid so no consent UI); screen and `adb logcat -s DriveProbe` agree.

- md5/sha256/size on create: **confirmed** — status 200, `md5Checksum`, `sha256Checksum` and `size`
  all match the local bytes, `appProperties` echoed. Verification chain, decided now: `md5Checksum` + `size` →
  else `sha256Checksum` + `size` (compared with the SHA-256 the coordinator already computes) → else a
  metadata re-read for `size` plus a download and local SHA-256 comparison (+2 requests per cycle).
  Staged reconciliation uses the same chain. stage-2/task15 implements the chain behind one
  `verifyUpload` step so only the selected branch differs; the README budget states the result.
  Selected branch: `md5Checksum` + `size`, no extra request.
- 409 on retried ID: **confirmed** — 409, one probe file listed afterwards. If not 409, reconciliation relies on `metadata(id)` before any retry.
- `appProperties has` in `appDataFolder`: **value form confirmed** (found right after the create, so no
  listing lag in this run, and after the duplicate attempt); **key-only form rejected (HTTP 400)**; an
  `or` of two value clauses works. Since the key-only form is the only server-side way to also match
  unknown future kinds, the fallback applies: stage-2/task10 lists `appDataFolder` without `q`
  (paginated, `trashed=false`) and classifies every file by its `appProperties` client-side; a file
  without `tallybookKind` (for example Moneta's, if a project is reused) is skipped, never read or
  deleted. Still one request per 1,000 files.
- `clearToken` + re-authorize: **confirmed** — `clearToken` ok, the cleared token still answered 200
  (Google revokes it lazily), re-authorize returned a different token that answered 200. If no fresh token, a 401 maps to `ConsentRequired` (user
  taps Reconnect).
- `Date` header: **confirmed** — 11 of 11 replies carried a parseable `Date`; device − server = 0 s.
- Cleanup: no probe file left.

## Checks

detekt, ktfmtCheck, targeted test, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`;
the run on the Xiaomi with the user's linked account (consent by the user if the 7-day Testing grant
expired).
