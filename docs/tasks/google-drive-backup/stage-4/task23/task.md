# Stage 4 / Task 23 — The reaction: persisted intent, finisher, silent transition, notice, `OwedSignOut`

Blocks: task25, task27, task29, task33. Blocked by: task19, task31, task32. Redesign: [erasure-redesign.md](../erasure-redesign.md) section 4.

## Goal

When a cycle (task22) asks for it, the device persists an **intent**; from then on the local erase of that account, the clear, the owed sign-out and the persisted notice run from the intent alone, with no Drive call, and survive a kill at any step. The guest and every other account are untouched
except that a `Moved` guest copy goes with the account. The reaction draws no progress. Nothing triggers it until task25 writes a marker, and nothing shows the notice until task27.

## Context

- `RetainedDatasetEraser.eraseLocal(subject, scope, authority, alsoGuestCopy, afterFile)` (now exports owner-scoped, task31), `ClearAuthority` (task8: `LocalErase`, `ErasureCompleted`), `RetainedDatasetRepository(+Impl)`, `RetainedDocument`, `RetainedRecord` (`googleErasePending`, `guestClaim`, `convergedFrom`), `StartupSelection`
  (`ErasePending`, the file-missing check), `DatasetTransitions` (`observeChanges`, `applyLocked`, `applySelection`, `runTransition`, `dataset()`), `DatasetRecovery.finishOwedSignOut` (private), `GoogleAccountErasure.finishOwedSignOut` (private, left to task25), `TransitionState.ownsItsProgress`, `DatasetTransitionHost`,
  `OpenPolicy`, `ErasureGate`, `GuestEraseTrigger` (the conflated-channel pattern), `AssociationViewModel.offerTarget()`.
- Task19's `ErasedElsewhereSink(owner, namedIds, device)`, `sanitizeDeviceName`, `DataOperation.ERASED_ELSEWHERE`; task32's two-state claim.

## Behavior

- **The intent is a record field**: `RetainedRecord.erasedElsewhere: ErasedElsewhereIntent?` (`device: String?`, sanitized), `toString` omits the device. `RetainedDatasetRepository.markErasedElsewhere(subject, namedIds: Set<DatasetId>, device: String?)`, **one DataStore edit** that requires the record to exist, **`record.dataset.id` or `record.convergedFrom` to be in `namedIds`** (review I1:
  a stale request after the record moved to a new dataset D2 changes nothing and returns a typed `NotApplicable`), not to carry `googleErasePending`, and sets the intent (idempotent: the same intent again is a no-op, a different device name keeps the first). The document invariant: intent and local marker are exclusive. `retain`/`convergeTo` of a record with an intent are refused like a
  marked one; the open policy refuses to open a dataset whose record carries an intent. The document version follows what task8 did for `googleErasePending` (read that code; an old document parses with no intent).
