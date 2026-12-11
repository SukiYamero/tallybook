# Stage 4 / Task 19 — Erase marker: model, packed properties, `SyncFile` variants, create, fakes, telemetry symbols, sink

Blocks: task20, task21, task22, task23, task24. Blocked by: merged tasks 1–17. Redesign: [erasure-redesign.md](../erasure-redesign.md) section 1.

## Goal

The erase marker exists as a typed value that can be written to and read from Drive's `appProperties`, with a parser that turns every malformed marker into a distinct unreadable case, so that nothing downstream can mistake a corrupt marker for an
erase, a newer app or an unreadable base. Files that name a dataset keep that attribution even when they are unreadable. No behavior changes yet: nothing writes a marker and nothing reads one.

## Context

- `SyncFile` (`core/model/sync/SyncFile.kt`: `Recognized`, `Unrecognized`, `Unreadable`), `DriveSyncFiles.kt` (`toSyncFile`, `toDriveProperties`, `MAX_PROPERTIES = 30`, `MAX_PROPERTY_BYTES = 124`), `DriveSyncRemote.create` and
  `CreateMetadataDto`, `SyncRemote`, `ListingRules.kt` (`requiresNewerApp`, `isBase`), `ListingJoin.kt` (`joinTarget`), `SyncReport.kt`, `DataOperation.kt`, `DatasetId`.
