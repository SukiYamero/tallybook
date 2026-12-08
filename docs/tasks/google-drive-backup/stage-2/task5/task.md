# Stage 2 / Task 5 — `SyncCodec`: envelopes and decode validation

Blocks: task6, task16, task17. Blocked by: task1, task2, task3.

## Goal

Encode base and change files to verifiable, compressed bytes and decode only what the database
would accept, so a corrupt, foreign or future payload never reaches a write.

## Files

- `core/model/sync/SyncEnvelope.kt`: `format = "tallybook.sync"`, `formatVersion = 1`,
  `schemaVersion`, `kind` (`SyncFileKind`), `datasetId`, `ownerSubject`, `node`, `createdAt` (display
  only), `counts` per table, `aggregates`; a base adds `manifest` (file IDs), `supersedes` (base IDs)
  and `contentHash` (task3).
- `core/data/sync/SyncCodec.kt`:
  ```kotlin
  class SyncCodec(private val maxBytes: Long = 5_000_000L - 64 * 1024) {
    fun encode(envelope: SyncEnvelope): SyncEncodeResult // Encoded(bytes, Digests) | TooLarge(bytes) | NotRestorable(reason)
    fun decode(bytes: ByteArray, expected: SyncExpectation): SyncDecodeResult
  }
  data class SyncExpectation(val ownerSubject: String, val datasetId: DatasetId, val sha256: String?)
  ```
  Decode checks, in order: size; digest (when expected); `gunzip` with a 64 MiB inflated cap; JSON
  parse; `format`; `formatVersion` and `schemaVersion` not newer than this app (else
  `UpdateRequired`); owner and dataset; counts equal rows; unique keys; NOT NULL and `CHECK`
  constraints; every enum-like column against this app's known values — tipo, medio_pago, frecuencia,
  origen, cuenta tipo, currency codes, categoría `icono` and `color` storage keys (unknown →
  `UpdateRequired`, because the mappers throw on them); amounts as JSON integers only; canonical stamp
  text; ISO date text; a base's `contentHash` equals `CanonicalContent.hash` of its aggregates. Not
  checked: creation-form rules and referential integrity the schema does not enforce. Older
  `schemaVersion` decodes with each added column's migration default. Errors name the reason only,
  never content. `encode` streams rows into the gzip sink, then decodes its own output once and
  returns `NotRestorable` instead of bytes that could not be restored.
- Tests: a domain-derived fixture (tombstones, revived rows, `Money.MAX_MINOR_UNITS`, CLP and
  two-decimal currencies, legacy movimiento without categoría, tags on movimientos and recurrencias,
  hidden/renamed categories, transfers, budgets, correction rules, primary currency) round-trips
  equal; each rejection has a case (including an unknown icon and an unknown color); an older-schema
  fixture decodes with defaults; reads are bounded (a counting source never reads past the caps).

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
