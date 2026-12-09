# Stage 4 — Google erasure redesign (Drive erase marker, two dialogs, other devices react)

Status: spec, nothing implemented. It reworks the merged erasure of tasks 10, 11, 12, 15 and 16 and replaces the paused
task17 and the unexecuted task18. Written against the merged tree at `3d58ba29`. Product rules stay in
[business-logic.md](../../../business-logic.md#access-association-and-backup); the lines this redesign changes there are
listed under [Docs](#docs-task30), and only task30 edits them.

## Decisions (user, binding)

1. **Profile entry "Borrar datos"** on the linked Google account. It erases everything of THAT account: this phone's
   dataset for it and every Tallybook backup in its Drive.
2. **Two simple dialogs** (`TallybookConfirmationDialog`), then owner re-authentication (`OwnerReauthentication`), then
   the erase. They replace the explain sheet and the separate final dialog. The offline, other-files, shared-files,
   system-copies and protected-copies lines leave the UI and live only in `business-logic.md`.
3. **On success the app lands on the welcome screen** (link `Undecided`). No completion sheet, no "Abrir permisos de
   Google" link. The OAuth grant is not revoked (rule in `business-logic.md` only).
4. **Guest data is never touched by an account erasure.** This reverses task11's `alsoGuestCopy` rule: the claim is
   released and the guest file stays as is, for `Moved`, `Diverged` and `Unknown` alike.
5. **Other devices with the same account erase their local data for it by themselves** the next time they sync or
   open it, show ONE notice, and land on the welcome screen. Their unsent edits are lost (accepted). This replaces D3
   for this case; D3 stays for backups that vanish without a marker.

### Approved copy (final, es base; es-AR, en and pt-BR in task26 and task27)

| Where | es |
| --- | --- |
| Profile entry | Borrar datos |
| Dialog 1 title | ¿Borrar tus datos de Drive y de este teléfono? |
| Dialog 1 body | Vamos a eliminar tus movimientos, cuentas y categorías, y las copias de seguridad que guardamos. |
| Dialog 1 buttons | Continuar / Cancelar |
| Dialog 2 title (no body) | Esta acción no se puede deshacer. ¿Estás seguro? |
| Dialog 2 buttons | Borrar (`TallybookBusyButton`) / Cancelar |
| Notice title | Tus datos fueron borrados |
| Notice body | Se borraron desde tu otro dispositivo ({device}). |
| Notice body, no name | Se borraron desde otro de tus dispositivos. |
| Notice button | Entendido |

The notice is a dialog on the **welcome screen**, shown after the reaction's sign-out and **persisted until the person
taps "Entendido"**: a kill, a restart or a later app start shows it again.

Copy that is **not** covered by the approval and is proposed here (task23 and task26 add it; the user confirms it with
the rest): the blocking progress and failure text of the new transition `ErasedElsewhere` (es "Aplicando el borrado de
tus datos." / failed "No pudimos terminar de actualizar tus datos" + "Inténtalo de nuevo."). The refusal messages shown
when the flow cannot start are the existing `erasure_explain_offline`, `erasure_not_signed_in`, `erasure_no_retained`
and `erasure_message_could_not_start` strings, unchanged.

## What the merged code does today (the parts this redesign touches)

- `GoogleAccountErasure` (`core/data/dataset`): `preflight()` reads the record, the link, the network hint and
  `RetainedFactsReader`; `erase()` runs transition `EraseGoogleAccount`: `ErasureGate.hold` → local marker
  (`markGoogleErasePending`, checkpoint `ErasureStep(1)`) → close session + `ensureOpen(Guest)` (2) →
  `DriveErasure.erase(stagedFileIds)` (3 at the first delete, 4 at a clean result) →
  `RetainedDatasetEraser.eraseLocal(..., alsoGuestCopy = claim != None)` (5 after the files, 6 after the clear, which
  also sets `signOutPending`) → `finishOwedSignOut` (7).
- `DriveErasure` (`core/data/sync`): lists raw, deletes every Tallybook file bases-first (`inErasureOrder`), verifies with
  rounds of two empty listings `verificationGap` (5 s) apart plus ID probes, returns `Erased` or `Incomplete`. Its own
  KDoc already admits the race: "there is no distributed lock".
- Listing: `DriveSyncRemote.list` returns `Listing(files, serverTime)` of every file with `tallybookKind`, classified by
  `toSyncFile` into `SyncFile.Recognized | Unrecognized | Unreadable`. **Any `Unrecognized` kind other than
  `access-check` is read as "a newer app" and pauses the device** (`requiresNewerApp`, `joinTarget`). About a dozen
  places call `drive.call { list(it) }` directly (`CycleChecks`, `CycleApply`, `CycleMaintenance`, `SyncCompactor`,
  `CompactionCleanup`, `PrivateDriveApply`, `AssociationInspector`, `DatasetJoin.requireTarget` through `listOrThrow`,
  `DriveCopyReader`, `DriveErasure`, `GoogleAccountErasure.refusalBeforeAnything`, the debug tools).
- `CycleChecks.listing(mode)`: ready state → token → reconcile staged → list → release future stamps → clock check; then
  `ListingInspector.inspect` (`analyze`: update required, choice, `ConfirmBasesMissing` = D3, `ConvergeTo`) and
  `CycleApply`. D3 (`SyncPause.BackupsMissing`) needs the device to have applied a base, no listed base, a 404 for every
  last known base, on two consecutive cycles.
- The guest claim (`GuestClaim.None | Moved | Diverged`) is a field of the account's `RetainedRecord`.
  `GuestEraser.eraseIfBackedUp` acts only on the record holding a `Moved` claim that is not marked; `hasPendingErase`
  derives from the same record; `markGuestDiverged` writes to it; clearing the record (`retained.clear`) removes the claim.
- UI: `ErasureViewModel` (`Idle → Explain → ConfirmFinal → Authenticating → Running → Done`), `ErasureSheetHost` (explain
  sheet, final dialog, completion sheet, pending sheet), `ErasureSurfaces`, `ErasureCopy`, `ProfileErasure`.

## Design

### 1. The Drive erase marker

**Why a marker.** Another device cannot tell "the owner erased this on purpose" from "someone deleted my hidden app data
in Google's settings" by looking at missing bases, so today it can only ask (D3). A marker is a durable, listable
statement "these datasets were erased", written before anything is deleted.

**File.** One Drive file in `appDataFolder` per marker, `tallybookKind = erase-marker`, created through the same multipart
path as the other files (pre-generated ID, so a retried create answers `Conflict` = already there). Everything is in
`appProperties`, nothing in the body, so the listing already carries it (`DRIVE_FILE_FIELDS` includes `appProperties`) and
a cycle costs **zero extra requests**. The body is the fixed two bytes `{}`: an empty body risks a missing `md5Checksum` on
zero-byte files, which would break the create verification.

| Property | Value |
| --- | --- |
| `tallybookKind` | `erase-marker` |
| `format`, `formatVersion` | `SyncFileFormat.NAME`, `1` |
| `erasedAt` | epoch milliseconds, Google's server time from the pre-marker listing (`Listing.serverTime`), the device clock when absent |
| `idCount` | `n`, 1 to 20 |
| `d0` … `d{n-1}` | the erased `DatasetId`s (each at most 64 chars; key plus value at most 67 bytes, under Drive's 124-byte limit) |
| `device` | optional, the erasing device's name, at most 40 characters and 100 UTF-8 bytes |

At most 26 of the 30 allowed properties are used. With more than 20 ids (never seen in practice) the erase writes several
markers of at most 20 ids; each is complete and independent, so a kill between two of them is repaired by the resume,
which writes the ids no listed marker names yet. **Challenge to the proposal:** ids go in properties, not in a body that
must be downloaded. Markers live forever, so a body design would download every marker on every cycle (or need a
per-dataset cache table and a schema migration); properties are atomic with the file's creation and already in the
listing.

**Which ids.** The record's dataset, its `convergedFrom`, and the `datasetId` of every `Recognized` file found by the **raw
listing taken immediately before the marker**, so P2 losers and absorbed datasets are covered. A file that names no
dataset (`Unrecognized`, `Unreadable`) names none; the erasure deletes it as an anomaly, as it does today.

**The set is frozen when the marker is written.** The erasure covers the account's datasets *as they existed when its marker
was written*. A dataset created afterwards by another device (a fresh start after the marker) has a new id, is not named,
and is neither deleted by the erasure's rounds nor hidden by anyone. **Challenge to the proposal** (which deleted "every
dataset id found on Drive at erase time" without a freeze): a *resumed* erasure (marker written, interrupted, finished
days later) would otherwise delete the new dataset the person created in between on another device, which is the mirror of
"an old marker never hits a new dataset". Cost: a dataset another device created in the few seconds between the
pre-marker listing and the marker write survives, as that device's new data.

**Markers live forever; a new dataset never deletes stale markers** (agrees with the recommendation). A marker is about
600 bytes of properties. An offline device can return after months and must still find it: deleting a marker would let that
device see "no base, no marker" = D3, whose "Volver a respaldar" resurrects the erased data from a stale copy and undoes
the person's erase. No moment exists at which Drive proves every device has seen it. Only the debug "Wipe Drive" tool
(`DriveWipe`) deletes markers. If the person deletes the app's hidden data in Google's settings the markers go too, and
offline stale devices fall back to D3: the documented residual.

**Parsing (`toSyncFile`).** The kind becomes two more cases of the listing model: `SyncFile.EraseMarker(fileId,
datasetIds, erasedAt, device)` and `SyncFile.UnreadableMarker(fileId, reason)`, where `reason` is a stable code
(`missing:d1`, `invalid:idCount`, `invalid:erasedAt`; never a value). Rules:

- `formatVersion` above what the app reads → the existing `Unrecognized` path, so **Update required**: a marker this app
  cannot read might name its dataset, so it must not publish; the update reads it.
- `idCount` not an integer in 1..20, a missing `d{i}`, an extra `d{k}` beyond `idCount`, a `d{i}` that is not a valid
  `DatasetId`, or an `erasedAt` that is not a positive long → `UnreadableMarker`.
- `device` is sanitized on read as on write (trim, strip control characters, truncate to 40), never trusted.
- `UnreadableMarker` must **not** reuse `SyncFile.Unreadable` with `kind = null`: `isBase()` reads that as an unreadable
  base and would raise Choice required, a permanent block, because markers are never deleted.

**A corrupt marker never erases and is never silent.** It names no id, so no device reacts to it and nothing is hidden
because of it. Every listing that contains one raises, once per process (the existing dedupe), the event
`ERASE_MARKER_UNREADABLE` with the reason code and a count. It does **not** pause sync (the pause would be permanent). The
fallback is today's behavior: if its dataset was in fact erased, the device reaches D3 (never an automatic upload, never an
automatic erase). Only the app writes markers (`DriveErasure`), so a corrupt one is a bug or a debug plant.

**Older builds.** A build without this kind reads it as an unknown kind and pauses with "Update required": it uploads
nothing. That is a safe degradation in a mixed fleet; increment B is not released, so no migration exists.

### 2. One listing function, hidden ids

`SyncRemote.list` is renamed `listRaw`, and only three callers may use it: `DriveErasure`, the debug tools and
`OwnerDrive.listing()`. Everything else calls `OwnerDrive.listing()`, which wraps it and returns the same `Listing` with two
changes:

- `Listing.files` no longer contains markers, nor any file whose `datasetId` is named by a **readable** marker (a
  "stray");
- a new `Listing.erasure: ErasureView(markers, strays, unreadableMarkers)` carries what was hidden.

So the join target (`joinTarget`), `AssociationInspector`, `DatasetJoin.requireTarget`, `PrivateDriveApply`,
`DriveCopyReader`, the compactor, the cleanup and the analysis never see a dataset a marker names: **it is absent**, never
joined, offered, converged into, compacted or reported as "another dataset's files". The rename makes the compiler find
every call site, and a test pins that no production code outside the three callers reaches `listRaw`.

**Why the marker check must precede the analysis (found while checking the proposal).** `analyze` can answer
`ConvergeTo(lowerDataset)`. A device whose dataset was erased, with a newer dataset of lower ID on Drive, would otherwise
**merge its erased data into the new dataset**: the erased rows come back to life. So the check runs right after the
listing and before `ListingInspector.inspect`, in every cycle mode.

### 3. Where every device checks

| Place | On a marker naming the OPEN dataset | For other ids |
| --- | --- | --- |
| `CycleChecks.listing` (after `list`, before the clock check and the analysis) | requests the reaction (section 4) and ends the cycle `SyncStatus.ErasedElsewhere`; no apply, no publish | strays are hidden and swept |
| the 404 re-list in `CycleApply`, the fresh listing in `CycleMaintenance`, `SyncCompactor`, `CompactionCleanup` | the same stop; one function `CycleContext.listing(drive)` serves the five sites | the same |
| after an upload is acknowledged (publish and compaction base) | re-list; if a marker now names the dataset, delete the file just uploaded, request the reaction, stop | the same |
| `CycleMode.MarkersOnly` (new: list and marker check, nothing else) | run on foreground for a dataset paused by `TooLarge` or `CouldNotVerify` (which foreground deliberately skips), at most once per 5 minutes | n/a |
| `AssociationInspector`, `DatasetJoin.requireTarget`, `DriveCopyReader`, `PrivateDriveApply` | n/a (they act for a dataset that is not open) | marked ids are absent through `OwnerDrive.listing()` |
| `joinTarget` | n/a | `Empty` when only markers and strays remain: a new dataset is created |

The listing is read through the dataset owner's verified token (`VerifiedDriveTokens.forOwner`, `sub` checked against the
owner), so a marker can only be the same account's.

**Retained, non-open records** (another account is signed in) react when that account signs in and its dataset opens: the
first cycle lists, finds the marker and reacts. Its data is visible for the seconds until that cycle, since an offline
sign-in must open the local data, so no check can precede the open.

**Offline or paused.** A device offline keeps working on local data and finds the marker at its first successful listing,
however late. A device paused for Update required, Check the date or Drive full already re-evaluates on foreground (its
cycle lists first). Too large and Couldn't verify are the two held pauses; `MarkersOnly` covers them.

### 4. The reaction on another device (`ErasedElsewhere`)

The cycle runs inside the session, and closing the session joins the cycle, so the cycle cannot do the work. It only calls a
sink, `ErasedElsewhereSink.requested(owner, device: String?)`: a conflated channel consumed on the app scope (the pattern of
`GuestEraseTrigger`). The consumer waits for foreground (a close completes only when the shell leaves composition, which
waits while the Activity is stopped: the `applyInForeground` rule), then runs
`transitions.runTransition(TransitionKind.ErasedElsewhere)`:

1. Re-read under the transition lock: the link is still `Google(owner)`, the record exists and does **not** carry
   `googleErasePending` (a device in the middle of erasing its own account finishes through its resume instead, with no
   notice). Otherwise end without effect.
2. `datasets.close()` the owner's session, then `ensureOpen(Guest)` (guest untouched).
3. `RetainedDatasetEraser.eraseLocal(subject, AllGoogleData, ErasedElsewhere, alsoGuestCopy = false)`: the account's
   dataset, `convergedFrom`, proven orphans, protected copies and exports; the same function the erasing device uses.
4. **The clear** (`retained.clear(subject, ErasedElsewhere)`) removes the record and, **in the same DataStore edit**, sets
   `signOutPending = subject` and the persisted notice. There is no instant where the record is gone and the sign-out or
   the notice is not owed.
5. Sign out (`accountLinks.signOut()`, then `clearSignOutPending()`), through one `OwedSignOut` extracted from
   `DatasetRecovery.finishOwedSignOut` and used by recovery, `GoogleAccountErasure` and this reaction. A kill after the
   clear is finished by startup recovery before selection.
6. Selection opens the guest behind the welcome screen; the notice host shows the dialog.

A kill before the clear changes nothing durable: the dataset is still there and the next cycle lists the marker again. A
failure inside the transition ends on the host's Retry screen (the block re-runs; the evidence is in its closure). With
several markers naming the dataset, the notice names the device of the one with the highest `erasedAt` (ties: smallest file
ID). The guest and other accounts are untouched; the guest claim goes with the record (section 6).

**The notice.** `RetainedDatasetRepository` gains `erasedElsewhereNotice: Flow<DataOutcome<ErasedElsewhereNotice?>>` and
`acknowledgeErasedElsewhere()`. It is stored as its own string DataStore key next to `retained_sign_out_pending`: absent
means none, empty means erased by an unnamed device, otherwise the sanitized name (at most 40 characters). A second
reaction before the first is acknowledged overwrites it, so there is one message. `ErasedElsewhereNoticeHost` (app level,
next to `GuestEraseDialogHost`) shows it as a dialog while `AppStartupUiState.Onboarding`; "Entendido" calls
`acknowledgeErasedElsewhere()`, and nothing else clears it.

### 5. The erasing device

Unchanged: the two confirmations' place in the flow, owner re-authentication, `ErasureGate`, the local marker, the owed
sign-out, "nothing uploads while pending". Changed: the Drive half and the local half.

Checkpoints are **renumbered**; every use goes through named constants (`ErasureSteps`), never literals, in code and tests:

| n | Reached when |
| --- | --- |
| 1 | the local marker is persisted (task8) |
| 2 | the owner's session is closed and the guest is open |
| 3 | **the Drive marker(s) are persisted and read back** (new) |
| 4 | the first delete of the erasure was confirmed |
| 5 | the verification confirmed a clean Drive |
| 6 | the local files are deleted (`afterFile`) |
| 7 | the record is cleared (`signOutPending` set in the same edit) |
| 8 | signed out, before `clearSignOutPending` |

Drive half, `DriveErasure.erase(extraIds, stamp)`, where `stamp = (device name, erasedAt)`:

1. **Raw listing**, then the mode. If a listed readable marker already names the record's own dataset, this is a **resume**:
   the frozen set is the ids the listed markers name and nothing is added from the files. Otherwise it is the **first
   marker**: the id set is the record's dataset, `convergedFrom`, the ids of every listed file and the ids already named by
   listed markers. The ids no listed readable marker names get markers **first**, the marker naming the record's own dataset
   written **last** (the commit marker, so a kill inside a split set is repaired by the next run), each created and read back
   by `metadata` with its ids checked; then checkpoint 3. A failure leaves nothing deleted and the erasure `Incomplete`,
   resumable.
2. Delete in this order: **bases (current, then protection), changes, files that name no dataset, everything else of a
   marked id**; never a marker; files of an id no marker names are skipped. This device's staged file ID (its own dataset,
   always in the set) is deleted by ID. Access-check files are deleted and counted apart, as today.
