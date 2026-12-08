# Stage 1 / Task 7 — One database file per dataset

Blocks: task8. Blocked by: task6.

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
- Verified against the resolved artifacts (`./gradlew :shared:dependencies`, then `javap` on the Gradle
  cache jars): `androidx.sqlite:sqlite:2.6.2` declares
  `SupportSQLiteOpenHelper.Configuration.Builder.noBackupDirectory(boolean)`, and
  `androidx.sqlite:sqlite-framework:2.6.2` (`FrameworkSQLiteOpenHelper`, `FrameworkSQLiteOpenHelperFactory`)
  resolves the file through `SupportSQLiteCompat.Api21Impl.getNoBackupFilesDir(Context)`.
  `app.cash.sqldelight:android-driver:2.3.2` declares `AndroidSqliteDriver(SupportSQLiteOpenHelper)` and
  `AndroidSqliteDriver.Callback(SqlSchema, AfterVersion...)`. `sqlite-framework` is not on `shared`'s
  compile classpath through `android-driver`, so `androidMain` depends on it directly
  (`androidx-sqlite-framework`, same 2.6.2 as the resolved version).
- iOS `deleteDatabase` fails fast for every dataset: the Native driver picks its own directory, so a
  deletion path would be a guess; only stage 2 on Android deletes a Google dataset.

## Changes

- `createDriver(dataset: Dataset): SqlDriver` and `deleteDatabase(dataset: Dataset)`.
- Android: `Guest` → today's constructor and name (no behavior change). `Google` →
  `FrameworkSQLiteOpenHelperFactory().create(Configuration.builder(context).name("tallybook-<id>.db")
  .callback(AndroidSqliteDriver.Callback(TallybookDatabase.Schema)).noBackupDirectory(true).build())`.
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
