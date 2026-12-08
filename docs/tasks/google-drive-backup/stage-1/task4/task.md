# Stage 1 / Task 4 — One database file per dataset

Blocks: task5. Blocked by: task3.

## Goal

`DatabaseDriverFactory` opens the database of a given dataset and can delete one; Google datasets live
where OS backup and device transfer never reach.

## Context

- Today: `DatabaseDriverFactory.createDriver()`; Android `AndroidSqliteDriver(schema, context,
  "tallybook.db")`; iOS `NativeSqliteDriver(schema, "tallybook.db")`.
- Resolved androidx.sqlite 2.6.2 has `SupportSQLiteOpenHelper.Configuration.Builder.noBackupDirectory`
  (`FrameworkSQLiteOpenHelper` then uses `getNoBackupFilesDir`), and SQLDelight 2.3.2 exposes
  `AndroidSqliteDriver(openHelper: SupportSQLiteOpenHelper)` (checked by the architecture review with
  javap; reconfirm and record here).

## Changes

- `createDriver(dataset: Dataset): SqlDriver` and `deleteDatabase(dataset: Dataset)`.
- Android: `Guest` → today's constructor and name (no behavior change). `Google` →
  `FrameworkSQLiteOpenHelperFactory().create(Configuration.builder(context).name("tallybook-<id>.db")
  .callback(AndroidSqliteDriver.Callback(TallybookDatabase.Schema)).noBackupDirectory(true).build())`.
  WAL stays the platform default; assert the journal mode in a test or on device.
- iOS: `Guest` as today; `Google` fails fast with an unsupported error (no dead, untestable path).
- `deleteDatabase` (caller closes the driver first): removes `-wal`, `-shm`, `-journal`, then the main
  file; missing files are success.
- Update the single current call site to `createDriver(Dataset.Guest)` (task5 replaces it).
- Tests: the sidecar-first deletion is a common function over okio `FileSystem`, tested in a temp
  directory (all files removed, order, missing files). Dataset independence is tested in task5 with a
  JDBC-backed test factory. The Android path is verified on the Xiaomi in task7 (the Google file under
  `no_backup/` appears only from stage 2; stage 1 checks the guest file is unchanged).

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
