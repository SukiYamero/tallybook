# Stage 1 / Task 3 — Dataset identity and the retained-dataset record

Blocks: task4, task5. Blocked by: nothing.

## Goal

Typed dataset identity and the device-scoped record of the single retained Google dataset, with the
failure semantics the association and startup flows depend on.

## Files

- Create `core/model/dataset/Dataset.kt`:
  ```kotlin
  @JvmInline value class DatasetId private constructor(val value: String) {
    companion object {
      val GUEST: DatasetId
      fun parse(raw: String): DatasetId? // [a-z0-9-]{1,64}
      fun random(): DatasetId            // kotlin.uuid.Uuid, lowercase, never "guest"
    }
  }
  sealed interface Dataset {
    val id: DatasetId
    data object Guest : Dataset { override val id = DatasetId.GUEST }
    data class Google(override val id: DatasetId, val subject: String) : Dataset // id != GUEST, subject not blank
  }
  ```
  (`kotlin.jvm.JvmInline` is already used in common code by `ChangeStamp.kt`.)
- Create `core/data/dataset/RetainedDatasetRepository.kt` + `Impl` on `PreferencesFile.DEVICE`:
  ```kotlin
  data class RetainedDatasetRecord(val dataset: Dataset.Google, val guestPendingErase: Boolean)
  interface RetainedDatasetRepository {
    val record: Flow<DataOutcome<RetainedDatasetRecord?>>
    suspend fun retain(dataset: Dataset.Google, guestPendingErase: Boolean): DataOutcome<Unit> // one edit
    suspend fun clearGuestPendingErase(): DataOutcome<Unit>
    suspend fun clear(): DataOutcome<Unit> // erasure only (stage 4)
  }
  ```
  `Success(null)` means the keys are absent. A read failure, or present-but-invalid keys (bad ID,
  blank subject), is `DataOutcome.Failure` (reported via `DataFailureReporter`), never `Success(null)`.
  `retain` fails with a typed error when a record of a different subject exists; same subject and ID is
  idempotent.
- Binding in an app-level module (`di/AccountLinkModule.kt` or a new `di/DatasetModule.kt`).
- Tests: `DatasetIdTest` (accepts/rejects, no separators, random never guest), repository tests
  (absent → null, invalid → failure, IO failure → failure, retain + flag atomic in one edit, other
  owner refused, idempotent same owner).

## Checks

detekt, ktfmtCheck, targeted host tests, `:shared:compileKotlinIosArm64`.