3. **Verification**: the rounds of today (listing plus ID probes, two empty finds `verificationGap` apart, at most 3 rounds),
   where "empty" means *no Tallybook file of a marked id and none that names no dataset, other than markers*. The final clean
   listing must also contain readable marker(s) naming every deleted id; a missing one (deleted from Google's settings
   meanwhile) is rewritten and the round repeated once, otherwise `Incomplete(MarkerMissing)`.

The result is **"zero Tallybook files except the markers"**, with the one frozen-set exception above. The erasing device
never deletes a marker.

Local half: `RetainedDatasetEraser.eraseLocal(subject, AllGoogleData, ErasureCompleted, alsoGuestCopy = false)`. The guest
session is not touched, so the eraser neither closes nor reopens it. `preflight()` no longer reads facts (the dialogs show
none): `ErasePreflight.Ready(owner)`, and this class stops using `RetainedFactsReader`.

**Kill at each step (a resume re-runs the whole function, idempotent):**

| Killed after | State | Resume |
| --- | --- | --- |
| before 1 | nothing changed | not pending |
| 1 or 2 | local marker, session closed, Drive untouched (other devices keep syncing: there is no Drive marker yet) | lists, computes the ids from what exists now, writes the marker, continues |
| 3 | Drive marker, nothing deleted | marker found and read: it covers the ids, no second marker; deletes |
| during the deletes | some files gone | re-lists, deletes the rest |
| 5 | Drive clean | local files, clear, sign-out |
| 6 | files gone, record present | `eraseLocal` finds no files, clears the record |
| 7 | record cleared, sign-out owed | recovery signs out before selection: welcome screen, no association offer |
| 8 | signed out, flag set | recovery clears the flag |

