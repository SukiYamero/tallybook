# Stage 2 / Task 5 — `DriveSnapshotRemote`

Blocks: task9. Blocked by: task4, task1 (`SnapshotFile`), stage-1/task13 (evidence).

## Goal

Typed snapshot-file operations on `appDataFolder`; HTTP and Drive only, no backup policy.

## Context

Primary contracts (checked 2026-12-08): v3 has no conditional writes or ETags
([v2→v3](https://developers.google.com/workspace/drive/api/guides/v2-to-v3-reference)); a retried create
with the same pre-generated ID returns 409 if the first succeeded
([uploads](https://developers.google.com/workspace/drive/api/guides/manage-uploads)); multipart for
≤ 5 MB; `q` supports `appProperties has { key='k' and value='v' }`, `pageSize` ≤ 1000, no default
order ([search](https://developers.google.com/workspace/drive/api/guides/search-files)); ≤ 30 private
properties, 124 bytes per key+value ([properties](https://developers.google.com/workspace/drive/api/guides/properties)).
The device evidence from [stage-1/task13](../../stage-1/task13/task.md) decides the create `fields`
(`md5Checksum`, `sha256Checksum`, `size`), the 409 handling and whether the `appProperties` filter runs
server-side or client-side; apply the fallback recorded there for any behavior that did not hold.

## Files

- `core/data/backup/SnapshotRemote.kt` (common interface, consumed by task9):
  ```kotlin
  interface SnapshotRemote {
    suspend fun list(grant: DriveAccessGrant): GoogleApiResult<List<SnapshotFile>>  // every Tallybook file, all pages
    suspend fun generateId(grant: DriveAccessGrant): GoogleApiResult<String>
    suspend fun create(grant: DriveAccessGrant, id: String, metadata: SnapshotFile, bytes: ByteArray): GoogleApiResult<SnapshotFile> // as created
    suspend fun metadata(grant: DriveAccessGrant, id: String): GoogleApiResult<SnapshotFile?> // null on 404
    suspend fun download(grant: DriveAccessGrant, id: String, maxBytes: Long): GoogleApiResult<ByteArray>
    suspend fun delete(grant: DriveAccessGrant, id: String): GoogleApiResult<Unit> // 404 = success
    suspend fun setKind(grant: DriveAccessGrant, id: String, kind: SnapshotKind): GoogleApiResult<Unit> // metadata PATCH
  }
  ```
- `core/network/google/DriveSnapshotRemote.kt`: `list` uses `spaces=appDataFolder`,
  `q=(appProperties has { key='tallybookKind' and value='snapshot' } or … 'protected' or …
  'retired')` (the `has` form needs a value), plus `trashed=false`, explicit `fields`, `pageSize=1000`, and
  follows `nextPageToken` to the end; a failed page fails the whole listing. Files with missing or
  invalid properties are skipped and never deleted. `create` requests
  `fields=id,md5Checksum,sha256Checksum,size,appProperties`; on 409 it returns `Conflict` (the caller
  reconciles with `metadata`). Drive's `md5Checksum`, `sha256Checksum` and `size` stay nullable in
  `SnapshotFile`, so the stage-1/task13 verification chain is applied by the caller. Generated IDs are
  validated (`[A-Za-z0-9_-]{1,256}`).
- `core/network/google/DriveBackoff.kt`: `withDriveBackoff` retries only `RateLimited`/`Transient`,
  1 s/2 s/4 s + up to 1 s jitter, 3 attempts, cancellation-aware; injected delay and random for tests.
- Remove the stage-1 `DriveContractProbe` and its dev-tool entry (this client and its tests cover the
  same calls).
- App-level Koin module binding (Android engine; iOS compiles without a binding while Google is
  unavailable).
- Tests (commonTest, MockEngine): exact URL/query/headers/multipart body per call; multi-page listing;
  skipped foreign files; 404/409/401/403-by-reason/429/5xx; download cap; backoff schedule.

## Checks

detekt, ktfmtCheck, targeted tests, `:shared:compileKotlinIosArm64`.
