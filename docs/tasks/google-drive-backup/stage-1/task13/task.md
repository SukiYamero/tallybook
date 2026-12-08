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

## Evidence and fallbacks (fill in after the run)

- md5/sha256/size on create: _result_. Verification chain, decided now: `md5Checksum` + `size` →
  else `sha256Checksum` + `size` (compared with the SHA-256 the coordinator already computes) → else a
  metadata re-read for `size` plus a download and local SHA-256 comparison (+2 requests per cycle).
  Staged reconciliation uses the same chain. stage-2/task15 implements the chain behind one
  `verifyUpload` step so only the selected branch differs; the README budget states the result.
- 409 on retried ID: _result_. If not 409, reconciliation relies on `metadata(id)` before any retry.
- `appProperties has` in `appDataFolder`: _result_. If unsupported, list all `appDataFolder` files and
  filter on `appProperties` client-side (still paginated).
- `clearToken` + re-authorize: _result_. If no fresh token, a 401 maps to `ConsentRequired` (user
  taps Reconnect).

## Checks

detekt, ktfmtCheck, targeted test, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`;
the run on the Xiaomi with the user's linked account (consent by the user if the 7-day Testing grant
expired).
