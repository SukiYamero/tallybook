# Stage 4 / Task 23 — The reaction: `ErasedElsewhere` transition, persisted notice, `OwedSignOut`, clear authority

Blocks: task25, task27, task29. Blocked by: task19. Redesign: [erasure-redesign.md](../erasure-redesign.md#4-the-reaction-on-another-device-erasedelsewhere).

## Goal

When a cycle (task22) asks for it, the device erases its local data for that account, clears the record, signs the account out
to the welcome screen and persists one notice that survives a kill until the person acknowledges it. Everything after the clear
is owed durably, so a kill at any step resumes. The guest and every other account are untouched, and the guest claim is
released with the record. Nothing triggers it until task24 writes a marker, and nothing shows the notice until task27.

## Context

- `RetainedDatasetEraser.eraseLocal(subject, scope, authority, alsoGuestCopy, afterFile)`, `ClearAuthority` (task8:
  `LocalErase`, `ErasureCompleted`), `RetainedDatasetRepository(+Impl)`, `RetainedDocument` (the `retained_sign_out_pending`
  string key), `DatasetTransitions` (`runTransition`, `applyInForeground`, `TransitionKind`), `DatasetTransitionHost`
  (copy per kind; a test iterates `TransitionKind.entries`), `DatasetRecovery.finishOwedSignOut` (private),
  `GoogleAccountErasure.finishOwedSignOut` (private), `GuestEraseTrigger` (the conflated-channel pattern),
  `ErasureGate`, `AppForeground`.
- Task19's `ErasedElsewhereSink`, `sanitizeDeviceName`, `DataOperation.ERASED_ELSEWHERE`.
- The claim is a field of the record: clearing the record releases it, and `GuestEraser` derives everything from the record
  (see the redesign, section 6). This task must not touch the guest.

## Behavior

- `ClearAuthority.ErasedElsewhere`. `clear(subject, ErasedElsewhere)`: on a record carrying `googleErasePending` it fails with
  `ErasePendingException` (that device's own resume governs; no notice); otherwise it removes the record and, **in the same
  DataStore edit**, sets `retained_sign_out_pending = subject` and the notice key. `LocalErase` and `ErasureCompleted` never
  set the notice. A failed read or write is a failure, never "none" (the task8 rule). Every `clear` call site keeps its
  authority (a test per site already exists from task8; add this one).
- `ErasedElsewhereNotice(device: String?)` (its `toString` omits the name) and, on the repository,
  `erasedElsewhereNotice: Flow<DataOutcome<ErasedElsewhereNotice?>>` and `suspend fun acknowledgeErasedElsewhere():
  DataOutcome<Unit>`. Storage: a separate string key `retained_erased_elsewhere_notice` (absent = none, empty = unnamed device,
  else the name through `sanitizeDeviceName`). A value that cannot be read is a failure; an existing notice is overwritten by a
  newer one (one message). `retain` of a new record never clears a notice.
- `OwedSignOut` (`core/data/dataset`): the logic of `DatasetRecovery.finishOwedSignOut` and `GoogleAccountErasure.finishOwedSignOut`
  in one class (`finish(subject)` and the startup variant that reads the flag): sign out only while the link is still that
  subject's, clear the flag, never throw, report a failed sign-out and keep the flag. `DatasetRecovery` and
  `DatasetTransitions.signOut` use it; **`GoogleAccountErasure` is not edited here** (task25 switches it; it keeps its private
  copy until then, so the wave has no file collision).
- `ErasedElsewhereReaction` (app-level, implements `ErasedElsewhereSink`): `requested` puts `(owner, device)` on a conflated
  channel consumed on the app scope; it waits for `AppForeground.isForeground` like `applyInForeground` and runs
  `transitions.runTransition(TransitionKind.ErasedElsewhere)`:
  1. under the lock re-read the store and the link: the link is `Google(owner.subject)` (through `effectiveLink`), the record
     exists, is not marked; otherwise return with no effect;
  2. close the owner's session when it is the open one, then `ensureOpen(Guest)`;
  3. `eraser.eraseLocal(subject, AllGoogleData, ErasedElsewhere, alsoGuestCopy = false)`;
  4. `OwedSignOut.finish(subject)`.
  A failure rolls back through the runner (the guest reopens, the host shows Retry); the record is still there and the next
  cycle asks again. Several requests while one runs coalesce. `TransitionKind.ErasedElsewhere` with working and failure copy in
  all four locales (es proposed: "Aplicando el borrado de tus datos." / "No pudimos terminar de actualizar tus datos" +
  "Inténtalo de nuevo.", **not part of the approved copy**), mapped in `DatasetTransitionHost`. A failure is reported through
  `DataFailureReporter` under `DataOperation.ERASED_ELSEWHERE`, with a fixed-message exception.
- Binding: the real reaction replaces `ErasedElsewhereSink.None` (DI lines stated for the orchestrator).
- No UI for the notice (task27).

## Tests (failing first; real controller, file-backed datasets, `FakeRetainedDatasetRepository` where the interface is faked)

- Repository: `clear(ErasedElsewhere)` sets the sign-out flag and the notice atomically (a simulated DataStore failure leaves
  both and the record unchanged); on a marked record it fails and changes nothing; `LocalErase` and `ErasureCompleted` leave the
  notice alone; acknowledge clears exactly the notice; a second `clear` overwrites the name; an unreadable value is a failure.
- Reaction, happy path: account A open and dirty, B's record and files and the guest present; request → A's dataset,
  `convergedFrom`, proven orphan and protected copies gone, **B's parsed record and every B file byte-identical, the guest file
  byte-identical** (including with A's claim `Moved`, `Diverged` and `Unknown`: the claim is gone with the record,
  `GuestEraser.hasPendingErase()` is false afterward and a later `eraseIfBackedUp()` deletes nothing), link `Undecided`, flag
  cleared, the notice present with the device name.
- Unsent edits are lost: a dirty dataset is erased without a publish attempt.
- **Background**: a request while the app is in the background does nothing until the next foreground; no close starts.
- **Kill at each step** (`KillPlan` + restart): before the clear → the dataset and record are intact and the next listing re-asks;
  after the clear before the sign-out → startup recovery signs out (link `Undecided`, selection `OpenGuest(false)`, no
  association offer) and the notice is still there; after the sign-out before the flag clears → recovery clears the flag; the
  notice survives every kill and is cleared only by `acknowledgeErasedElsewhere`.
- Guards: a marked record (own erasure pending) is not reacted to; the link is another account (B linked) → no effect and A's
  record untouched; the record already gone → no effect; two requests → one erase.
- Another account's record on the phone reacts later: A not linked, B linked → nothing; sign in as A → its first cycle asks → it
  reacts.
- `TransitionKind.entries` all resolve working and failure strings in four locales.
- Telemetry/log privacy: the failure report and `toString` of the notice and the sink evidence carry no name.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