**The pending sheet still fits.** An interrupted erasure on this device is exactly "local marker set, record present"
(steps 1 to 6): the `ErasePending` selection, the gate, the pending sheet and Profile's pending status do not change, and
neither does their copy. What changes: the sheet no longer shares `SnackbarLayer` and `ErasureSurfaces` with an explain
sheet or a completion sheet (task26 deletes those layers); "Reintentar" re-authenticates and calls `erase()`, which now
ends on the welcome screen; a resume after step 3 is cheaper (the marker is already there).

### 6. Guest data and the claim

An account erasure, on the erasing device and on a reacting device, never reads, closes, deletes or rewrites the guest
database. The claim is a field of the record, and `GuestEraser.hasPendingErase`, `movedRecord`, `markGuestDiverged` and
`retained.state.claimed` all derive from the record, so **clearing the record is the whole release**; nothing is persisted
outside it (`guestPendingErase` is also a record field; `retained_guest_erase_owed` is the explicit guest erase's own flag
and is unrelated). Each consequence is tested:

- `GuestEraser` never deletes the guest after the record is gone, and a concurrent check cannot interleave (the erasure
  holds the transition lock, and `movedRecord` already skips a marked record).
- The guest keeps its rows, including the rows that had moved into the erased account (`Moved`) and anything added after
  (`Diverged`); it is a normal guest. A later sign-in (the same account or another) is offered the guest data like any
  guest data: the claim no longer hides it.
