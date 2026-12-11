# Stage 3 / Task 8 — `SyncFileFetcher`: download, verify, decode and screen other devices' files

Blocks: task11. Blocked by: task1.

## Goal

The I/O half of applying: turn a list of listed files into decoded, verified envelopes (or a precise
reason each could not be read), without touching the database. The applier (task11), and through it
the cycle (task13) and the join (task14), use it.

## Context

- [README — Drive layout](../../README.md#drive-layout) (integrity, unreadable files) and
  [Sync cycle](../../README.md#sync-cycle) step 4. `OwnerDrive` (token proven for the owner, 401
  retry, backoff), `SyncCodec.decode(bytes, SyncExpectation(subject, datasetId, sha256))` (checks the
  digest, owner, dataset, key order, counts and, for a base, its `contentHash`),
  `CompactionFold.envelope` (the same download + decode for compaction; this task does not replace
  it).
- `SyncDecodeError`: `DigestMismatch`, `WrongOwner`, `WrongDataset`, `UpdateRequired`, the rest are
  malformed or invalid content.

## Behavior

- `core/data/sync/SyncFileFetcher.kt` (internal, no dataset-scope state, so a private join can build
  one over `OwnerDrive`):
  ```kotlin
  internal class SyncFileFetcher(drive: OwnerDrive, codec: SyncCodec) {
    suspend fun fetch(files: List<SyncFile.Recognized>, serverTime: Instant): FetchOutcome
  }
  internal sealed interface FetchOutcome {
    data class Fetched(val results: List<FetchResult>) : FetchOutcome  // in the order of [files]
    data class DriveFailure(val call: DriveCall<*>) : FetchOutcome       // token or Drive error: the caller maps it with its context
    data class UpdateRequired(val fileId: String) : FetchOutcome
  }
  internal sealed interface FetchResult {
    val file: SyncFile.Recognized
    class Ok(file, val envelope: SyncEnvelope) : FetchResult
    class Missing(file) : FetchResult                         // 404 by ID
    class Unreadable(file, val reason: QuarantineReason, val code: SyncDecodeError?, val maxStampMillis: Long? = null) : FetchResult
  }
  ```
- Per file, sequentially (a joiner holds at most the files of one batch): `download` with the
  codec's byte cap; `404` → `Missing`; any other Drive error stops with `DriveFailure`. Decode with
  the file's own `datasetId` as expectation (an absorbed former-dataset file, task16/task21, decodes
  against its own ID). Then:
  - `DigestMismatch` → download once more and decode again (a transient transport corruption must not
    quarantine a good file); a second mismatch is `Unreadable(DigestMismatch)`;
  - `UpdateRequired` → `FetchOutcome.UpdateRequired` (stops the whole fetch; nothing is quarantined,
    the device pauses with "Update the app");
  - `WrongOwner` / `WrongDataset` → `Unreadable(WrongOwner)`; every other decode failure →
    `Unreadable(DecodeFailed)`;
  - the decoded `kind` must equal the listed one and a base's stored `manifestSha256` must equal
    `manifestDigest(envelope.base.manifest)`; otherwise `Unreadable(DecodeFailed)`;
  - `StampBound.exceeds(envelope.aggregates, serverTime)` → `Unreadable(FutureStamp)` carrying the maximum root stamp millis (task1 stores it so the quarantine releases itself).
- Nothing is persisted and nothing is reported here: the caller quarantines, pauses and reports, so
  the fetcher is testable with a fake remote only.

Tests (fake `SyncRemote`, real `SyncCodec`): a good change and a good base fetched in order; a 404 in
the middle is `Missing` and the others still fetch; a corrupted body once → refetched and `Ok`
(digest), twice → `Unreadable(DigestMismatch)`; a decode failure; a wrong-owner file; a file of a
newer format stops with `UpdateRequired` and fetches nothing after it; a stamp one minute above `StampBound.limit` →
`FutureStamp` (the result carries the maximum stamp millis for the quarantine entry), one minute below →
`Ok`; a base whose manifest digest disagrees with the listing →
`Unreadable`; kind mismatch; a 5xx after backoff → `DriveFailure`; no file content or ID appears in
any exception message.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
No device-visible change.