- Every exhaustive `when` over `SyncFile` breaks with the new variants (`markedDebugPoison`, `requiresNewerApp`, `unreadableChanges`, `DriveErasure`'s helpers, any the compiler finds); each is answered explicitly: a marker is never a base, a change or "a newer app".
- Thirteen test sources implement `SyncRemote`: `FakeDrive`, `SimPhone`, `SyncCycleHarness`, `DriveErasureRig`, `GoogleAccountErasureBed`, `SyncApplierTest`, `UploadVerifierTest`, `SyncFileFetcherTest`, `PoisonFilesTest`, `DriveWipeTest`,
  `AssociationCheckpointWiringTest`, `NoGoogleCallsAtStartupTest`, `GuestSessionBindingsTest`.

## Behavior

- `core/model/sync/EraseMarker.kt`: `EraseMarkerData(datasetIds: Set<DatasetId>, erasedAt: Instant, device: String?)`, constants (`ERASE_MARKER_KIND = "erase-marker"`, `MAX_MARKER_IDS = 60`, `MAX_ID_PROPERTIES = 20`, `MAX_DEVICE_CHARS = 40`,
  `MAX_DEVICE_BYTES = 100`), and `fun sanitizeDeviceName(raw: String?): String?` (trim, drop control characters, truncate to 40 characters and 100 UTF-8 bytes without splitting a code point, blank → `null`). Pure, `commonMain`.
- `SyncFile.EraseMarker(fileId, datasetIds, erasedAt, device)` and `SyncFile.UnreadableMarker(fileId, reason)`; their `toString` omit the device and the ids.
- **Lenient attribution (review I3)**: `SyncFile.Unreadable` and `SyncFile.Unrecognized` gain `datasetId: DatasetId?`, filled by `toSyncFile` whenever the `datasetId` property is present and parses, whatever else is wrong (`invalid:datasetId` or absent → `null`).
- Properties (a dedicated function next to `toDriveProperties`): `tallybookKind`, `format`, `formatVersion`, `erasedAt` (epoch milliseconds), `idCount`, `i0..i{k-1}` (ids sorted, comma-separated, packed greedily so key + value is at most 124 bytes, at most 20
  `i` properties), optional `device`. It `require`s 1 to 60 ids that pack into 20 properties (the caller maps a failure to `TooManyDatasets`, task25) and the Drive limits, before any request is made. `formatVersion` is `1`: no earlier layout shipped; a test pins
  that any change to the layout must bump it (it fails on a snapshot of the exact property keys).
- `toSyncFile` for kind `erase-marker`, in order: `formatVersion` above the app's → `Unrecognized` (the update-required path, **its `kindValue` stays `erase-marker`**); missing or below 1 → `UnreadableMarker("invalid:formatVersion")`; `idCount` missing, not an integer or outside
  1..60 → `invalid:idCount`; chunks that do not add up to `idCount`, a chunk with an empty element, or an extra `i{k}` beyond the chunks → `invalid:idCount`; an id rejected by `DatasetId.parse` **or equal to `guest`** → `invalid:ids`; a repeated id → `invalid:ids`;
  `erasedAt` missing or not a positive long → `invalid:erasedAt`. `device` goes through `sanitizeDeviceName`. Reason codes never carry a value.
- `ListingRules.kt`: `requiresNewerApp` is false for both marker variants; `isBase()` and `unreadableChanges` do not see them; `joinTarget` ignores markers (a listing of only markers is `Empty`, so a missed call site still fails safe).
- `SyncRemote.createEraseMarker(grant, id, data): GoogleApiResult<SyncFile.EraseMarker>`: the same multipart builder as `create`, body the two bytes `{}`; a retried create of an existing ID is `Conflict`. The response goes through the same properties parser, so a create
  Drive answers with properties that do not parse is a failure. No other `SyncRemote` method changes.
- **The thirteen fakes**: each gets `override suspend fun createEraseMarker(...) = unsupportedMarkerCreate()` from one shared helper in `commonTest` (a test that calls it fails loudly). Real behavior comes later in the task that needs it (assigned in the redesign's ownership list).
- Telemetry symbols (declared here, used later): `SyncEventKey.ERASE_MARKER_UNREADABLE("sync.erase.markerUnreadable")`, `ERASE_STRAY_REMOVED("sync.erase.strayRemoved")`; `SyncReasonCode.MARKER_MISSING`, `MARKER_INVALID`, `DRIVE_FULL`, `TARGET_ERASED`; `SyncCountKey.MARKERS`;
  `SyncBreadcrumb.ErasedElsewhere`; `DataOperation.ERASED_ELSEWHERE` (registry lines for the orchestrator). The Android tag scrub needs no change; a test confirms it.
- `core/data/dataset/ErasedElsewhereSink.kt`: `fun interface ErasedElsewhereSink { fun requested(owner: Dataset.Google, namedIds: Set<DatasetId>, device: String?) }` with `ErasedElsewhereSink.None`; the evidence's `toString` omits both.

## Tests (commonTest or androidHostTest, failing first)

- Round trip: properties → `toSyncFile` returns the same ids, instant and device for 1, 3, 20 and 60 ids of 36 characters (and 64-character ids pack at most 20); 61 ids fails `require`; every property fits 124 bytes; the property count is at most 26; the exact key snapshot.
- Every malformed case maps to the exact `UnreadableMarker` reason, including a repeated id, an id `guest`, a bad chunk and an extra `i{k}`; a newer `formatVersion` maps to `Unrecognized` with kind `erase-marker`; neither marker variant is `requiresNewerApp`, `isBase` or an unreadable change; reason codes contain no input value.
- **Lenient attribution**: an unreadable base with a valid `datasetId` and a missing `sha256` carries the id; with a bad `datasetId` carries `null`; an unrecognized kind with a `datasetId` carries it.
- `sanitizeDeviceName`: control characters, padding, 41 characters, a multi-byte name that would cut a code point at 100 bytes, blank and `null`.
- `joinTarget` over only markers is `Empty`; over a marker and a base is the base's dataset.
- MockEngine: `createEraseMarker` sends the exact properties and the `{}` body, treats `Conflict` as the existing file, fails on a response whose properties do not parse; a listing with a marker returns `EraseMarker`, with a corrupt one `UnreadableMarker`.
- `toString` of every new type and of the sink evidence contains neither the device name nor an id. The build compiles with no `else` added over `SyncFile`; all thirteen fakes compile.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64` and the iOS test-source compile.
