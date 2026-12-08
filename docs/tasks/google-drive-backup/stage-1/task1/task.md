# Stage 1 / Task 1 — `dataset_preference` table and `MonedaPrincipalRepository`

Blocks: task2. Blocked by: nothing.

## Goal

Add the dataset-scoped, stamped home of the primary currency and its repository, fully tested, without
wiring any consumer yet (task2 makes it the source of truth behind a bridge).

## Context

- [README — Dataset-scoped state](../../README.md#dataset-scoped-state-lives-in-the-datasets-database);
  [Change stamps and tombstones](../../../../business-logic.md#change-stamps-and-tombstones).
- Schema is version 13 today (`12.sqm` + `databases/13.db`; `verifyMigrations = true` in
  `shared/build.gradle.kts`). Repositories follow `runLocalDataOperation` / `asLocalDataOutcome` with an
  injected IO dispatcher, `ChangeClock` and `DataFailureReporter` (see `CorreccionFraseRepositoryImpl`).

## Files

- Create `sqldelight/.../core/database/DatasetPreference.sq`: `dataset_preference(id INTEGER NOT NULL
  PRIMARY KEY CHECK (id = 1), moneda_principal TEXT NOT NULL, updated_at TEXT NOT NULL)`; queries
  `selectDatasetPreference`, `insertDatasetPreferenceIfAbsent`, `updateMonedaPrincipal`.
- Create `13.sqm` (same `CREATE TABLE`, no data) and the generated `databases/14.db` (discover the
  SQLDelight task that generates it from the wrapper's task list).
- Modify `ChangeStamp.sq` `selectMaxChangeStamp`: add `dataset_preference.updated_at`.
- Create `core/data/MonedaPrincipalRepository.kt` + `MonedaPrincipalRepositoryImpl.kt`:
  ```kotlin
  interface MonedaPrincipalRepository {
    val monedaPrincipal: Flow<DataOutcome<Moneda?>> // null until initialized
    suspend fun initialize(initial: suspend () -> Moneda): DataOutcome<Unit> // SEED stamp, keeps an existing row
    suspend fun set(moneda: Moneda): DataOutcome<Unit> // next() stamp; equal value writes nothing
  }
  ```
  An unknown stored code is a `DataOutcome.Failure` (reported), never a silent default.
- New `DataOperation` keys; one binding appended to `di/RepositoryModule.kt` (unused until task2).
- Tests (androidHostTest, in-memory SQLDelight): initialize writes SEED once and keeps an existing
  row; `set` stamps with `next()` and raises `selectMaxChangeStamp`; equal value is a no-op (no stamp);
  unknown code fails; `DatabaseSchemaTest` migrates 13 → 14 without loss.
- Revision coverage (locks in the rule that child-link changes touch the root stamp): adding and
  removing a tag on an existing movimiento, and on an existing recurrencia, through the real
  repositories, each raise `selectMaxChangeStamp`; so does deleting an etiqueta that has links.

## Checks

`./gradlew detekt ktfmtCheck`, targeted host tests then `:shared:testAndroidHostTest`,
`:shared:compileKotlinIosArm64`.
