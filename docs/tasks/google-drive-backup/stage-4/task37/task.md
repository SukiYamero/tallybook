# Stage 4 / Task 37 — Deleting a dataset also deletes its SQLite lock file

Found on the device run (Xiaomi and tablet, 2026-12-10). It is not user-visible. Builds on: the dataset file
deletion (`DatabaseDriverFactory.deleteDatabase`, `deleteDatabaseFiles`).

## Goal

After the app deletes a dataset's database (the Google erase, a failed join's or convergence's building file, a
discarded attempt), nothing named after that dataset remains on the phone.

## Context

- On Android, after the erase of dataset `13bfa4f7…`, a zero-byte
  `cache/data/user/0/com.kurobello.tallybook/no_backup/tallybook-13bfa4f7-….db.lck` remained. The tablet has one
  of the same kind from a failed join.
- The app code does not create it. It appears to be androidx.sqlite's process lock, which the
  `FrameworkSQLiteOpenHelper` behind `AndroidSqliteDriver` creates under `context.cacheDir`, named after the
  database path. Verify this against the resolved androidx.sqlite source for this project's version before relying
  on it. The guest has `cache/tallybook.db.lck`.
- `deleteDatabaseFiles` removes `-wal`, `-shm` and `-journal`, then the main file. It knows nothing about the
  lock.
- The stage-4 exit requires that the phone holds "no dataset, protected copy, leftover or export of the account"
  after the erase.

## Behavior

- `AndroidDatabaseDriverFactory.deleteDatabase(dataset)` also deletes that dataset's lock file at the path the
  library uses (derive it the same way the library does; don't hard-code `/data/user/0`). It does this after the
  database files, with `mustExist = false`.
  - A failure to delete the lock never fails the deletion of the dataset. Report it through the existing failure
    reporting only if there is a natural seam; otherwise ignore it. A zero-byte lock holds no data.
- Empty directories left under `cacheDir` may stay. Their names carry no dataset ID.
- The guest's deletion removes `tallybook.db.lck` the same way.
- iOS: check whether `NativeSqliteDriver` leaves any per-database sidecar besides `-wal`, `-shm` and `-journal`.
  If it does, handle it in the iOS actual. If not, say so in the report. Don't change iOS otherwise.
- Startup recovery is not extended to sweep old orphan locks. Don't add a sweep. Mention in the report whether
  one would be cheap.

## Tests (failing first)

- A test at the level the existing `DatabaseDriverFactory`/`deleteDatabaseFiles` tests use, on a Robolectric
  context or the device-test source set if that is where the Android factory is tested:
  - create a Google dataset through the real driver factory, open it so the lock exists, close it, then call
    `deleteDatabase`;
  - assert that no file whose name contains the dataset ID remains under `filesDir`, `noBackupFilesDir` or
    `cacheDir`;
  - confirm the test fails on the current code.
- Another dataset's files and lock, and the guest's, are untouched.
