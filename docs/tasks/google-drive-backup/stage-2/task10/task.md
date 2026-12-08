# Stage 2 / Task 10 — `DriveSyncRemote`

Blocks: task13, task15, task16, task17, task26. Blocked by: task1, task9, stage-1/task13 (evidence).

## Goal

Typed sync-file operations on `appDataFolder`; HTTP and Drive only, no sync policy.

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
server-side or client-side (decided: client-side, see `list` below); apply the fallback recorded there for any behavior that did not hold.

## Files

- `core/model/sync/SyncFile.kt` (Drive-side descriptor, owned here, consumed by task13, task15–17):
  `Recognized(fileId, kind: SyncFileKind, datasetId, node, formatVersion, sha256, contentHash?,
  manifestSha256?, supersedes: List<String>, size?, md5Checksum?, sha256Checksum?)`,
  `Unrecognized(fileId, kindValue, formatVersion?)` (unknown `tallybookKind` or a newer format) and
  `Unreadable(fileId, reason)` (a known kind with missing or invalid properties). Nothing is skipped
  silently: listing analysis decides.
- `core/data/sync/SyncRemote.kt` (common interface):
  ```kotlin
  interface SyncRemote {
    suspend fun list(grant: DriveAccessGrant): GoogleApiResult<Listing> // every file with tallybookKind, all pages, + serverTime
    suspend fun generateIds(grant: DriveAccessGrant, count: Int): GoogleApiResult<List<String>>
    suspend fun create(grant: DriveAccessGrant, id: String, properties: SyncFileProperties, bytes: ByteArray): GoogleApiResult<SyncFile.Recognized>
    suspend fun metadata(grant: DriveAccessGrant, id: String): GoogleApiResult<SyncFile?> // null on 404
    suspend fun download(grant: DriveAccessGrant, id: String, maxBytes: Long): GoogleApiResult<ByteArray>
    suspend fun delete(grant: DriveAccessGrant, id: String): GoogleApiResult<Unit> // 404 = success
  }
  data class SyncFileProperties(
    val kind: SyncFileKind, val datasetId: DatasetId, val node: String, val formatVersion: Int,
    val sha256: String, val contentHash: String?, val manifestSha256: String?, val supersedes: List<String>,
  )
  data class Listing(val files: List<SyncFile>, val serverTime: Instant?)
  ```
- `core/network/google/DriveSyncRemote.kt`: `list` uses `spaces=appDataFolder`, `trashed=false`, a
  no `q` (stage-1/task13: the key-only `appProperties has` form is rejected with 400, so only a
  client-side filter also sees unknown kinds); a file without `tallybookKind` is dropped from the
  listing (not Tallybook's, e.g. Moneta's in a reused project), any `tallybookKind` value is kept;
  explicit `fields` (`id, appProperties, size, md5Checksum,
  sha256Checksum`), `pageSize=1000`, follows `nextPageToken` to the end; a failed page fails the whole
  listing. `create` writes the `appProperties` of [README — Drive layout](../../README.md#drive-layout)
  (`sup0`…`sup7` for supersedes; ≤ 30 properties, ≤ 124 bytes each) and requests the same `fields`;
  on 409 it returns `Conflict` (the caller reconciles with `metadata`). Generated IDs are validated
  (`[A-Za-z0-9_-]{1,256}`).
- `core/network/google/DriveBackoff.kt`: `withDriveBackoff` retries only `RateLimited`/`Transient`,
  1 s/2 s/4 s + up to 1 s jitter, 3 attempts, cancellation-aware; injected delay and random for tests.
- Remove the stage-1 `DriveContractProbe` and its dev-tool entry (this client and its tests cover the
  same calls).
- App-level Koin module binding (Android engine; iOS compiles without a binding while Google is
  unavailable).
- Tests (commonTest, MockEngine): exact URL/query/headers/multipart body per call; multi-page listing;
  recognized/unrecognized/unreadable classification; 404/409/401/403-by-reason/429/5xx; download cap;
  backoff schedule; `serverTime` passed through.

## Checks

detekt, ktfmtCheck, targeted tests, `:shared:compileKotlinIosArm64`.
