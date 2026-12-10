# Stage 4 — Google erasure redesign (Drive erase marker, online-only erase, auto-resume, other devices react)

Status: implemented (tasks 19–33 are merged). Where a task's "Approved addition" or "As built" differs from this text, the task wins; the
main difference is the offline wait (task25: silent completion on the guest, no waiting strip). It reworks the merged erasure of tasks 10, 11, 12, 15 and 16 and replaces task17 and
task18. Written against the merged tree at `3d58ba29`. Product rules stay in
[business-logic.md](../../../business-logic.md#access-association-and-backup); the lines this redesign changes there are listed under
[Docs](#docs-task30), and only task30 edits them.

Revision 3. It folds in the adversarial review of revision 1 (`e9d3ebce`) and the user's answers: the erase is **online-only** (no offline
erase, no owed Drive job), an interrupted erase resumes by itself (no pending sheet), the reaction shows no progress text, and the guest
follows a **migration lock** instead of "never touched". All copy is approved; see "Copy status: all approved".

## Copy status: all approved

The user approved every remaining string. Nothing in tasks 19–33 is PROPOSED any more, and the strings below supersede any
other text in these specs. es is the base; es-AR uses voseo; en and pt-BR carry the same meaning.

- **Sign-out lock (task33).** Choose the message from the network monitor at the moment of the tap:
  - offline: "Conéctate a internet para terminar de pasar tus datos a tu cuenta. Después podrás cerrar sesión."
  - any other cause: "Todavía no terminamos de pasar tus datos a tu cuenta. Revisa el respaldo en Perfil; después podrás cerrar sesión."
    Profile already shows the specific cause and its action.
- **Silent-completion notice on A's next sign-in (task27):** "Tus datos fueron borrados" / "Terminamos de borrar tus datos de este teléfono y de tu Drive." / "Entendido".
- **Erase failure snackbar:** "No pudimos terminar de borrar tus datos. Inténtalo de nuevo." One string, shared by the erasing device (task25/26) and the reaction (task23).
  - The Google erase has no failure screen, so the `erasure_google_failed_title`/`_body` keys are removed, not reworded.
- **Profile status during the reaction (task22):** "Actualizando tus datos."

## Decisions (user, binding)

1. **Profile entry "Borrar datos"** on the linked Google account. It erases everything of THAT account: this phone's dataset for it and every
   Tallybook backup in its Drive.
2. **Two simple dialogs** (`TallybookConfirmationDialog`), then owner re-authentication (`OwnerReauthentication`, the account picker, as before),
   then the erase. They replace the explain sheet and the separate final dialog. The offline, other-files, shared-files, system-copies and
   protected-copies lines leave the UI and live only in `business-logic.md`.
3. **The erase needs the network, and the row says so.** "Borrar datos" is actionable only while the network monitor says online. Offline the row
   shows a small, **non-interactive** info icon (not a button) with the text "Requiere conexión a internet" and accessibility text. The guest erase
   is local and unaffected. The order is online-only: **Drive marker first, then the deletes, then local, then the welcome screen.**
4. **On success, land on the welcome screen** (link `Undecided`). No completion sheet, no "Abrir permisos de Google" link. The OAuth grant is not
   revoked (rule in `business-logic.md` only).
5. **Guest: a migration lock.** Once the person moves the guest data into account A, the guest copy is only a safety copy of A's data and new guest
   data must never mix with it. While A holds a `Moved` claim (first backup not verified): sign-out and any account switch are blocked; the claim is
   only ever `None` or `Moved` (`Diverged` is removed); every account erasure (Profile, the reaction, D3) always deletes a `Moved` guest copy, even an
   unreadable one. Section 6.
6. **Other devices with the same account** erase their local data for it by themselves the next time they sync or open it, show ONE notice and land
   on the welcome screen; unsent edits are lost (accepted). The notice does not name the account and a second reaction overwrites it (decided). This
   replaces D3 for this case; D3 stays for backups that vanish without a marker.
7. **No pending sheet, no "Reintentar", no "Ahora no".** An interrupted erase is resumed by the app itself. On reopen it shows "Estamos borrando tus
   datos de este teléfono y de tu Drive." and resumes. If the phone is offline at that moment it waits and resumes automatically when the network
   returns, and shows the same "Requiere conexión a internet" info line under the message. Nothing for that account syncs or opens meanwhile.
8. **The reaction shows no progress text**; on failure a snackbar with a retry (section 4).

### Approved copy (final, es base; es-AR, en and pt-BR in the tasks that add them)

| Where | es |
| --- | --- |
| Profile entry | Borrar datos |
| Profile row offline (info icon, not a button) | Para borrar tus datos se requiere conexión a internet |
| Dialog 1 title | ¿Borrar tus datos de Drive y de este teléfono? |
| Dialog 1 body | Vamos a eliminar tus movimientos, cuentas y categorías, y las copias de seguridad que guardamos. |
| Dialog 1 buttons | Continuar / Cancelar |
| Dialog 2 title (no body) | Esta acción no se puede deshacer. ¿Estás seguro? |
| Dialog 2 buttons | Borrar (`TallybookBusyButton`) / Cancelar |
| Notice title (erased from another device) | Tus datos fueron borrados |
| Notice body | Se borraron desde tu otro dispositivo ({device}). |
| Notice body, no name | Se borraron desde otro de tus dispositivos. |
| Notice button | Entendido |
| Sign-out lock message (the user's own wording) | Conéctate a internet para terminar de pasar tus datos a tu cuenta. Después podrás cerrar sesión. |
| Resume message, with its info line | Estamos borrando tus datos de este teléfono y de tu Drive. / Requiere conexión a internet |

### Copy (approved)

| Key (es) | Text |
| --- | --- |
| ~~`erasure_google_failed_title` / `_body`~~ (superseded: the EraseGoogleAccount failure screen does not exist and the keys are removed; `erased_elsewhere_failed` below is the one failure text) | ~~No pudimos terminar de borrar tus datos / Inténtalo de nuevo.~~ |
| `erased_elsewhere_failed` (snackbar when the reaction fails, with the existing retry label) | No pudimos terminar de borrar tus datos. Inténtalo de nuevo. |

The existing refusal strings (`erasure_offline` for a connection that dropped between the dialogs, `erasure_not_signed_in`, `erasure_no_retained`,
`erasure_message_could_not_start`, the Google access error copy) are unchanged.

## What the merged code does today (the parts this redesign touches)

- `GoogleAccountErasure`: `preflight()` (record, link, network hint, `RetainedFactsReader`) and `erase()` in transition `EraseGoogleAccount`:
  `ErasureGate.hold` → local marker (`markGoogleErasePending`, `ErasureStep(1)`) → close session + `ensureOpen(Guest)` (2) → `DriveErasure.erase(stagedFileIds)`
  (3, 4) → `RetainedDatasetEraser.eraseLocal(..., alsoGuestCopy = claim != None)` (5, 6; the clear sets `signOutPending`) → `finishOwedSignOut` (7). The
  interactive `OwnerReauthentication` runs in the UI flow before `erase()`; the pending sheet resumes an unfinished one.
- `DriveErasure`: raw list, delete bases first, rounds of two empty listings 5 s apart plus ID probes.
- Listing: `Listing(files, serverTime)`; `toSyncFile` classifies into `Recognized | Unrecognized | Unreadable`; any `Unrecognized` kind but `access-check` pauses
  the device ("Update required"). `drive.call { list(it) }` appears in about a dozen places; thirteen test fakes implement `SyncRemote`.
- `CycleChecks.listing` (ready → token → reconcile → list → future stamps → clock), `ListingInspector` (analysis, D3 `ConfirmBasesMissing`), `CycleApply`,
  `CyclePublisher.upload` (shared by compaction through `publishPrepared`), `CompactionCleanup`.
- The guest claim: `GuestClaim.None | Moved | Diverged` on the record; `GuestEraser.eraseIfBackedUp`, `guestCopyState`, `RetainedFactsReader`, `mergeAllowed`, D3's
  refusals (`LocalEraseRefusal`, `sync_backups_missing_erase_refused`/`_unchecked`). Clearing the record removes the claim.
- UI: `ErasureViewModel` (`Idle → Explain → ConfirmFinal → Authenticating → Running → Done`, pending entries), `ErasureSheetHost`, `ProfileErasure`. Exports:
  `LocalArtifacts.clearExports()` is global and the sharer keeps one file for the whole app.

## Design

### 1. The Drive erase marker

**Why.** Another device cannot tell "the owner erased this on purpose" from "someone deleted my hidden app data in Google's settings" by looking at missing
bases, so today it can only ask (D3). A marker is a durable, listable statement "these datasets were erased", written before anything is deleted from Drive.

**File.** `tallybookKind = erase-marker`, one Drive file in `appDataFolder` per erase, created through the multipart path of the other files with a pre-generated
ID (a retried create answers `Conflict` = already there). All data is in `appProperties` (the listing already carries them: zero extra requests per cycle); the
body is the fixed two bytes `{}` (an empty body risks a missing `md5Checksum`).

| Property | Value |
| --- | --- |
| `tallybookKind`, `format`, `formatVersion` | `erase-marker`, `SyncFileFormat.NAME`, `1` |
| `erasedAt` | epoch milliseconds, Google's server time (`Listing.serverTime`), the device clock when absent |
| `idCount` | total ids, 1 to 60 |
| `i0` … `i{k-1}` | the ids, comma-separated, packed greedily so that key + value is at most 124 bytes (three 36-character ids fit one property) |
| `device` | optional, at most 40 characters and 100 UTF-8 bytes |

At most 6 + 20 = 26 of the 30 allowed properties are used; the cap is 60 ids or 20 `i` properties, whichever comes first (verify the length of `DatasetId.random()` at
implementation: shorter ids pack more). Layout, byte counts and the property count are asserted by a test. This is `formatVersion` 1 because no earlier layout ever
shipped; **any later layout change bumps it**, and an older reader then pauses with "Update required".

**One marker, a hard cap.** More than 60 ids (or ids that do not pack into 20 properties) refuses the erase **before anything changes** with a typed
`TooManyDatasets` refusal and the generic copy (`erasure_message_could_not_start`). Only ids no readable marker names yet count: the marker names the account's own ids plus
the datasets of listed files that no marker names, so the markers an account accumulates never fill the cap over its life. The datasets an old marker names whose files
are still listed are kept in the plan as `namedBefore`: they are strays, deleted by the erase and verified empty, but not named again. The erase is online-only and checks this on the listing it already takes, so no
splitting and no commit marker exist.

**The set is frozen.** The erasure covers the account's datasets as they existed when it started: the record's dataset and `convergedFrom`, plus every dataset id in
the listing taken before the local marker is persisted (section 5). The set is persisted with the local marker, so a resume uses the same set. A dataset created
afterwards has a new ID, is not named, and is never deleted or hidden.

**Markers live forever; a new dataset never deletes stale ones.** A marker is about 600 bytes; an offline device can return after months and must still find it;
deleting it would let that device reach D3, whose "Volver a respaldar" resurrects the erased data. Only the debug "Wipe Drive" removes markers. If the person deletes the
app's hidden data in Google's settings the markers go and offline stale devices fall back to D3: the documented residual.

**Parsing (`toSyncFile`).** New cases `SyncFile.EraseMarker(fileId, datasetIds, erasedAt, device)` and `SyncFile.UnreadableMarker(fileId, reason)`; a `formatVersion` above
the app's → the existing `Unrecognized` path (Update required: it might name this dataset). A marker is unreadable when `idCount` is not 1..60, the chunks do not add up to
`idCount`, an id fails `DatasetId.parse` **or is `guest`**, an id repeats, or `erasedAt` is not a positive long; reasons are stable codes (`invalid:idCount`, `invalid:ids`,
`invalid:erasedAt`), never values. `device` is sanitized on read as on write. `UnreadableMarker` must not reuse `SyncFile.Unreadable` with a null kind (`isBase()` would read it
as an unreadable base: Choice required, permanently, because markers are never deleted).

**A corrupt marker never erases and is never silent.** It names no id; every listing that contains one raises, once per process, `ERASE_MARKER_UNREADABLE` (reason code and a
count); it does not pause sync. The fallback is today's behavior: if its dataset was in fact erased the device reaches D3, never an automatic upload or erase.

**Attribution by dataset id (review I3).** The `datasetId` property is parsed **leniently** whenever present: `SyncFile.Unreadable` and `SyncFile.Unrecognized` gain
`datasetId: DatasetId?`. A file is hidden, swept and erased **by that id**, whatever its kind or format. Any file whose `tallybookKind` is `erase-marker`, of any version, is
**never deleted** by a sweep or an erasure. A file that names no dataset is deleted only by an erasure, never swept.

**Older builds** read the kind as unknown and pause with "Update required": nothing uploads (safe in a mixed fleet).

### 2. One listing function: datasets a marker names are absent

`OwnerDrive.listing()` wraps the raw list and returns the same `Listing`, minus every marker and every file whose `datasetId` is named by a **readable** marker; the hidden
part is `Listing.erasure: ErasureView(markers, strays, unreadableMarkers)`. `hidingErased` and `ErasureView` live in `core/data/sync` (policy, not model). `SyncRemote.list` is
**not renamed** (thirteen fakes implement it); a source-scan test allows only `OwnerDrive`, `DriveErasure` and the debug tools to call the raw list. `OwnerDrive` gains a
`telemetry: SyncTelemetry = SyncTelemetry.None` parameter (for `ERASE_MARKER_UNREADABLE`), bound at `SyncModule` and at `DatasetModule.ownerDrives()`, the single source of
every `driveFor` (`DatasetAssociation`/`AssociationInspector`, `DatasetJoin`, `DatasetConvergence`, `GoogleAccountErasure`).

Listing consumers that switch to `listing()`: `CycleChecks`, `CycleApply`, `CycleMaintenance`, `SyncCompactor`, `CompactionCleanup`, `PrivateDriveApply` (`OwnerDrive.listOrThrow`,
also used by `DatasetJoin.requireTarget` and **`DatasetConvergence.lowerDataset`**), `AssociationInspector.joinTargetOf`, `DriveCopyReader`. So a marked dataset is never joined,
offered, converged into, compacted or reported as "another dataset's files", and a leftover unreadable base of an erased dataset does not raise Choice required on the new one.

**`TargetErased` (review I10).** `PrivateDriveApply` fails with a typed `TargetErased` when, during a convergence or join build, the winner's files are all hidden (a marker appeared
between the analysis and the build); building an empty "winner" would publish it. It is a permanent failure of that convergence; the local loser is untouched.

**Why the check precedes the analysis.** `analyze` can answer `ConvergeTo(lowerDataset)`; a device with an erased dataset and a lower-ID new dataset on Drive would merge its erased
data into it. So the cycle checks the marker right after the listing, before `ListingInspector.inspect`.

### 3. Where every device checks

| Place | On a marker naming the OPEN dataset | For other ids |
| --- | --- | --- |
| `CycleChecks.listing`, after `list` and before the clock check and the analysis | records the reaction's intent (section 4), ends the cycle `SyncStatus.ErasedElsewhere` | strays hidden and swept |
| the 404 re-list in `CycleApply`, `SyncCompactor`, `CompactionCleanup` (`CycleMaintenance` plans from the post-upload listing below and lists no more) | the same stop; one `CycleContext.listing(drive)` serves all of them and **every site propagates `Step.Stop`** (`CompactionCleanup` turns a stop into `null` today) so the final status is `ErasedElsewhere` | the same |
| **one** re-list after an upload is acknowledged, in `CyclePublisher.upload` (compaction's base goes through `publishPrepared`, so it is covered once) | delete the file just uploaded, record the intent, stop | the same |
| `CycleMode.MarkersOnly`, run on foreground for a dataset paused `TooLarge`/`CouldNotVerify` | the same stop | n/a |
| `AssociationInspector`, `DatasetJoin`, `PrivateDriveApply`, `DriveCopyReader` | n/a | marked ids are absent |
| `DatasetConvergence` (revalidation, a pending `convergedFrom`, and one last listing before the record switches) | a marker naming the loser (its dataset or its `convergedFrom`) makes the request stale: it hands the evidence to `ErasedElsewhereSink` and merges nothing; a marker that appears during the build fails it the same way, deletes the winner's file and leaves the loser as it was | marked ids are absent |

`MarkersOnly` (review I8) lists and checks markers and **nothing else**. With no match it returns the **persisted pause status unchanged**, sets no `clearsPause`, skips
`retryQuarantined` and the stamp repair, writes no sync state and does not call `guestErase.cycleCompleted()`; throttled to once per 5 minutes.

The sweep deletes only files whose `datasetId` is named by a readable marker: never a marker, never a file without `tallybookKind` (a Moneta-style file never appears in a listing), never an
access-check file (those stay `DriveErasure`'s job). At most 20 deletes per cycle, bases first, a 404 is done, failures retry next cycle, `ERASE_STRAY_REMOVED` with a count.

The listing is read through the dataset owner's verified token, so a marker can only be the same account's. Retained non-open records react when that account signs in and its dataset
opens. A device offline finds the marker at its first successful listing, however late.

### 4. The reaction on another device (`ErasedElsewhere`), intent-driven (review C1, I1)

A cycle cannot do the work (closing the session joins the cycle; a close completes only in foreground), so it **persists an intent** and returns.
`RetainedDatasetRepository.markErasedElsewhere(subject, namedIds, device)` is one DataStore edit that (a) requires the record to exist, not to carry `googleErasePending`, and
`record.dataset.id` or `record.convergedFrom` to be in `namedIds` (**the guard of review I1**: a stale request after the record moved to a new dataset D2 of the same account changes
nothing and shows no notice), and (b) writes `erasedElsewhere = (device)` on the record. The intent is a field of the record, so it is cleared with it and is exclusive with the local erase
marker. `ErasureGate.hold(subject)` stops that session's coordinator at once.

**Everything after the intent needs no Drive call** and runs from two places that share one `ErasedElsewhereFinisher`: `DatasetRecovery.recover` at startup and `DatasetTransitions` through
`StartupSelection.FinishErasedElsewhere` (chosen when the record carries an intent, **before** the file-missing check, so "intent present + file missing" finishes the reaction and never becomes
`RetainedDatasetFileMissing`). `DatasetTransitions.observeChanges` already re-selects on a retained change, so the intent itself triggers the work in foreground: **there is no separate
foreground-waiting consumer.** The transition is entered only when the selection is `FinishErasedElsewhere` (no `Working` flash for a no-op). Steps: close the owner's session, open the guest;
`eraseLocal(subject, AllGoogleData, ErasedElsewhere, alsoGuestCopy = record.guestClaim == Moved)` (section 6; exports scoped, section 12); **the clear** (`clear(subject, ErasedElsewhere)` removes the
record and, in the same edit, sets `signOutPending = subject` and the persisted notice from the intent's device); `OwedSignOut.finish`.

A kill at any step resumes: before the clear the intent is persisted and recovery/selection finish it; after the clear the owed sign-out and the notice are persisted. A failure inside the
transition leaves the intent; the next start or re-selection retries it.

**No progress text (decision 8).** The kind draws no blocking screen (`ownsItsProgress`-style); a failure shows a snackbar "No pudimos terminar de borrar tus datos. Inténtalo de nuevo."
(approved) with the existing retry action; the reaction exposes `failures` and `retry()` to an app-level snackbar host. The intent makes recovery retry it anyway.

**The notice.** Its own key next to `retained_sign_out_pending` (absent = none, empty = unnamed device, else the sanitized name); a second reaction overwrites it; the account is not named.
`ErasedElsewhereNoticeHost` shows it as a dialog while `AppStartupUiState.Onboarding`; "Entendido" is the only dismissal and calls `acknowledgeErasedElsewhere()`.

### 5. The erasing device (online-only, Drive marker first)

#### 5.1 Entry

`ErasureEntry.available: StateFlow<Boolean>` is the network monitor's `available`. Profile shows "Borrar datos" as a button when `true`, and when `false` a non-clickable row with a small info
icon (`Icon` with a content description, no `onClick`, no button role) and "Requiere conexión a internet". The preflight's network branch, `ErasureBlock.Offline`, the explain sheet's offline line
and `refreshExplain` are deleted. A drop between the dialogs is caught by the first Drive call (`refusalBeforeAnything`): `Refused(Offline)` with the existing snackbar string.

#### 5.2 Flow

`start()` → dialog 1 → dialog 2 → `confirm()` (busy) → owner re-authentication (as before: account picker, wrong account refused, cancelled returns to dialog 2) → `erase()`, transition
`EraseGoogleAccount`:

1. **Precondition** (nothing changes if it fails): `refusalBeforeAnything`: linked as the owner; `listingRaw` through the verified token (proves owner, Drive access, connectivity); the id set =
   record dataset + `convergedFrom` + the dataset id of every file listed; more than 60 ids → `Refused(TooManyDatasets)`; one `generateIds(1)` for the marker.
2. gate → **one edit** persists the local marker `googleErasePending` with the plan `(frozenIds, markerFileId)` on the record. A failed edit is `Refused(LocalStorage)`. Checkpoint `Persisted`.
3. close the owner's session, open the guest (`SessionClosed`).
4. **The guest copy**: if the record's claim is `Moved`, delete the guest file (even if unreadable), release the claim in the record, reopen a fresh guest (`GuestCopyErased`, reached also when there
   is nothing to do). It is account data, it needs no network, and doing it before the Drive part means an erase that waits offline never leaves a usable `Moved` copy (section 7).
5. **Drive**: `DriveErasure` creates the marker with the persisted ID (probe by ID first, `Conflict` is fine) and reads it back (`DriveMarker`), then deletes bases first, then the rest of the frozen
   ids (`FirstDelete`), then verifies (`DriveClean`).
6. **Local**: `eraseLocal(S, AllGoogleData, ErasureCompleted, alsoGuestCopy = false)` (the guest copy is already handled; exports scoped to the account) (`LocalFiles`), then the clear, which sets
   `signOutPending` (`RecordCleared`).
7. `OwedSignOut.finish` (`SignedOut`) → the welcome screen. The Drive grant is not revoked.

Checkpoints are named constants in `core/model/sync/ErasureSteps.kt`, never literals: `Persisted=1, SessionClosed=2, GuestCopyErased=3, DriveMarker=4, FirstDelete=5, DriveClean=6, LocalFiles=7,
RecordCleared=8, SignedOut=9`. **The renumbering and every literal-step test site move in one task, task24, an explicit exception to the file ownership of tasks 25 and 28**, so the full host suite stays
green after each wave.

**Drive full (review I4).** On `StorageFull` at the marker create, one bounded pre-marker delete is allowed **per erase, not per attempt**: one **change file of the account's own dataset** (never a base),
then the create is retried once; a second failure is `Incomplete(DriveFull)` and the erase stays pending. The plan persists a `roomFreed` flag (`f` in the record's `p` object; a
document without it reads as not freed), written in one edit before the delete is sent, so a resume that meets `StorageFull` again deletes nothing and ends `Incomplete(DriveFull)`.

**Verification** is the rounds of today (two empty finds 5 s apart plus ID probes), where "empty" means no file of a frozen id and none that names no dataset, other than markers; the final listing must
contain the readable marker naming every frozen id (rewritten once if it vanished, else `Incomplete(MarkerMissing)`). Deletion order: bases first (current, protection), changes, files that name no dataset
(never a marker of any version), everything else of a frozen id; files of an id outside `frozenIds` are skipped; access-check files are deleted and counted apart.

**Kill at each checkpoint (a resume re-runs the whole function, idempotent):**

| Killed after | State | Resume |
| --- | --- | --- |
| before `Persisted` | nothing changed | not pending |
| `Persisted`, `SessionClosed` | local marker + plan, Drive untouched (other devices keep syncing: no Drive marker yet) | guest copy, then marker, deletes, local |
| `GuestCopyErased` | guest copy gone, claim released | marker (probe by ID), deletes, local |
| `DriveMarker` | Drive marker, nothing deleted | marker found by ID (no second marker), deletes |
| during the deletes | some files gone | re-lists, deletes the rest of the frozen set |
| `DriveClean` | Drive clean | local files, clear, sign-out |
| `LocalFiles` | files gone, record present | `eraseLocal` finds no files, clears |
| `RecordCleared` | record cleared, sign-out owed | recovery signs out before selection: welcome screen, no association offer |
| `SignedOut` | signed out, flag set | recovery clears the flag |

A resume uses the persisted `frozenIds`: **its marker must name all of them** (the read-back checks it); duplicates of an older marker are benign, and the assertion is "no duplicate when the earlier
marker is visible or probed by ID" (listing lag can still hide an older marker, which the by-ID probe of its own marker does not suffer from).

#### 5.3 Auto-resume (decision 7)

A record that carries the local marker is resumed by the app itself. `StartupSelection.ErasePending` stays the selection (guest open, nothing offered, the account's dataset never opens) and a new
app-level `PendingErasureResumer` (the `GuestEraseTrigger` pattern) collects `network.available`, the retained store, the link and `AppForeground`; when the marked account is the **linked** one, the
network is up and the app is in foreground it runs `transitions.runTransition(EraseGoogleAccount) { resume }`, which is the flow above from the persisted plan with **no re-authentication** (the verified
silent token, `forOwner`). The kind's working text is "Estamos borrando tus datos de este teléfono y de tu Drive." Startup recovery additionally runs the guest-copy step (4) before selection, so even a
phone that stays offline never opens a `Moved` copy as a usable guest.

- **Online**: the blocking progress screen with the text, then the welcome screen.
- **Offline** (superseded by task25: the offline wait is silent and no strip is drawn; the text below is the original design): no blocking screen. The guest is open and usable behind a non-interactive status strip with the same text and, under it, the info icon and "Requiere conexión a internet"; the strip is drawn by
  `DatasetTransitionHost` for `ErasePending`. When the network returns the resumer runs the transition and the strip gives way to the blocking progress.
- **A failure that is not the network** (consent revoked or stale, a 5xx beyond backoff) ends in the host's existing failure screen with its only button, Retry. That Retry is a **user tap**, so it may
  run the interactive fallback: `resume(interactiveFallback = true)` tries the silent token and, when consent is missing, runs `OwnerReauthentication` once. This is the one place the account picker can
  appear after a kill, and it is how a revoked consent never traps the person.
- A pending erase of an account that is **not** linked needs no UI and no action: it resumes when that account signs in (its sign-in is the selection that runs it); other accounts are unaffected.
- Removed: the pending sheet, its buttons, `PendingErase`, `ErasureViewModel.pending`, `markedOwners`, `signInAsOwner`, Profile's pending status and the `erasure_pending_*` strings.

**Does the waiting state offer "Continuar como invitado"? No, and nothing else needs to.** (Superseded in part: there is no waiting strip, so reason (c) below no longer describes a drawn state; the guest is still open and usable while offline.) Reasons: (a) the existing `continueAsGuest` stores the guest link, which signs the person out of the account the
resume needs, so a literal button would orphan the erase; (b) a "dismiss" button is the removed "Ahora no" again; (c) the waiting state is not blocking, because `ErasePending` already opens the guest behind
a strip, so a long offline period never traps the person: the guest is a normal working guest; (d) the one thing that would make that unsafe is a `Moved` copy, which the lock forbids using and which an
account erasure always deletes, so step 4 deletes it first (at the start of the erase and in recovery) and the guest that opens is claim-free, so the lock is never violated and no data is lost: the dataset
still holds everything until the Drive part and the local deletion that the person confirmed twice; (e) no new state, button or string.

### 6. The guest: a migration lock (decision 5)

**Rule.** While the linked account A holds a `Moved` claim (its first backup not verified) the guest copy is only a safety copy of A's data and the guest cannot be used: **"Cerrar sesión" and any account
switch are refused** with "Conéctate a internet para terminar de pasar tus datos a tu cuenta. Después podrás cerrar sesión." The refusal is a typed result of `DatasetTransitions.signOut()`
(`SignOutRefused.MigrationPending`) shown by Profile; `AccountLinkRepositoryImpl.connectDrive` also refuses a different account while a claim is held. When the first base verifies the claim clears and the
guest copy is deleted as today.

**Claim model.** `GuestClaim` is `None | Moved` only. **Removed:** `Diverged`, `markGuestDiverged`, `KeptDivergedGuestException`, the Diverged merge entry and the offer recompute it needed, `GuestCopyState`,
`GuestEraser.guestCopyState`, `RetainedFactsReader`/`RetainedFacts` (no confirmation shows facts), D3's refusals (`LocalEraseRefusal`, `LocalEraseResult.Refused`, both
`sync_backups_missing_erase_refused`/`_unchecked` strings and paths). `mergeAllowed(claim, own)` becomes `claim == null`. `GuestEraser.eraseIfBackedUp` keeps one defensive check: if the guest somehow holds
more than the dataset (a fallback below) it keeps the guest and releases the claim instead of deleting it.

**Erasures.** Every account erasure (the Profile erase, the reaction, D3) deletes a `Moved` guest copy, **even if unreadable**; the decision reads the persisted claim, not the dataset, so a resume after the
dataset file is gone deletes it too. The Profile erase does it early (5.2, step 4); the reaction and D3 do it through `eraseLocal(alsoGuestCopy = claim == Moved)`. The explicit guest erase can never meet a claim.

**Every path that opens the guest while a claim exists:**

| Path | Result |
| --- | --- |
| startup selection after a kill, link `Google(A)`, record `Moved` | `OpenGoogle(A)`; the guest stays closed |
| the same with A's dataset file missing (`GuestWithError`) | the guest copy is then the only copy of the data, so opening it is the data-safe path; `retrySelection` forgets the record and the claim with it; nothing is lost |
| owed sign-out in recovery (task8's erasure, the `effectiveLink` window, the reaction) | the record was cleared first (claim gone with it) |
| the erase's own sign-out | the guest copy was deleted at step 4 and the claim released |
| a pending erase waiting offline (`ErasePending`) | recovery and step 4 already deleted the copy: the guest that opens is claim-free |
| a transition's failure rollback (`TransitionRunner` reopens the guest) | the guest opens behind the blocking `Failed` screen, not interactive; Retry runs the transition again |
| the reaction to an erase made elsewhere, at startup or later | A's session closes and the `Moved` copy is deleted and its claim released before any other delete, so every rollback after that opens a claim-free guest; startup recovery does the same for a record that carries the intent |
| a `Moved` copy that cannot be deleted (reaction, erase step 4, startup recovery) | `ErasureOpenPolicy` refuses the guest while a record that an erase locks still holds the claim: nothing opens, startup shows its retry screen, the reaction its snackbar and the erase its resume |
| welcome → "Continuar como invitado" | unreachable with a claim: sign-out was refused, and an erase released it |
| sign-in as another account B | impossible: it needs the sign-out |

**Must not trap the person.** Erasing A stays possible (it is online-only, but the lock never blocks it); its own sign-out is not the refused path (it clears the claim first). Back up now and "Volver a respaldar" keep
working.

**Migration of existing data.** None (superseded). The first draft released a stored `Diverged` claim and any claim held by a record that is not the linked account's on every start; both only existed in
development builds, so the step and the `diverged` parse alias were removed. A `Moved` claim exists only on the linked account's record: it is set for the linked account inside a transition, and every
change of the link away from it is refused (sign-out, another account's sign-in) or lands in the edit that removes the record.

**Impact on merged tasks:** task5 (`GuestErasure`: no claim can exist), task7 (the Diverged state, its tests, the offer claim flag), task8 (`GuestCopyState`, `RetainedFactsReader`, D3 refusal and strings, the guest-copy
rule in `GoogleDataErasure`), the guest-erase merge-offer refresh (`DatasetTransitions.refreshMergeOffer`, `mergeOffered`), the stage-3 claim tests (grep `Diverged`, `markGuestDiverged`, `GuestCopyState`, `RetainedFacts`).

### 7. D3 stays, only for vanishing without a marker

`confirmBasesMissing` is reached only after `CycleChecks` found no readable marker naming the dataset, on two consecutive cycles, plus the unchanged 404 probe of every last known base. D3's choices stay; its erase
always deletes a `Moved` guest copy and no longer refuses.

### 8. The publish race (what can and cannot be guaranteed)

Drive has no conditional create, lock or fence. Device B lists (no marker); the erasing device E writes the marker and finishes its verification; B's create is accepted.

- **E** deletes everything of the frozen ids and verifies twice, 5 s apart, with ID probes. Marker first means every device that lists after it sees it.
- **B, after its own upload**: one re-list in `CyclePublisher.upload`; a marker now naming its dataset → delete its own file, record the intent, stop.
- **B or any device, at its next listing**: strays of a marked id are hidden and swept, including by a device with no dataset yet.

**Strictly "never `Erased` with a non-marker file left" is not achievable.** Guaranteed: `Erased` only after two empty listings and probes; a later stray is removed by the first device of the account that lists
afterwards (normally B in the same cycle). **The exact residual**: B's create is accepted after E's last listing, B is killed or offline before it lists again, and no other device of the account ever lists again; the
file then stays, hidden from every device (it cannot resurrect data), until some device lists. **Listing-lag residual**: a lag that hides the marker from B's re-list is closed by B's next cycle; a lag that hides an
**earlier** marker from a resume can create a benign duplicate (a resume probes its own marker by ID, which lag does not affect). Observability is the remover's `ERASE_STRAY_REMOVED`; the result stays `Erased`.
`business-logic.md` says "removes every Tallybook backup it can find", never "guarantees none remains". `verificationGap` stays 5 s.

### 9. Required flow (simulation test and device-exit step)

1. The Xiaomi erases, then starts fresh with the same account, creating a new dataset.
2. The tablet opens later: notice → "Entendido" → welcome screen.
3. The tablet signs in with the same account, gets the normal join offer for the NEW dataset and joins it.
4. The old marker never affects the new dataset and the new dataset is never offered as erased. **The tablet's guest is untouched across the whole flow** (its claim is `None`).

Both id orders (the new id lower and higher than the tablet's old one) are tested.

### 10. Telemetry (counts and kinds only)

Never the device name, email, subject, dataset id or file id. New: `ERASE_MARKER_UNREADABLE`, `ERASE_STRAY_REMOVED`, breadcrumb `ErasedElsewhere`, outcome `ERASED_ELSEWHERE`, reason codes `MARKER_MISSING`, `MARKER_INVALID`, `DRIVE_FULL`,
`TARGET_ERASED`, count `MARKERS`. `toString` of every new type omits names and ids; a fixture asserts it for every new payload.

### 11. `DeviceModel`

`DeviceModel` interface in commonMain with `internal expect val deviceModelModule: Module` (the `networkMonitorModule` pattern). Android: `Settings.Global.DEVICE_NAME`, falling back to `Build.MANUFACTURER + " " +
Build.MODEL` when blank or unreadable. iOS: `UIDevice.current.model`. Trimmed, control characters removed, at most 40 characters and 100 UTF-8 bytes; never logged or sent to telemetry; blank → `null`.

### 12. Exports are scoped to their owner (review I1)

`LocalArtifacts.clearExports()` is global today and `AndroidMovimientoExportSharer.writeExport` keeps one file for the whole app. A reaction or an account erase must never delete the guest's or another account's export.
**Attribution**: exports are written under `cacheDir/exports/<ownerKey>/`, `ownerKey` being `guest` or the 16-hex owner tag of the account (the `SHA-256(subject)` tag the protected copies use), and "only the newest copy"
applies per owner. iOS: `NSTemporaryDirectory()/tallybook-exports/<ownerKey>/` (the Account branch compiles but is unreachable: iOS is guest-only). `clearExports(owner: ExportOwner)` with `ExportOwner.Guest | Account(subject)`:
`Guest` clears `exports/guest/` and every legacy file directly under `exports/` (before increment B every dataset was the guest's); `Account` clears only its own directory. The share call passes `ExportOwner.of(session.dataset)`;
the eraser, D3 and `GuestDataWipe` pass their owner. `FileProvider`'s `exports/` path already covers subdirectories.

## Impact on merged work

| Merged | What happens |
| --- | --- |
| task3 `RetainedDatasetEraser`, task8 `ClearAuthority`, gate, marker, open policy | kept; authority `ErasedElsewhere`; the marker gains the persisted plan; exports owner-scoped |
| task5 `GuestErasure`, task7 Diverged, task8 `GuestCopyState`/`RetainedFactsReader`/D3 refusal | simplified or removed (section 6) |
| task10 `DriveErasure` | reworked: marker first, persisted frozen set, I3/I4, renumbered checkpoints |
| task11 `GoogleAccountErasure` | reworked: precondition → persist → guest copy → Drive → local → sign-out; auto-resume; no facts |
| task12 matrix | extended (resume, auto-resume offline, guest copy, lock) |
| task15 view model, task16 UI | replaced by the two dialogs, the info-icon row and the waiting strip; completion sheet, permissions link, pending sheet and Profile pending status removed |
| task17 (paused WIP `8a61303c`) | replaced, re-based on the marker (task29) |
| task18 docs | replaced by task30 |

## Tasks

| Task | Unit | Blocked by |
| --- | --- | --- |
| [task19](task19/task.md) | Marker model, packed ids, lenient attribution, `SyncFile` variants, `createEraseMarker`, the thirteen `SyncRemote` fakes, telemetry symbols, sink | merged 1–17 |
| [task31](task31/task.md) | Exports scoped to their owner | — |
| [task20](task20/task.md) | `DeviceModel` | task19 |
| [task21](task21/task.md) | `OwnerDrive.listing()`, hidden marked ids, call sites, `TargetErased`, debug plant | task19 |
| [task32](task32/task.md) | Claim simplification: `None | Moved`, migration, facts removal, D3 without refusals | — |
| [task22](task22/task.md) | Cycle: marker check before analysis, one post-upload re-list, sweep, `MarkersOnly` | task21 |
| [task23](task23/task.md) | Reaction: persisted intent, finisher, silent transition, notice, `OwedSignOut` typed | task19, task31, task32 |
| [task24](task24/task.md) | `DriveErasure` rework + `ErasureSteps` + every literal-step test site | task19, task21 |
| [task25](task25/task.md) | `GoogleAccountErasure` rework, persisted plan, guest-copy step, auto-resume | task20, task23, task24, task32 |
| [task26](task26/task.md) | Erasure UI: info-icon row, two dialogs, no sheets, `TallybookNoticeDialog` (the waiting strip was superseded) | task25 |
| [task28](task28/task.md) | Single-device simulation matrix | task25 |
| [task27](task27/task.md) | Welcome notice and the reaction's snackbar | task23, task26 |
| [task33](task33/task.md) | Sign-out lock (logic and Profile message) | task23, task26, task32 |
| [task29](task29/task.md) | Multi-device world | task22, task23, task25, task28, task33 |
| [task30](task30/task.md) | Docs | all |

Waves: A = task19, task31 · B = task20, task21, task32 · C = task22, task23, task24 · D = task25 · E = task26, task28 · F = task27, task33 · G = task29 · H = task30.

(Numbers are kept from revision 1 where the unit survived; task31 to task33 are new.)

Within a wave no two tasks edit the same file. Ownership:

- `SyncReport.kt`/`DataOperation.kt` symbols: task19 declares all; `SyncStatus.ErasedElsewhere` + branches: task22.
- `ErasedElsewhereSink` (interface and `None`) lives in task19 so task22 (caller) and task23 (implementation) share a wave. DI lines (`SyncModule.kt`, `DatasetModule.kt`, `AppModules.kt`, `deviceModelModule`): stated per task, applied by the orchestrator.
- `RetainedDatasetRepository(+Impl)`, `RetainedDocument.kt`: task32 (wave B: claim), task23 (C: intent, notice, `ClearAuthority`), task25 (D: the persisted plan on the marker). `RetainedDatasetEraser.kt`: task31 (export scope), then task23, then task25 (`eraseGuestCopy`).
- `DatasetTransitions.kt`, `StartupSelection.kt`, `DatasetRecovery.kt`, `TransitionState.kt`, `DatasetTransitionHost`: task32 (`mergeOffered`/`mergeAllowed`, recovery migration), task23 (`FinishErasedElsewhere`, silent kind), task25 (recovery guest-copy step), task26 (the waiting strip), task33 (`signOut` guard) in successive waves.
- `GoogleAccountErasure.kt`: task32 (compile patch for the removed facts only), task24 (checkpoint constants only), task25 (everything else).
- `ErasureSteps.kt` and every literal-step test site (`GoogleAccountErasureSimTest.kt:71,101`, `ErasureInterruptionTest.kt:41,213`, `GoogleAccountErasureTest.kt:433` and `ALL_STEPS`, `ErasureCrashMatrixTest`, `ErasureMatrixSupport.kt:40`, `DriveErasureTest`, `SyncDebugControlsTest`, `SyncToolsBindingsTest`): **task24 only**, an explicit exception to the file ownership of tasks 25 and 28.
- `erasure_strings.xml` (four locales): task23 (the reaction failure string), task25 (working/failed text), task26 (dialogs, the offline row). `sync_strings.xml` and Profile's backup status text: task22, then task32 (D3 refusal strings removed). Notice strings: new `erased_elsewhere_strings.xml`, task27. `sign_out_blocked_migration`: task33.
- `FakeDrive.kt`, `SimDevice.kt`, `WorldInvariants.kt`, `WorldScenario.kt`, `SimWorld.kt`: task28 then task29. `App.kt`: task26 then task27. `TallybookConfirmationDialog.kt`: task26 only. Docs: task30 only.

**The `SyncRemote` fakes (13 files, assigned).** Task19 adds `createEraseMarker` to `SyncRemote`; every implementer gets the stub in task19 (one shared `unsupportedMarkerCreate()` in `commonTest`): `FakeDrive`, `SimPhone`, `SyncCycleHarness`,
`DriveErasureRig`, `GoogleAccountErasureBed`, `SyncApplierTest`, `UploadVerifierTest`, `SyncFileFetcherTest`, `PoisonFilesTest`, `DriveWipeTest`, `AssociationCheckpointWiringTest`, `NoGoogleCallsAtStartupTest`, `GuestSessionBindingsTest`. They are
upgraded to real marker behavior by the task that needs them: `SyncCycleHarness` (task22), `PoisonFilesTest` and `DriveWipeTest` (task21), `DriveErasureRig` (task24), `GoogleAccountErasureBed` (task25), `FakeDrive` and `SimPhone` (task28, then
task29). `SyncApplierTest`, `UploadVerifierTest`, `SyncFileFetcherTest` and the three DI tests keep the stub. Rigs that construct `OwnerDrive(` (`AssociationHarness`, `WholeCopyChoiceRig`, the rigs above) need no edit: the new parameter has a default.

## Test plan (each task lists its own, failing first)

- Marker-first ordering; a crash at each of the nine checkpoints and at each delete; an interrupted erase auto-resuming online, and waiting offline (silently; the strip was superseded) then resuming when the network returns; another device reacting offline → online, including a kill
  between the file delete and the clear; the publish race in both orders and its residual; an old marker against a new dataset and a join (both id orders); a corrupt marker; the guest rules (a `Moved` copy deleted by every erasure, unreadable included, early in
  the Profile erase, never otherwise touched); the notice persisted across a kill; the sign-out lock; the Profile row online and offline; simulations at 200 seeds extended with multi-device erasure.
- The required flow (section 9) with the tablet's guest asserted byte-identical.

## Dead-code sweep (exit step, after task26 and task30)

Before the device exit, one sweep checks that nothing from the superseded decisions survives: the local-access setting,
`DatasetAccess`, `last`, Diverged, the D3 refusals, `BusyLabel`, the claim sheet, and the explain, completion and pending
sheets. Only absence tests may remain (the `diverged` parse alias was removed with the development builds).

1. Every string key in `composeResources` is referenced from code. Check this with a resource test that fails on an
   unreferenced key, or with a grep recorded in the report.
2. In the files stage 4 touched, no public or internal class, function or DI binding is left with zero callers outside
   tests.
3. No test exercises only removed behavior.
4. No debug hook or checkpoint remains for a step that no longer exists.

The report lists what was found and what was removed.

## Device exit (replaces the Google erasure items of the stage-4 exit)

Xiaomi and the Android tablet, both linked to the same account with data; Google consent by hand; a single connected device confirmed before each install; no simulators. **The user turns airplane mode on and off by hand; no `adb` setting is changed.**

1. **Names**: on both devices confirm `Settings.Global.DEVICE_NAME` is **non-blank** on MIUI (Xiaomi) and on the tablet (Settings → About phone, or a read-only `adb shell settings get global device_name`), and record what the fallback would show (read-only
   `adb shell getprop ro.product.manufacturer` and `ro.product.model`). The other device's notice must show exactly the name recorded.
2. **The row**: online, Profile shows the "Borrar datos" button; the user enables airplane mode: the row becomes the non-interactive info icon with "Requiere conexión a internet" (not focusable as a button, TalkBack reads the text); back online it is a button again. The
   guest erase works offline.
3. **Erase on the Xiaomi (online)**: "Borrar datos" → dialog 1 → "Continuar" → dialog 2 → "Borrar" (busy) → the account picker (a wrong account is refused and nothing changes) → progress → the welcome screen, no completion sheet and no permissions link. Inspector: exactly the
   marker file, no base or change; the phone holds no dataset, protected copy, leftover or export of the account, the guest's and other accounts' exports remain; Google's permissions page still lists Tallybook. A connection that drops between the dialogs → the existing offline message, nothing changed.
4. **Auto-resume**: hold `ErasureSteps.DriveMarker` and force-stop → reopen shows "Estamos borrando tus datos de este teléfono y de tu Drive." and ends on the welcome screen with no sheet and no buttons; repeat for `FirstDelete` and `LocalFiles`. **Offline resume**: as amended in `stage-4/tasks.md` exit step 4 (silent completion on the guest, the notice on the
   next sign-in of that account).
5. **Guest copy and the lock**: A links and moves guest data (hold the first base with the debug delay): "Cerrar sesión" is refused with the user's message, online or offline; erase of A while the claim is held deletes the guest copy first (the guest that opens afterwards is empty) and
   completes; with the claim cleared (first base verified) sign-out works.
6. **The tablet reacts**: foreground it after the Xiaomi's marker exists → no progress screen, the welcome screen with the dialog "Tus datos fueron borrados / Se borraron desde tu otro dispositivo ({Xiaomi name})"; force-stop before "Entendido" → the dialog returns; "Entendido" clears it for good;
   its guest is intact; an injected failure shows the snackbar with retry.
7. **Offline return**: recreate the data, erase on the Xiaomi; the user puts the tablet in airplane mode, edits on it, reopens: it still shows its data; back online it reacts and the edit is gone.
8. **Required flow**: after the Xiaomi's erase, sign in on it with the same account and create a new dataset (Drive holds only the marker, so the app creates one); the tablet (not yet reacted) opens → notice → "Entendido" → welcome; sign in on the tablet → the normal join offer for the NEW
   dataset → join; edits flow both ways; the old marker causes no reaction and no offer of the new dataset as erased; the tablet's guest is untouched throughout.
9. **Corrupt marker** (debug plant): no reaction, backups continue, one event. Repeat steps 3 and 6 with the roles swapped.

The iPhone stays deferred to "iOS physical end-to-end"; every task still compiles `:shared:compileKotlinIosArm64` and the iOS test sources.

## Challenges to the proposals and answers

1. Marker ids in properties, packed and comma-separated (not a body, not one property per id): zero extra requests, atomic with creation. One marker with a hard cap; above it the erase refuses before changing anything (possible because the erase is online-only again).
2. The id set is frozen when the erase starts and persisted with the local marker: a resume can never delete a dataset created afterwards.
3. The marker check precedes the analysis; marked ids are hidden from every listing consumer (including `DatasetConvergence.lowerDataset`), by **dataset id for every file class**.
4. Dedicated `UnreadableMarker`; a corrupt marker does not pause sync.
5. **The reaction is intent-driven**, not a foreground-waiting consumer; recovery and selection share one finisher; "intent present + file missing" never becomes `RetainedDatasetFileMissing`.
6. **The waiting screen has no "Continuar como invitado"** (5.3): a literal button would sign the person out of the account the resume needs, and a dismiss button is the removed "Ahora no". The guest that opens is non-blocking (the strip itself was superseded) and is made safe by deleting a `Moved` copy first.
7. **The `Moved` guest copy is deleted early in the Profile erase** (step 4, before the Drive marker), a small departure from "Drive first, then local": it is account data, needs no network, and doing it before a possible offline wait removes the only way the lock could be violated.
8. **Auto-resume without re-authentication**; the account picker appears only on the failure screen's Retry (a user tap) when the silent token cannot be had, so a revoked consent never traps the person.
9. "Never `Erased` with a stray left" is not achievable (section 8).
10. The lock cannot be absolute: two fallbacks (missing dataset file, a failed transition) open the guest; both are data-safe and not interactive.
11. Marker writes arrive in wave C/D, after the guest rework (task32, wave B), so the guest rule never changes under a live marker.

## Open points for the user

1. **The lock's message when online but the first backup cannot verify** (Drive full, file too large, update required): the user's text says "Conéctate a internet"; a reason-specific text, or another way out than erasing, may be wanted.
2. ~~**The waiting strip's wording and look**:~~ superseded (no strip is drawn): the approved lines are the message and "Requiere conexión a internet"; confirm they appear as a strip over a usable guest (decision of 5.3) rather than a blocking screen.
3. **Early guest-copy deletion (step 4)**: confirm that an erase deletes a `Moved` guest copy at its start (before Drive) instead of with the local files.
4. **Copy**: approved (see "Copy status: all approved").

## Docs (task30)

`business-logic.md`, "Access, association and backup", to amend or add: the Profile erasure ("Borrar datos", online only and why the row says so, two confirmations and the account chooser, the marker, never removed, the order, automatic resume with the waiting message and the info line,
no completion message, the Drive permission not revoked and where to remove it); other devices (they erase their own data at their next sync or open, one notice, unsent edits lost, offline phones whenever they return, the account is not named); the **migration lock** (sign-out and account
switch refused while the first backup of moved data is unverified, with the user's message; the claim is only moved or none; every account erasure deletes the guest copy of moved data, unreadable included, and the Profile erase does it first; the guest is otherwise never touched; existing claims
released at upgrade); a fresh start with the same account is a new dataset the old marker never affects; what is and is not erased (other Drive files, shared files, system copies, offline phones, protected copies, other owners' exports); D3 now only for backups that vanish without a marker and never
refusing; the guarantee wording of section 8.
