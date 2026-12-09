# Stage 4 / Task 19 — Erase marker: model, properties, `SyncFile` variants, create, telemetry symbols, sink

Blocks: task21, task22, task23, task24. Blocked by: merged tasks 1–17. Redesign: [erasure-redesign.md](../erasure-redesign.md#1-the-drive-erase-marker).

## Goal

The erase marker exists as a typed value that can be written to and read from Drive's `appProperties`, with a parser that
turns every malformed marker into a distinct unreadable case, so that nothing downstream can mistake a corrupt marker for
an erase, a newer app or an unreadable base. No behavior changes yet: nothing writes a marker and nothing reads one.

## Context

- `SyncFile` (`core/model/sync/SyncFile.kt`: `Recognized`, `Unrecognized`, `Unreadable`), `DriveSyncFiles.kt`
  (`toSyncFile`, `toDriveProperties`, `MAX_PROPERTIES = 30`, `MAX_PROPERTY_BYTES = 124`), `DriveSyncRemote.create` and
  `CreateMetadataDto`, `SyncRemote`, `ListingRules.kt` (`requiresNewerApp`, `isBase`), `ListingJoin.kt` (`joinTarget`),
  `SyncReport.kt`, `DataOperation.kt`, `DatasetId`.
- Every exhaustive `when` over `SyncFile` breaks with the new variants: `markedDebugPoison`, `requiresNewerApp`,
  `unreadableChanges`, `DriveErasure`'s helpers and any the compiler finds. Each is answered explicitly (none of them may
  treat a marker as a base, a change or "a newer app").

## Behavior

- `core/model/sync/EraseMarker.kt`: `data class EraseMarkerData(datasetIds: Set<DatasetId>, erasedAt: Instant, device:
  String?)` and its constants (`ERASE_MARKER_KIND = "erase-marker"`, `MAX_MARKER_IDS = 20`, `MAX_DEVICE_CHARS = 40`,
  `MAX_DEVICE_BYTES = 100`). `fun sanitizeDeviceName(raw: String?): String?`: trim, remove control characters, truncate to 40
  characters and to 100 UTF-8 bytes (never splitting a code point), blank → `null`. Pure, in `commonMain`.
- `SyncFile.EraseMarker(fileId, datasetIds, erasedAt, device)` and `SyncFile.UnreadableMarker(fileId, reason)`. Their
  `toString` omit `device` and the ids (a report, log or assertion message may print them).
- `toDriveProperties` for a marker (a separate function): `tallybookKind`, `format`, `formatVersion`, `erasedAt` (epoch
  milliseconds), `idCount`, `d0..d{n-1}` (ids sorted, so the file is deterministic), optional `device`. It `require`s 1 to
  20 ids and the Drive limits, before any request is made.
- `toSyncFile` for kind `erase-marker`, in this order: `formatVersion` newer than the app → `SyncFile.Unrecognized` (the
  existing update-required path); `formatVersion` missing or below 1 → `UnreadableMarker("invalid:formatVersion")`;
  `idCount` missing, not an integer or outside 1..20 → `invalid:idCount`; a missing `d{i}` → `missing:d{i}`; a `d{i}` that
  `DatasetId.parse` rejects → `invalid:d{i}`; any `d{k}` with `k >= idCount` → `invalid:idCount`; `erasedAt` missing or not a
  positive long → `invalid:erasedAt`; duplicate ids → `invalid:idCount`. `device` is run through `sanitizeDeviceName`. The
  reason codes never carry a value.
- `ListingRules.kt`: `requiresNewerApp` is false for both marker variants; `isBase()` and `unreadableChanges` do not see
  them; `joinTarget` ignores markers (a listing of only markers is `Empty`, handled in task21 through the hidden listing, but
  the pure function also answers `Empty` for a list of only markers so a missed call site still fails safe).
- `SyncRemote.createEraseMarker(grant, id, data: EraseMarkerData): GoogleApiResult<SyncFile.EraseMarker>`: the same multipart
  builder as `create`, body the two bytes `{}`; a retried create of an existing ID is `Conflict`, as for sync files. The
  response is parsed through the same properties path, so a create that Drive answers with properties that do not parse is a
  failure, not a success. No other `SyncRemote` method changes.
- Telemetry symbols declared here and used later (no behavior): `SyncEventKey.ERASE_MARKER_UNREADABLE("sync.erase.markerUnreadable")`,
  `ERASE_STRAY_REMOVED("sync.erase.strayRemoved")`; `SyncReasonCode.MARKER_MISSING`, `MARKER_INVALID`; `SyncCountKey.MARKERS`;
  `SyncBreadcrumb.ErasedElsewhere`; `DataOperation.ERASED_ELSEWHERE` and `ERASE_MARKER` (registry lines for the
  orchestrator). The Android tag scrub allow-list needs no change (the keys follow the existing `count.<code>` scheme); a
  test confirms it.
- `core/data/dataset/ErasedElsewhereSink.kt`: `fun interface ErasedElsewhereSink { fun requested(owner: Dataset.Google,
  device: String?) }` with `ErasedElsewhereSink.None`. Its evidence type's `toString` omits both values.

## Tests (commonTest or androidHostTest, failing first)

- Round trip: `toDriveProperties` → `toSyncFile` returns the same ids, instant and device for 1, 2 and 20 ids; 21 ids fails
  `require`; every generated property fits 124 bytes with 64-character ids; property count at most 26.
- Every malformed case above maps to the exact `UnreadableMarker` reason; a newer `formatVersion` maps to `Unrecognized`
  (and `requiresNewerApp` is true for it); neither marker variant is `requiresNewerApp`, `isBase` or an unreadable change; the
  reason codes contain no id, device name or number from the input.
- `sanitizeDeviceName`: control characters, leading and trailing space, 41-character names, a multi-byte name that would cut
  a code point at 100 bytes, blank and `null`.
- `joinTarget` over only markers is `Empty`; over a marker plus a base is the base's dataset.
- MockEngine: `createEraseMarker` sends the exact properties and the `{}` body, treats `Conflict` as the existing file, fails on
  a response whose properties do not parse; a listing containing a marker returns `EraseMarker` and a corrupt one
  `UnreadableMarker`.
- `toString` of every new type and of the sink evidence contains neither the device name nor an id.
- Exhaustive `when` sweep: the build compiles with no `else` added over `SyncFile`.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
