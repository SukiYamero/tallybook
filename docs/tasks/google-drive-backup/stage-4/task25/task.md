# Stage 4 / Task 25 — `GoogleAccountErasure` rework: persisted plan, guest-copy step, Drive, local, sign-out; auto-resume

Blocks: task26, task28, task29. Blocked by: task20, task23, task24, task32. Reworks task11. Redesign: [erasure-redesign.md](../erasure-redesign.md) sections 5 and 6.

## Goal

Erasing the signed-in account's data, online only, validates first, persists a plan with the local marker, deletes a `Moved` guest copy, writes its Drive marker before any delete, deletes the account's Drive data, then the phone's, signs out and lands on the welcome screen. A kill at any of its nine checkpoints resumes **by itself**, without
re-authentication or a tap; offline it waits and resumes when the network returns. There is no pending sheet. The UI that shows it is task26.

## Context

- `GoogleAccountErasure` (`preflight`, `erase`, `refusalBeforeAnything`, `markAndStop`, `eraseDriveThenPhone`, `finishOwedSignOut`, `ErasePreflight`, `ErasureOutcome`, `ErasureRefusal`), `RetainedDatasetEraser` (`eraseLocal`; task31 scoped exports, task23 added the authority), `RetainedDatasetRepository` (`markGoogleErasePending`), `ErasureGate`, `DriveErasure`, `ErasePlan`, `ErasureSteps` (task24),
  `OwedSignOut` (task23), `DeviceModel` (task20), `DatasetRecovery`, `StartupSelection.ErasePending`, `DatasetTransitions`, `NetworkMonitor`, `AppForeground`, `GuestEraseTrigger` (pattern), `SyncDebugControls`, the `SimDevice` graph binding of the erasure pieces (task11's seam).
- Task32: the claim is `None | Moved`, facts are gone, `Ready(owner)` has no facts. Online-only: no owed Drive job exists.

## Behavior

- `ErasePreflight`: `Ready(owner)` (its `toString` shows nothing), `NoRetained`, `NotSignedInAsOwner`, `LocalStorage`. **No network branch** (the Profile row hides the action offline, task26); `ErasePreflight.Offline` and the preflight's `network.available` read are deleted. `ErasureRefusal` gains `TooManyDatasets`; `Offline` stays only as the result of the first Drive call failing.
- `erase()` steps (named `ErasureSteps`; the interactive owner re-authentication is still the caller's step right before, task26):
  0. **Precondition**, nothing changes if it fails: linked as the owner; `listingRaw` through `VerifiedDriveTokens.forOwner`; `generateIds(1)` for the marker; `ErasePlan.from(listing, ownIds = {record.dataset.id, record.convergedFrom}, id)` (`TooManyDatasets` → `Refused(TooManyDatasets)`, mapped by the UI to the generic `erasure_message_could_not_start`).
  1. gate → `retained.markGoogleErasePending(subject, plan)`: **one edit** writes the local marker and the plan `(frozenIds, markerFileId)` on the record (the marker becomes `googleErasePending: ErasePlan?`; document handled like task8's field; a failed edit is `Refused(LocalStorage)`, gate released) → `Persisted`.
  2. close the owner's session when open, `ensureOpen(Guest)` → `SessionClosed`.
  3. **Guest copy**: `RetainedDatasetEraser.eraseGuestCopy(subject)` (new, idempotent): when the record's claim is `Moved`, close the guest session if open, delete the guest database and sidecars **even if unreadable**, release the claim in the record, reopen a fresh guest → `GuestCopyErased` (reached also when there is nothing to do). Needs no network.
  4. `erasureFor(drive).erase(plan, stagedFileIds(owner), EraseStamp(deviceModel.name(), clock.now()), ::reportProgress)`; `DriveMarker`, `FirstDelete`, `DriveClean` are reached inside it; `Incomplete` ends with `ErasureOutcome.Incomplete(reason)`, **keeps the local marker** and releases nothing else; the cause (offline, Drive error) decides the resume below.
  5. `eraser.eraseLocal(subject, AllGoogleData, ErasureCompleted, alsoGuestCopy = false, afterFile = LocalFiles)` (exports owner-scoped; the guest copy was handled at step 3), then the clear, which sets `signOutPending` in the same edit → `RecordCleared`.
  6. `OwedSignOut.finish(afterSignOut = SignedOut)`; the grant is not revoked.
- **Resume** (`resume()`): the same function from the persisted plan, idempotent at every checkpoint (the redesign's kill table); it needs **no re-authentication**: the verified silent token (`forOwner`). It is run by `PendingErasureResumer`, an app-level class (the `GuestEraseTrigger` pattern) that collects `network.available`, the retained store (a record with `googleErasePending`), the
  link and `AppForeground`, and, **only when the marked account is the linked one, the network is up and the app is in foreground**, calls `transitions.runTransition(EraseGoogleAccount) { resume() }`. A marked account that is not linked waits for its sign-in (no UI, other accounts unaffected). The kind's working text is
  "Estamos borrando tus datos de este teléfono y de tu Drive." (approved copy; the key `erasure_google_working`, four locales); there is no failure screen (approved snackbar text: "No pudimos terminar de borrar tus datos" / "Inténtalo de nuevo."). Offline → no transition is entered (task26 draws the waiting strip from `ErasePending`); on a non-network failure (consent, 5xx) the transition ends in
  the host's failure screen whose **Retry** is a user tap and runs `resume(interactiveFallback = true)`: silent token first, and when consent is missing a single `OwnerReauthentication` (wrong account refused, nothing changes).
- **Recovery** (`DatasetRecovery.recover`, before selection, every start, no network): for each record carrying `googleErasePending`, run `eraseGuestCopy(subject)`, so a phone that stays offline never opens a `Moved` copy as a usable guest.
- `StartupSelection.ErasePending(dataset)` stays (guest open, nothing offered, the account's dataset never opens, the gate and open policy unchanged). The pending sheet's supporting code (`PendingErase`, `markedOwners`, `signInAsOwner`) is deleted in task26.
- Guest bookkeeping: nothing calls `markGuestDiverged` (gone) or `GuestEraser` for this account; after the clear `hasPendingErase()` is false; while the erasure is only pending, a claim that was `Moved` is already released at step 3; a claim held by another account's record is untouched (the lock makes that case unreachable, the migration releases legacy ones).
- Debug controls list the nine steps through the constants (task24 did the list). `SimDevice` gets a fake `DeviceModel` with a settable name (test sources are task28's; this task adds only the production binding lines for the orchestrator). `GoogleAccountErasureBed` (this task owns it) gets real marker behavior.
- Telemetry: unchanged keys; no name, id, subject or email anywhere, including `toString` of the outcome types.

## Tests (failing first; real controller, file-backed datasets, `FakeDrive`; the crash and block matrix is task28)

- **Order**: precondition (no change on failure) → gate → the plan persisted with the local marker (one edit) → session closed → guest copy → Drive marker read back before the first delete (audit order) → local → sign-out; Drive ends with only the marker; the marker carries the fake device name; `TooManyDatasets` (61 ids) refuses with nothing changed.
- **Guest**: claim `Moved` (readable and a corrupt guest file): the guest copy is deleted **at step 3, before any Drive request**, the claim released, the open guest a new epoch over a fresh file; claim `None`: the guest file and session untouched (byte-identical, same epoch); a claim held by B's record leaves the guest and B untouched.
- **Other accounts untouched**: B's parsed record and every B file and export byte-identical (databases, `convergedFrom`, protected copies, a proven-B orphan, an unprovable orphan), as in task11.
- **Resume**: a run killed after each checkpoint completes through `PendingErasureResumer` with exactly one marker, no re-authentication call (a recording fake asserts zero `OwnerReauthentication` calls on the happy resume), and the final state: markers only on Drive, no database, copy, leftover or export of A, record and local marker gone, link `Undecided`, flag cleared.
- **Offline resume**: kill at `FirstDelete`, restart offline → no transition runs, the guest session is open and claim-free, A's dataset does not open, nothing of A syncs, zero Drive requests; the network returns → the resumer runs the transition and completes. A marked account that is not linked: nothing runs until its sign-in; B syncs and publishes meanwhile.
- **Failure paths**: a consent failure on resume → `Failed` whose Retry (a user action) runs the interactive fallback once; the wrong account is refused and nothing changes; a delete failure keeps the marker and the next network event retries; a failed marker write is `Refused(LocalStorage)`, gate released, the session still publishing.
- **Recovery**: the guest-copy step runs from `DatasetRecovery` with the network down; the window after the clear (kills at `RecordCleared` and `SignedOut`) lands on the welcome screen with `OpenGuest(false)`, no association offer, zero Drive calls from recovery.
- Preflight: `Ready(owner)` with no facts; offline is not a preflight answer; refusals as before. Telemetry privacy fixture as task11.

## Approved addition (user decisions after the spec; supersede the redesign where they differ)

**Errors.** The Google erase has no failure screen.
- During the first run (dialog 2 busy), an error is a snackbar above the dialog, and "Borrar" is enabled again.
- During an online auto-resume, a failure is a snackbar with a "Reintentar" action. That tap may run the one interactive re-authentication fallback of redesign 5.3.
- The text is shared with the reaction's snackbar (one string, approved): "No pudimos terminar de borrar tus datos. Inténtalo de nuevo."

**Online resume on reopen** (A linked, network up). The working text "Estamos borrando tus datos de este teléfono y de tu Drive." shows, then the welcome screen.

**Offline wait, then silent completion.** This replaces the earlier "blocking progress, then welcome" addition and the waiting strip, which is removed with its strings.
1. While the erase waits offline, the guest opens and is used normally. Nothing about the erase is shown.
2. When the network returns, `PendingErasureResumer` finishes the erase silently in the background:
   - no blocking progress and no modal;
   - the person is never taken off the guest;
   - at the end, A is signed out and the link becomes the **guest** link, not `Undecided`, so there is no welcome screen;
   - the open guest session is never closed or reopened. Use the transition's "already open" settle path. If that is not possible, report the cost before choosing another path.
3. A notice keyed by A's subject is persisted in the same edit that clears A's record. It is shown only when the person next signs in with A (see task27). Signing in with another account never shows it.
4. A non-network failure during the silent resume shows no snackbar while in guest. The persisted intent stays and retries on the next foreground with the network. A persistent consent failure is resolved by the interactive fallback when the person next signs in with A.

**Tests.**
- Silent completion keeps the guest session open (same session, same epoch), with no welcome screen and no modal.
- The link ends as `Guest`, and the notice keyed by A is persisted.
- A kill mid-silent-resume is resumed on the next start.
- Guest edits made during the wait survive.
- A non-network failure while in guest shows nothing and retries later.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. Device: with task26 (exit steps 3 and 4).
