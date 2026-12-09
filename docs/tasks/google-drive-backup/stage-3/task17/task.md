# Stage 3 / Task 17 — Debug Sync tools for two devices

Blocks: task22, task23. Blocked by: task13.

## Goal

The Sync tools (debug builds only) show enough to compare two devices and can force the situations the
stage exit needs: the same canonical hash on both, foreign and quarantined files, a compaction held open
while the other device uploads, an association held open for the two-copies race, and the poison files
(future stamp, newer format, unreadable base) together with the means to remove them again. Release builds
contain none of it.

## Context

- Stage-2 task26 (`core/data/sync/debug`, `feature/synctools`, `di/SyncDebugModule.kt`): inspector
  (`inspectListing`, `LocalSyncSnapshot`), overrides (`SyncOverrides`: threshold, compact now, delay at a
  checkpoint, force hash mismatch), `DriveWipe`, `GoogleSyncToolsBackend`. Bound only when the platform
  entry enables development tools.
- `DriveWipe` ("Delete this dataset's Drive files") deletes only the `SyncFile.Recognized` files of this
  dataset: it cannot remove an `Unrecognized` (newer-format) or `Unreadable` file, nor a Recognized file of
  another dataset. Poison files therefore need their own delete action.
- The production `DriveSyncRemote.create` takes a `SyncFileProperties`, whose `sha256` is non-null: it
  cannot create a file with missing properties.

## Behavior

- **Readout**: the Sync tools header shows the dataset's canonical hash (first 12 hex characters of
  `SyncLocalStore.localHash().hash`), the live row counts by table (movimiento, cuenta, categoría,
  etiqueta) and the outbox size, refreshed by the existing Refresh action. Two devices that have converged
  show the same 12 characters.
- **Inspector**: `InspectedFile` shows `Own node` / `Foreign node` (compare the file's `node` with the
  installation node, not just the dataset), the role (`current`, `protection`, `absorbed`), and the state
  `quarantined (<reason code>)` / `declined`; the decision line also names `converge_to` and
  `needs_first_base`; the snapshot shows applied foreign files, quarantined count by reason and the
  pending former-dataset cleanup count. Only four-character ID suffixes appear (as today).
- **Delays**: `DelayableCheckpoints` gains `AfterApplyFetch`, `AfterApply` and every association step
  (`AssociationStep(n)`, n = 1..30, shown as "association step n"; the move uses 1–6, the join 11–17
  (task14), the convergence 21–27 (task19)), so a tester can hold the Xiaomi's association after its
  dataset is ready and before it uploads while the tablet links the same empty Drive (the two-copies
  case), or hold a compaction between acknowledgement and cleanup while the other device uploads.
- **Poison files** (three upload actions, one delete action; all debug-only, bound only by
  `syncDebugModule`):
  - "Upload a future-stamped file": a valid change file in the open dataset holding one etiqueta stamped
    **thirty minutes** ahead of Google's time (above `StampBound.RECEIVE_TOLERANCE`), under a random foreign
    node, through the production codec and `DriveSyncRemote.create`; every device that lists it must
    quarantine it (`future_stamp`) and keep working, and release it at the first cycle after about fifteen minutes.
  - "Upload a newer-format file": a change file whose `appProperties.formatVersion` is one above
    `SYNC_FILE_FORMAT_VERSION` (production `create` accepts the integer); every device that lists it
    pauses with "Update the app" (task5).
  - "Upload an unreadable base": a base file whose `appProperties` lack `sha256`. This **needs a raw
    transport call**: a debug-only function on `GoogleApiTransport` (`createRaw(token, id, properties:
    Map<String, String>, bytes)`) that creates a multipart file with arbitrary `appProperties`, because
    `SyncFileProperties` cannot express the omission. The listing reports it as an unreadable base and
    every device pauses with `choice_required` (task18/task22).
  - "Delete poison files": deletes, through `OwnerDrive.delete`, every listed file that is `Unrecognized`
    or `Unreadable`, or `Recognized` and quarantined in this database (`FutureStamp`, `DecodeFailed`,
    `WrongOwner`), after showing their count; it never deletes a good dataset file. This is the removal
    path for the three actions above (`DriveWipe` is unchanged). Run it on one device, then Back up now on
    the others (quarantine entries clear and the pause lifts at the next foreground).
  The tool states on screen that the files stay on Drive until the delete action runs.
- All of it lives under `core/data/sync/debug`, `core/network/google` (the raw create, `internal`,
  referenced only from debug code) and `feature/synctools`, bound only by `syncDebugModule`; a Koin/test
  check asserts `appModules` alone contains none of the new classes, and a source check asserts nothing
  outside `debug` calls `createRaw`. No user-facing string (debug text is English like the rest of the
  screen).

Tests (commonTest/androidHostTest): the view model formats the hash prefix and counts from a fake backend;
the inspector marks own/foreign/absorbed/quarantined/declined from fixtures; the future-stamp action
produces a file whose stamps exceed `StampBound.limit` and that the production fetcher rejects as
`FutureStamp`; the newer-format file makes `analyze` return `UpdateRequired`; the unreadable-base file
(created through `createRaw` against `MockEngine`, asserting the request body has no `sha256`) makes it
return `ChoiceRequired(UnreadableBase)`; "Delete poison files" removes exactly those three kinds and leaves a
good change, a good base and a protection base; the delay list contains the new checkpoints and association
steps 1..30; `appModules` does not bind any debug class.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:androidApp:assembleRelease` contains no
debug tools (class check on the built APK listing or the Koin test), `:shared:compileKotlinIosArm64`.
Xiaomi: the new readout shows a hash and counts that change after an edit and Refresh; the three upload
actions and the delete action behave as above on one device.
