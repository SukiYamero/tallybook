# Stage 4 / Task 4 — iOS guest database path: `exists` and `deleteDatabase`

Blocks: task14. Blocked by: —.

## Goal

On iOS the guest database can be found and deleted, sidecars first, so guest erasure works there.
Backlog item "iOS guest `deleteDatabase`" is closed by this task.

## Context

- `IosDatabaseDriverFactory` opens the guest with `NativeSqliteDriver(TallybookDatabase.Schema,
  databaseFileName(dataset))`; the native driver chooses its own directory, so `deleteDatabase` throws
  `UnsupportedOperationException` and `exists(dataset)` answers `true` for the guest without looking.
- `deleteDatabaseFiles(fileSystem, path)` (commonMain, `DatabaseFiles.kt`) already deletes `-wal`,
  `-shm`, `-journal` before the main file with okio; Android uses it.
- External-API gate ([docs/README.md](../../../../README.md)): resolve the SQLDelight native driver and
  its `co.touchlab:sqliter-driver` version from the resolved dependency graph (not memory), read that
  artifact's public API (sources jar or klib metadata) for how a database file's directory is chosen and
  whether it exposes a public path or delete function, and record both in the task's As built.

## Behavior

- Resolve the directory the native driver really uses for a database name, preferring the library's
  own public API (its path or `deleteDatabase` helper) over a hard-coded `NSSearchPath` guess; if it
  exposes none, compute the path exactly as that version does and pin it with a test of the formula
  plus the device evidence below. The existing installs' database must not move: the path is derived,
  never changed (no `extendedConfig` base path override).
- `IosDatabaseDriverFactory.exists(Guest)` checks the real file; `deleteDatabase(Guest)` deletes the
  sidecars and then the main file through `deleteDatabaseFiles` with an okio `FileSystem.SYSTEM` path
  (iOS is a Native target; okio supports it). A Google dataset still throws the unsupported error (iOS
  holds none); `googleDatasetIds()` stays empty.
- **A wrong path must never report success.** `deleteDatabase(Guest)` resolves the main file's path and
  records whether it existed, deletes sidecars then the main file, and then checks: it throws (so the guest
  erase fails visibly and is retried) when the file still exists afterwards, and also when it did not exist
  beforehand although this factory opened the guest and has not deleted it since (a path that never held
  the opened database). The factory keeps an `openedGuest` flag: **set by `createDriver(Guest)`, cleared by
  a `deleteDatabase(Guest)` that succeeded** (the file is gone) — so a retry of the guest erase, when step 2
  already deleted the file and a later step failed, finds the file absent with the flag clear and succeeds,
  and a later `createDriver(Guest)` sets it again. A process that never opened the guest may also find the
  file absent and succeed (already deleted). `exists(Guest)` uses the same resolved path. Prefer the
  library's own delete API (it knows its own directory) and still make the same before/after assertions; the
  iPhone evidence below confirms the resolved path is the real one.
- The caller closes the driver first (the controller already does, `scope.close()`); deleting an open
  database is not attempted.
- Path resolution lives in a small internal function with a host-testable pure part (formula from a
  base directory and a name) so the iOS test source set can assert it without a simulator.

## Tests

- iOS/common test source with okio's `FakeFileSystem` (commonTest, runs on the host): `deleteDatabase` throws
  when the main file survives the delete, throws when it was absent although the factory opened the guest,
  succeeds when it was present and is gone, succeeds when absent in a process that never opened it; **delete → a later step fails → retry**: the second
  `deleteDatabase` succeeds (flag cleared by the first) and a `createDriver` afterwards re-arms the check;
  sidecars go first.
- iOS test source (compiles under `:shared:compileKotlinIosArm64` and the iOS test compile; no simulator
  run, per AGENTS.md): the pure path formula and the sidecar list.
- Host (`androidHostTest`) tests of `deleteDatabaseFiles` already cover the sidecar order; add none.
- iPhone acceptance — **deferred by the user's decision (2026-12-09) to the backlog item "iOS physical end-to-end"**; kept here for that run (the user's device, one confirmed device; Xcode run with the shared `TEAM_ID`): launch
  with some guest data, erase through task14's entry (until then, call the factory from a temporary
  debug hook that is removed before the task is reported), relaunch → empty guest; Xcode › Window ›
  Devices and Simulators › the iPhone › app › Download Container shows no `tallybook.db`, `-wal` or
  `-shm` before the reopen and one fresh `tallybook.db` after. If the iOS 26.5 platform or the iPhone
  is missing (backlog "iOS physical end-to-end"), stop that step, report it, and keep the compile and
  unit evidence; task14's iPhone step inherits the same stop.

## Checks

detekt, ktfmtCheck, `:shared:compileKotlinIosArm64`, `:shared:testAndroidHostTest` (nothing regresses),
`:androidApp:assembleDebug`; `xcodebuild -project iosApp/iosApp.xcodeproj -scheme iosApp -sdk iphoneos
build` when the toolchain is available.

## As built

- Resolved from the Gradle graph: `app.cash.sqldelight:native-driver` 2.3.2 → `co.touchlab:sqliter-driver`
  1.3.3 (iosarm64 and iossimulatorarm64 klibs). `klib dump-metadata` shows a public
  `DatabaseFileContext.databasePath(databaseName, datapathPath)` and `deleteDatabase(name, basePath)`;
  `dump-ir` shows the driver opens `databasePath(name, extendedConfig.basePath)` and that
  `NativeSqliteDriver(schema, name)` leaves `basePath` null, so the file is
  `<NSApplicationSupportDirectory>/databases/<name>`.
- The factory takes the path from `databasePath(name, null)` (never a copied formula). The library's own
  `deleteDatabase` is not used: it deletes the main file before `-journal`/`-shm`/`-wal` and ignores failures, which
  breaks the sidecars-first rule and cannot prove the result.
- The verified delete is `ResolvedDatabaseFile` (commonMain, so `commonTest` runs it on the host); the iOS factory
  owns one for the guest and calls `markOpened()` in `createDriver(Guest)`. Tests use okio `FileSystem.SYSTEM` on a
  temporary directory with `ForwardingFileSystem`, as `DatabaseFilesTest` does (`okio-fakefilesystem` is not a
  dependency). `NativeDatabasePathTest` (iosTest) pins the path to the Application Support formula; it needs a
  simulator to run and none is installed here.
- Not run: the iPhone acceptance, which belongs to the orchestrator.
