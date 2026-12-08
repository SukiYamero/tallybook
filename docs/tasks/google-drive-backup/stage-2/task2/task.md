# Stage 2 / Task 2 — `SnapshotCodec`

Blocks: task3. Blocked by: task1.

## Goal

Encode a snapshot to verifiable bytes and decode only what the database would accept, so a corrupt,
foreign or future payload never reaches a write.

## Files

- `core/model/backup/SnapshotEnvelope.kt`: `format = "tallybook.snapshot"`, `formatVersion = 1`,
  `schemaVersion`, `datasetId`, `ownerSubject`, `sourceNode`, `parentFileId?`, `revision`,
  `capturedAt`, `counts: Map<String, Int>`, `tables` (task1 rows).
- `core/data/backup/SnapshotCodec.kt`:
  ```kotlin
  class SnapshotCodec(private val maxBytes: Long = 5L * 1024 * 1024) {
    fun encode(envelope: SnapshotEnvelope): SnapshotEncodeResult // Encoded(bytes, sha256, md5) | TooLarge | NotRestorable(reason)
    fun decode(bytes: ByteArray, expected: SnapshotExpectation): SnapshotDecodeResult
  }
  data class SnapshotExpectation(val ownerSubject: String, val sha256: String?)
  ```
  Decode checks, in order, before allocating beyond the cap: size; digest (when expected); gzip/JSON
  parse; `format`; `formatVersion` and `schemaVersion` not newer than this app (else
  `UpdateRequired`); owner; counts equal row lists; unique primary keys; NOT NULL and `CHECK`
  constraints of the schema; known enum and currency codes (unknown → `UpdateRequired`); amounts as
  JSON integers only (reject floats, fractions, strings, out-of-Long); canonical stamp text; ISO date
  text. Not checked: creation-form rules and referential integrity the schema does not enforce
  (legacy dangling references are preserved). Older `schemaVersion` decodes with each added column's
  migration default. Errors name the reason only, never content.
  `encode` decodes its own output once (owner = envelope owner) and returns `NotRestorable` instead of
  bytes that could not be restored.
- Compression: check whether the resolved okio provides gzip (or deflate) in common code for Android
  and iOS Native. If yes, payloads are gzip and the cap applies to compressed bytes; if not, plain
  JSON and add "snapshot cap / resumable upload" to `docs/backlog.md`. Record the evidence here.
- Digests: okio `ByteString.sha256()`/`md5()` (declare okio explicitly in the version catalog if it
  is only transitive today; confirm common availability in the resolved version).
- Tests: a domain-derived fixture (tombstones, revived rows, `Money.MAX_MINOR_UNITS`, CLP and two-decimal
  currencies, legacy movimiento without categoría, tags on movimientos and recurrencias,
  hidden/renamed categories, transfers, budgets, correction rules) encodes and decodes equal; each
  rejection above has a case; an older-schema fixture decodes with defaults.

## Checks

detekt, ktfmtCheck, targeted host tests, `:shared:compileKotlinIosArm64`.
