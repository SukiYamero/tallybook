# Stage 1 / Task 7 — One database file per dataset

Blocks: task8. Blocked by: task6.

## Goal

`DatabaseDriverFactory` opens the database of a given dataset and can delete one; Google datasets live
where OS backup and device transfer never reach.

## Context

- Today: `DatabaseDriverFactory.createDriver()`; Android `AndroidSqliteDriver(schema, context,
  "tallybook.db")`; iOS `NativeSqliteDriver(schema, "tallybook.db")`.
- Verified with `javap -p -c` on `android-driver-2.3.2.aar` (`classes.jar`):
  `AndroidSqliteDriver(SqlSchema, Context, String, SupportSQLiteOpenHelper.Factory,
  SupportSQLiteOpenHelper.Callback, int, boolean, Long)` forwards its `boolean` (`useNoBackupDirectory`)
  to `SupportSQLiteOpenHelper.Configuration.Builder.noBackupDirectory(Z)`, and the default factory is
  `FrameworkSQLiteOpenHelperFactory`. The Google dataset therefore needs no manual open helper and
  `shared` carries no direct `androidx.sqlite:sqlite-framework` dependency.
- iOS `deleteDatabase` fails fast for every dataset: the Native driver picks its own directory, so a
  deletion path would be a guess; only stage 2 on Android deletes a Google dataset.

## Changes

- `createDriver(dataset: Dataset): SqlDriver` and `deleteDatabase(dataset: Dataset)`.
- Android: `Guest` → today's constructor and name (no behavior change). `Google` →
  `AndroidSqliteDriver(TallybookDatabase.Schema, context, "tallybook-<id>.db", useNoBackupDirectory = true)`.
  WAL stays the platform default; assert the journal mode in a test or on device.
- iOS: `Guest` as today; `Google` fails fast with an unsupported error (no dead, untestable path).
- `deleteDatabase` (caller closes the driver first): removes `-wal`, `-shm`, `-journal`, then the main
  file; missing files are success.
- Update the single current call site to `createDriver(Dataset.Guest)` (task9 replaces it).
- Tests: the sidecar-first deletion is a common function over okio `FileSystem`, tested in a temp
  directory (all files removed, order, missing files). Dataset independence is tested in task8 with a
  JDBC-backed test factory. The Android path is verified on the Xiaomi in task9 (the Google file under
  `no_backup/` appears only from stage 2; stage 1 checks the guest file is unchanged).

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