- `ClearAuthority.ErasedElsewhere`. `clear(subject, ErasedElsewhere)` requires the intent to be present on the record (otherwise `ErasePendingException`), removes the record and, **in the same edit**, sets `retained_sign_out_pending = subject` and the notice key from the intent's device. `LocalErase` on a record with an intent fails like on a marked one. `ErasureCompleted` and `LocalErase` never set the notice.
- `ErasedElsewhereNotice(device: String?)` and, on the repository, `erasedElsewhereNotice: Flow<DataOutcome<ErasedElsewhereNotice?>>` and `suspend fun acknowledgeErasedElsewhere()`. Its own string key `retained_erased_elsewhere_notice` (absent = none, empty = unnamed, else the name); a second reaction overwrites it; the account is not named. A failed read or write is a failure, never "none".
- **`OwedSignOut`** (`core/data/dataset`): the logic of `DatasetRecovery.finishOwedSignOut` and `GoogleAccountErasure.finishOwedSignOut` in one class with a **typed outcome** (`NothingOwed`, `SignedOut`, `StaleFlagCleared` (the link was no longer that account's), `SignOutFailed` (flag kept, reported), `Unreadable`) and a **checkpoint hook** `afterSignOut: suspend () -> Unit` (task25 passes `SignedOut`).
  It never throws. `DatasetRecovery` and `DatasetTransitions.signOut` use it now; `GoogleAccountErasure` keeps its private copy until task25.
- **The sink**: `ErasedElsewhereReaction` implements `ErasedElsewhereSink`: `requested` calls `markErasedElsewhere` (on the app scope, no foreground wait, no transition) and `ErasureGate.hold(subject)`. A `NotApplicable` result is dropped silently. The channel is conflated; many requests are one write.
- **The finisher** (`ErasedElsewhereFinisher`, one class): given the record with an intent, under the transition lock, re-reads the record and link: (1) the record still carries the intent; otherwise returns without effect; (2) closes the owner's session if it is the open one and opens the guest; (3) `eraseLocal(subject, AllGoogleData, ErasedElsewhere, alsoGuestCopy = record.guestClaim == Moved)`
  (the guest copy is account data: deleted even if unreadable; the decision reads the persisted claim, so a resume after the dataset file is gone deletes it too); (4) the clear; (5) `OwedSignOut.finish`. It is called from **both** `DatasetRecovery.recover` (startup, before selection) and the transition below.
- **Selection**: `StartupSelection.FinishErasedElsewhere(record)` is chosen when the record that would open carries an intent, **before** the file-missing check (intent present + file missing finishes the reaction, never `RetainedDatasetFileMissing`) and before `OpenGoogle`; it opens the guest and offers nothing. `DatasetTransitions.dataset()`, `DatasetTransitionHost` and `AssociationViewModel.offerTarget()` (and any exhaustive `when` the compiler
  finds) handle it. `observeChanges` already re-selects on a retained change, so the intent itself triggers `applySelection`, which calls the finisher **only when the selection is `FinishErasedElsewhere`** (a no-op never enters a `Working` state). There is no foreground-waiting consumer.
- **No progress text**: `TransitionKind.ErasedElsewhere` with `ownsItsProgress = true` (the host draws no blocking screen); a failure leaves the state idle and is delivered through `ErasedElsewhereReaction.failures: Flow<Unit>` and `retry()` (re-runs the finisher) to an app-level snackbar host (task27). The failure is reported through
  `DataFailureReporter` under `DataOperation.ERASED_ELSEWHERE` with a fixed-message exception. The intent makes the next start or re-selection retry it.
- Strings: `erased_elsewhere_failed` in `erasure_strings.xml` (four locales; es "No pudimos terminar de borrar tus datos. Inténtalo de nuevo." is **PROPOSED**). The `TransitionKind.entries` host test still resolves every kind (an owns-its-progress kind needs no working copy).
- DI lines for the orchestrator: the real reaction replaces `ErasedElsewhereSink.None`.

## Tests (failing first; real controller, file-backed datasets; `FakeRetainedDatasetRepository` where the interface is faked)

- Repository: `markErasedElsewhere` is one atomic edit; a stale request (record moved to D2, ids not matching) changes nothing and returns `NotApplicable`; a marked record refuses it; `clear(ErasedElsewhere)` sets the sign-out flag and the notice atomically (a simulated DataStore failure leaves everything unchanged) and fails without an intent; `LocalErase` on an
  intent fails; the other authorities never set the notice; acknowledge clears exactly the notice; a second clear overwrites the name; an unreadable value is a failure; an old document parses.
- **Stale request after a new dataset**: A's record moved to D2 (same account); a request naming only D1 → nothing erased, no notice, D2 opens and syncs.
- Reaction, happy path: A open and dirty, B's record and files and the guest present → A's dataset, `convergedFrom`, proven orphan, protected copies and A's exports gone, **B's parsed record, every B file and B's export byte-identical, the guest file and the guest's export byte-identical** when A's claim is `None`; link `Undecided`, flag cleared, notice present with the device name;
  with A's claim `Moved` the guest copy is deleted (also when the guest file is corrupt) and the guest is a fresh open session; a claim held by B leaves the guest untouched.
- **Kill at every step** (`KillPlan` + restart, each asserting **zero Drive requests** from recovery): after the intent and before the session close; after the close; **after the files are deleted and before the clear (the record is present, its file missing)**: startup finishes the reaction, the selection is never `RetainedDatasetFileMissing`; after the clear before the sign-out (recovery signs out, link
  `Undecided`, `OpenGuest(false)`, notice still there); after the sign-out before the flag clears. The notice survives every kill and is cleared only by `acknowledgeErasedElsewhere`.
- Unsent edits are lost without a publish attempt; the gate stops the coordinator at the request; a request in the background only writes the intent (no close starts until foreground); two requests are one erase.
- Guards: a marked record (own erasure pending) ignores a request; link on another account (B linked) → A's intent finishes when A is next the one selected without touching B; record gone → no effect. A record of another account reacts later: A not linked, B linked → nothing; sign in as A → the first cycle writes the intent → it finishes.
- No `Working` state is published for a no-op finisher call; the failure path publishes nothing blocking, emits `failures` once, and `retry()` finishes it. `OwedSignOut`: both former behaviors with their tests (the erasure's reached-checkpoint order through the hook; the recovery's never-throws, keep-the-flag-and-report), and each typed outcome.
- Telemetry/log privacy: the failure report and every `toString` carry no name or id.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