- While an erasure is only **pending** the claim stays ("Sin salida" of stage 4, decision 9).
- The dialogs carry no guest line. `RetainedFacts` and `GuestCopyState` stay for D3.

### 7. D3 stays, only for vanishing without a marker

`ListingInspector.confirmBasesMissing` is reached only after `CycleChecks` found **no readable marker naming the open
dataset**, on two consecutive cycles (each lists and checks first), plus the unchanged 404 probe of every last known base.
That is the whole distinction: a marker present means `ErasedElsewhere`; the bases gone with no marker means D3 (Google's
"Delete hidden app data", or a marker that was itself deleted). D3's copy, choices and `GoogleDataErasure` are unchanged;
see [Open points](#open-points-for-the-user) for D3's own guest rule.

### 8. The publish race (what can and cannot be guaranteed)

Drive has no conditional create, no lock and no fence. The scenario: device B lists (no marker), the erasing device E writes
the marker and finishes its verification, then B's create is accepted. Who deletes what:

- **E** deletes everything of the marked ids in its rounds and verifies twice, 5 s apart, with ID probes. A file created
  before the last empty listing is removed. Marker first means every device that lists after the marker sees it.
- **B, after its own upload**: re-list (one extra request per upload and per compaction base; uploads are already
  throttled to one per 5 minutes). If a marker now names its dataset, it deletes its own file (by ID), sweeps every stray and
  requests the reaction. This closes the race for any B that survives the upload.
- **B or any other device, at its next listing**: the strays of a marked id are hidden and deleted (best effort, one delete
  request each, at most 20 per cycle, failures retried next cycle). The authority is the marker alone (a readable marker read
  through the owner's verified token), not a manifest. This includes a device with **no** local dataset, such as a new
  dataset's first cycle. Association and join inspections stay read-only.

**Is "never `Erased` with a non-marker file left" achievable? No, not strictly.** A create can reach Drive after E's last
listing (B stalled or on a slow link when the marker was written), and E cannot know about a request it never saw; no Drive
primitive lets E fence it. What is guaranteed:

1. `Erased` is returned only after two empty listings and probes: at that instant no non-marker Tallybook file of a marked id
   existed, and E never returns `Erased` while holding knowledge of one.
2. A stray created afterwards is removed by the first device of the account that lists afterwards. In the normal case that is
   B itself in the same cycle (post-upload re-list) or its next one.
3. **The exact residual**: B's create is accepted after E's last listing **and** B is killed or offline before it lists again
   **and** no other device of the account ever lists again (a new install counts). Then one file of an erased dataset stays
   in the hidden `appDataFolder` until some device lists. No device sees it (the marker hides it) and it cannot resurrect
   data (nothing joins or merges a marked dataset), but it still holds what was uploaded.
4. A second residual: Drive's listing lag hiding the marker from B's re-list. B's next cycle sees it (in practice the marker
   is days old by then).

**Reporting.** E cannot report what it cannot see, so its result stays `Erased`. Observability comes from whoever removes a
stray: event `ERASE_STRAY_REMOVED` with a count (so the field learns how often the race happens), and
`ERASE_MARKER_UNREADABLE` for the corrupt case. `business-logic.md` says the erase "removes every Tallybook backup it can
find", never "guarantees none remains".

**Tuning considered and rejected.** Raising `verificationGap` from 5 s to 15-20 s only narrows the window; the post-upload
re-list does the closing at no cost to the person. Kept at 5 s.

### 9. Required flow (a simulation test and a device-exit step)

1. The Xiaomi erases, then starts fresh with the same account, creating a **new dataset**.
2. The tablet opens later: notice → "Entendido" → welcome screen.
3. The tablet signs in with the same account, gets the normal join offer for the NEW dataset and joins it.
4. The old marker never affects the new dataset, and the new dataset is never offered as erased.

Both id orders are tested (the new id lower and higher than the tablet's old one): that is the `ConvergeTo` hazard of
section 2.

### 10. Telemetry (counts and kinds only)

Never the device name, the email, a subject, a dataset id or a file id. New: `SyncEventKey.ERASE_MARKER_UNREADABLE` (reason
code, `count.markers`), `ERASE_STRAY_REMOVED` (`count.files`), a breadcrumb `ErasedElsewhere`, outcome `ERASED_ELSEWHERE`,
reason code `MARKER_MISSING` for `Incomplete`, `SyncCountKey.MARKERS`. The types hold enums and ints only; `toString` of
`EraseMarker`, `ErasedElsewhereNotice` and the sink's evidence omit the device name and ids (the `ErasePreflight.Ready`
precedent). A telemetry fixture asserts that every new payload contains none of them. A failed reaction is reported through
the existing `DataFailureReporter` with a new `DataOperation` key and an exception whose message is fixed.

### 11. `DeviceModel`

`core/data/platform/DeviceModel` (interface, `fun name(): String?`) with `internal expect val deviceModelModule: Module`
bound per platform (the `networkMonitorModule` pattern: the contract is single-sourced in commonMain).

- **Android**: `Settings.Global.DEVICE_NAME` (the name in About phone: the marketing name or the person's own label; public
  API, no permission, minSdk 31); blank or unreadable → `Build.MANUFACTURER + " " + Build.MODEL`.
- **iOS**: `UIDevice.current.model` ("iPhone", "iPad"), the simplest public API (the user-assigned name needs an entitlement
  since iOS 16).
- Both: trimmed, control characters removed, truncated to **40 characters** (and to 100 UTF-8 bytes for the property). Never
  logged, never in telemetry. A blank result becomes `null`: the marker omits `device` and the notice uses the unnamed body.
- Privacy note: the name is stored only in the account's own hidden Drive and shown only to the account's other devices.

## Impact on merged work

| Merged | What happens |
| --- | --- |
| task3 `RetainedDatasetEraser`, task8 `ClearAuthority`, gate, marker, open policy, sign-out pending | kept; authority `ErasedElsewhere` added and `clear` also sets the notice for it (task23) |
| task10 `DriveErasure` | reworked: marker first, frozen id set, verification exception, steps renumbered (task24) |
| task11 `GoogleAccountErasure` | reworked: Drive marker step, guest left intact (reverses `alsoGuestCopy`), no facts, `OwedSignOut` (task25) |
| task12 single-device matrix | extended and renumbered (task28) |
| task15 view model, task16 UI | replaced by the two dialogs; completion sheet and permissions link removed; pending sheet kept (task26) |
| task17 (paused WIP, branch `worktree-agent-a190abeaae32852c1`, commit `8a61303c`) | replaced: re-based on the marker, its harness pieces reused (task29) |
| task18 docs | replaced by task30 |
| stage-2 and stage-3 sync files | listing model, `OwnerDrive`, cycle checks, publisher, compaction upload, triggers (tasks 19, 21, 22) |

## Tasks

Every task ends with an installable app. Marker writes arrive only with task24 and task25, and the UI with task26 and task27,
so tasks 19 to 23 add no reachable behavior (the new cycle status and the reaction have no marker to react to until then).

| Task | Unit | Blocked by |
| --- | --- | --- |
| [task19](task19/task.md) | Marker model, properties parsing, `SyncFile` variants, `createEraseMarker`, telemetry symbols, sink interface | merged tasks 1–17 |
| [task20](task20/task.md) | `DeviceModel` (Android and iOS) and the name rules | task19 |
| [task21](task21/task.md) | `OwnerDrive.listing()`: hidden marked ids, `listRaw` restricted, call sites, debug plant and wipe | task19 |
| [task22](task22/task.md) | Cycle: marker check before analysis, post-upload re-list, stray sweep, `MarkersOnly`, `ErasedElsewhere` status | task21 |
| [task23](task23/task.md) | Reaction: `ErasedElsewhere` transition, persisted notice, `OwedSignOut`, clear authority | task19 |
| [task24](task24/task.md) | `DriveErasure` rework: marker first, frozen set, verification, steps | task19, task21 |
| [task25](task25/task.md) | `GoogleAccountErasure` rework: marker step, guest intact, preflight without facts | task20, task23, task24 |
| [task26](task26/task.md) | Erasure UI: Profile "Borrar datos", two dialogs, no completion sheet, pending sheet check, `TallybookNoticeDialog` | task25 |
| [task27](task27/task.md) | Welcome-screen notice dialog | task23, task26 |
| [task28](task28/task.md) | Single-device simulation: erasure matrix reworked | task25 |
| [task29](task29/task.md) | Multi-device world: task17 re-based, required flow, 200 seeds | task22, task23, task25, task28 |
| [task30](task30/task.md) | Docs | all |

Waves: A = task19 · B = task20, task21 · C = task22, task23, task24 · D = task25 · E = task26, task28 ·
F = task27, task29 · G = task30.

Within a wave no two tasks edit the same file. Shared files:

- `SyncReport.kt` (event keys, reason codes, steps, count keys), `DataOperation.kt`: task19 declares every new symbol.
  `SyncStatus.ErasedElsewhere`, `SyncOutcome.ERASED_ELSEWHERE` and their `when` branches (`SyncPolicy.listed`, `toOutcome`, the
  Profile status text): task22 only.
- `ErasedElsewhereSink` (interface and a `None`) lives in task19 so task22 (the caller) and task23 (the implementation) share
  a wave. DI lines (`SyncModule.kt`, `DatasetModule.kt`, `AppModules.kt`, the `deviceModelModule` registration): each task
  states its lines and the orchestrator applies them after the wave.
- `App.kt`: task26 (the simplified `ErasureSheetHost` call) and task27 (the notice host) each state their line in their own wave.
- `TallybookConfirmationDialog.kt`: task26 only (nullable message, panel extraction, `TallybookNoticeDialog`); task27 uses it.
- `sync_strings.xml` and Profile's backup status text: task22 only.
- `erasure_strings.xml` (four locales): task23 (the `ErasedElsewhere` transition copy), then task26 (the dialogs). The notice
  strings live in a new `erased_elsewhere_strings.xml` owned by task27.
- `FakeDrive.kt`, `SimDevice.kt`, `WorldInvariants.kt`, `WorldScenario.kt`, `SimWorld.kt`: task28 (wave E), then task29
  (wave F).
- `RetainedDatasetRepository(+Impl)`, `RetainedDocument.kt`, `RetainedDatasetEraser.kt`, `DatasetRecovery.kt`,
  `DatasetTransitions.kt`, `DatasetTransitionHost`: task23 only. `GoogleAccountErasure.kt`: task25 (task24 changes only its `DriveErasure` call so it compiles, a wave earlier). `SyncDebugControls.kt` (steps 1 to 8): task24.
- Docs: only task30.

## Test plan (each task lists its own, failing first)

- Marker-first ordering: no delete by the erasing device precedes its marker's create, and the marker is read back before the
  first delete (task24, task28, task29 invariant).
- A crash at each of steps 1 to 8 and at each delete, the resume completes (task25, task28).
- Another device reacts offline → online, with unsent edits (lost), its guest untouched, another account's record untouched
  (task23, task29).
- The publish race in both orders: B's create before and after E's last listing, with and without B's post-upload re-list; B
  killed right after the create (the stated residual: the stray stays hidden, and the next listing of any device sweeps it)
  (task22, task29).
- An old marker against a new dataset and against a join, both id orders (task21, task29); the required flow of section 9.
- A corrupt marker: no erase, no pause, one event, D3 fallback (task19, task21, task22).
- The guest left intact with the claim released, `Moved`, `Diverged` and `Unknown`; the claim no longer hides the guest from
  another account (task25, task28).
- The notice persisted across a kill and acknowledged exactly once (task23, task27).
- Simulations at 200 seeds extended with multi-device erasure (task29); the single-device suite at 200 (task28).

## Device exit (replaces the Google erasure items of the stage-4 exit)

Xiaomi and the Android tablet, both linked to the same account and holding data; Google consent by hand; a single connected
device confirmed before each install; no simulators.

1. **Names**: on the Xiaomi and on the tablet, Settings → About phone shows the name. The notice shown by the other device in
   step 3 must carry exactly that name (the manufacturer and model when the name is blank). Record both.
2. **Erase on the Xiaomi**: Profile → "Borrar datos" → dialog 1 → "Continuar" → dialog 2 with the busy "Borrar" → the account
   picker (a wrong account is refused and nothing changes) → progress → the welcome screen, with no completion sheet and no
   permissions link. Inspector: exactly the marker file(s) on Drive, no base or change; the guest data is intact
   ("Continuar como invitado" opens it with its rows); Google's permissions page still lists Tallybook.
3. **The tablet reacts, online**: foreground it → the brief progress → the welcome screen with the dialog "Tus datos fueron
   borrados / Se borraron desde tu otro dispositivo (<Xiaomi name>)". Force-stop before "Entendido" → reopen: the dialog is
   still there. "Entendido": gone for good. The tablet's guest data is intact.
4. **Repeat with the tablet offline**: recreate the data, erase on the Xiaomi, put the tablet in airplane mode, edit on it,
   reopen: it still shows its data and its edit; back online → it reacts and the edit is gone.
5. **Required flow**: after step 2, sign in on the Xiaomi with the same account and create a new dataset (Drive holds only the
   marker, so the app creates a dataset). The tablet (not yet reacted) opens → notice → "Entendido" → welcome. Sign in on the tablet with
   the same account → the normal join offer for the NEW dataset → join. Edits flow both ways; the inspector shows the old
   marker and the new dataset's files; no notice returns and nothing offers the new dataset as erased.
6. **Interrupted erase**: hold `ErasureStep(3)` (marker written, nothing deleted) and force-stop → the pending sheet, Retry
   finishes without a second marker; with the hold at step 3 the tablet already reacts and may delete the files itself (both
   deleting is fine). Hold steps 4, 7 and 8 likewise: the last two restart on the welcome screen.
7. **Corrupt marker** (the debug "plant erase marker", corrupt variant): no reaction, backups continue, one event in the
   inspector.
8. Repeat steps 2 and 3 with the roles swapped (the tablet erases, the Xiaomi reacts).

The iPhone stays deferred to the backlog item "iOS physical end-to-end"; every task still compiles
`:shared:compileKotlinIosArm64` and the iOS test sources.

## Challenges to the proposal (where this spec differs, and why)

1. **Marker ids go in `appProperties`, not a body**, with at most 20 ids per marker and several markers beyond that
   (section 1): markers live forever and every cycle lists them; a body means a download per marker per cycle.
2. **The id set is frozen at marker time**, and the verification is "zero Tallybook files of a marked id or naming no
   dataset, except markers", not an unconditional "zero except markers" (section 1): otherwise a resumed erasure deletes a
   dataset the person created afterwards.
3. **The marker check precedes the analysis, and marked ids are hidden from every listing consumer**, not only the sync cycle
   and the two named places: `ConvergeTo` and the join target would otherwise resurrect erased data (section 2).
4. **A dedicated `UnreadableMarker`**, never `SyncFile.Unreadable`: that class feeds Choice required and would block the
   account forever, since markers are never deleted.
5. **A corrupt marker does not pause sync** (the pause would be permanent): it is reported and D3 remains the fallback.
6. **The reaction cannot run inside the cycle** and must wait for foreground; the cycle only signals (section 4).
7. **Paused devices** (`TooLarge`, `CouldNotVerify`) never list on foreground, so they would never see a marker: the new
   `MarkersOnly` cycle mode covers them.
8. **Any device removes strays, not only the uploading one**, including a device with no dataset yet (section 8).
9. **"Never `Erased` with a non-marker file left" is not achievable on Drive** (section 8); the guarantee is removal by the
   next device that lists, with a stated residual and observability at the remover.
10. **Checkpoints are renumbered with named constants** (section 5) rather than adding an out-of-order step between 2 and 3;
    the paused task17 harness constant `RECORD_CLEARED_STEP = 6` becomes the named constant.
11. **`DeviceModel` follows the repository's `expect val ...Module: Module` pattern** over a commonMain interface (what
    "expect/actual" means here, as `networkMonitorModule`), not an `expect class`.

