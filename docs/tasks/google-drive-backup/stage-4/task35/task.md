# Stage 4 / Task 35 — Debug "Wipe Drive" with no dataset open

Found on the device run (2026-12-10). Debug builds only. User approval: a one-time wipe of Tallybook's hidden
appDataFolder files on the test account, every dataset and every marker. The run is blocked without this.

## Goal

The debug Sync tools "Wipe Drive" works when the link is Google but no dataset is open. It deletes every
Tallybook file in the linked account's appDataFolder (every dataset, plus markers), then lists again and shows
that the folder is empty.

## Context

- `SyncToolsViewModel.onDeleteDriveFiles` (arm, then run) → `SyncToolsBackend.deleteDatasetDriveFiles` →
  `OwnerDrive.deleteDatasetFiles` (`core/data/sync/debug/DriveWipe.kt`). Today it deletes only the open
  dataset's files plus markers. It requires `hasGoogleDataset`, and the backend lives in the dataset Koin
  scope (`SyncDebugModule`).
- The device case: the link is Google, Drive holds an old dataset the app cannot join (a newer schema), so
  no dataset ever opens, and the wipe is unreachable.
- The association inspection already reads the linked account's Drive before any dataset exists. Reuse that
  path (tokens for the linked subject, `SyncRemote.list`, `deleteFiles`) instead of inventing a new client.
- `DebugOnlyReferencesTest` enforces that debug code is referenced only from `core/data/sync/debug/`,
  `feature/synctools/` and `di/SyncDebugModule.kt`. Keep it that way. `appModulesFor(developmentToolsEnabled
  = false)` must not bind any of it.

## Behavior

- New debug action, "Wipe all Drive files" (debug-only English labels like the rest of Sync tools; no
  resources in the four locales unless the screen already uses them). It is enabled when the link is Google,
  with or without an open dataset, and nothing is running. Same arm-then-run pattern as the existing wipe.
- It lists the raw appDataFolder of the linked account and deletes every Tallybook file in it: recognized
  files of any dataset, unreadable files, unrecognized files, erase markers and the access-check file. A
  Tallybook file is one the listing returns, that is, one with a `tallybookKind`; `DriveSyncRemote.list`
  drops files without it, so a file another app left there is never deleted. It stops at the first failure
  and reports `Deleted(count)` / `Failed(outcome, deleted)` as `DriveWipe` does. Then it lists again and
  reports how many Tallybook files remain (expected 0).
- The wipe is armed for the account linked at that moment. It runs only while the effective link (the stored
  link unless an erasure still owes its sign-out) is that same account; otherwise it fails without calling
  Drive (`account_changed`, or `no_google_link` when there is no Google link), and any change of the linked
  account disarms it.
- It does not go through the sync coordinator: an open dataset's sync can upload again during the wipe.
- It touches nothing local: no dataset files, records, prefs, sync state or link.
- Sync tools must be reachable on the device when no dataset is open. Today it is reached from a button on
  Home ("Sync tools", visible in debug). Make sure the screen opens and the new action works in that state.
  The dataset-only actions stay disabled.
- Logs: counts and codes only (`sync:debug:...`). No file IDs, dataset IDs or emails.

## Tests (failing first)

- ViewModel: with a Google link and no dataset, the new action is enabled, arms on the first call and runs
  on the second. With a guest link it is disabled.
- Wipe over a `FakeDrive` holding two datasets' files, a marker, an unreadable file and an unrecognized
  file. All are deleted and the re-list count is 0. A failure midway reports `Failed` with the deleted count.
- Nothing local changes: the wipe class takes the link and Drive only, no local store.
- An A to B switch, or Google to guest and back, while armed never wipes; an owed sign-out never lets it run.
- `DebugOnlyReferencesTest` and `SyncToolsBindingsTest` still pass. The release module set binds none of it.