## Open points for the user

1. **D3's guest rule.** The Profile erase and the reaction never touch the guest. D3's "Borrar de este teléfono" (backups
   vanished, no marker) still deletes a `Moved` guest copy and refuses on `Diverged` and `Unknown` (task8). Should D3 follow
   decision 4 (release the claim, keep the guest, drop the refusal and its sheet line)? Recommendation: yes, later, as its own
   small task; this spec leaves D3 unchanged.
2. **A blocked tap on "Borrar datos".** Today the explain sheet disables "Continuar" offline and says why. With no lines the
   proposal is: the tap runs the preflight first and, when it is blocked (offline, not signed in as the owner, no data
   here), shows the existing message as a snackbar and opens no dialog, instead of letting the person confirm twice and then
   refusing. The alternative opens the dialogs anyway and refuses after "Borrar". Which one?
3. **The reaction's progress and failure text** (`ErasedElsewhere`, es proposed above) is outside the approved copy.
4. **The pending sheet and Profile's pending status** keep their current wording ("El borrado de tus datos de Google no
   terminó…") while the entry is now "Borrar datos". Keep it, or align it?

## Docs (task30)

`business-logic.md`, section "Access, association and backup", to amend or add: the Profile erasure with two confirmations
and its Drive marker ("Borrar datos" erases only this account's data on this phone and in its Drive and leaves a small marker
in the hidden folder that tells the account's other phones the data was erased on purpose; the marker is never removed); the
other-devices behavior (they erase automatically at their next sync or open, one notice, the welcome screen, unsent edits
lost, "Entendido", offline devices react whenever they return); the guest data untouched and its claim released; a fresh
start with the same account is a new dataset the old marker never affects; Tallybook's Drive permission is not revoked and
Google's account permissions page is where to remove it; phones offline, other Drive files, shared files, system copies and
protected copies (what is and is not erased; the UI no longer says it); D3 now only for backups that vanish without a marker;
the guarantee wording of section 8.
