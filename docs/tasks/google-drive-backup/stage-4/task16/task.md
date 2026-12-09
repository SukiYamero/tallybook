# Stage 4 / Task 16 — Erasure and local-removal flow view models (no UI)

Blocks: task17. Blocked by: task3, task4, task9, task11.

## Goal

The states and transitions of the Google erasure, of the pending erasure and of the destructive local removal
exist as tested app-level view models with no screen attached, so the UI task only draws them.

## Context

- `GoogleAccountErasure` (task11: `preflight`, `erase`, `ErasureOutcome`), `OwnerReauthentication` (task9),
  `RetainedProtectionReader` (task4), `GoogleDataErasure.erase()/discard()` (task3), the pending selection
  (`TransitionState.Idle(ErasePending)`, task7), `NetworkMonitor`, the app-level view model pattern of
  `BackupsMissingViewModel` (a gateway interface narrow enough to fake).
- `OwnerReauthentication` may return `GoogleAccessError.CleanupPending` (the access-check file could not be
  removed yet): the flow maps it to a retryable "Inténtalo de nuevo", never to "wrong account".

## Behavior

- `feature/erasure/viewmodel` (new files only; DI lines for the orchestrator):
  - `ErasureViewModel` (app-level, one per `App`), a state machine, each action firing at most once per tap:
    `Idle` → `Explain(preflight)` → `ConfirmFinal` → `Authenticating` → `Running` → `Done(outcome)`.
    - `Explain` is built from `preflight()`: it carries `guestCopy: GuestCopyState` and `hasProtectedCopy` so the
      UI can name them, and `canContinue = false` with a reason (`Offline`, `NotSignedInAsOwner`, `NoRetained`).
      Offline is re-read from the network monitor while the sheet is open.
    - `Authenticating` calls `OwnerReauthentication.confirm(owner)`: `Cancelled` → back to `Explain` unchanged;
      `IdentityMismatch` → `Explain` with `WrongAccount` and **nothing changed**; `CleanupPending` and `Network`
      → retryable error; other errors → the existing Google access error mapping.
    - `Running` is `GoogleAccountErasure.erase()`; the host's blocking `Working` screen shows the progress; the
      outcome maps: `Erased` → `Done(Erased)` and a one-time message "Tus datos de Google se borraron de este teléfono y de tu Drive. Tus otros teléfonos con
      esta cuenta siguen teniendo sus datos; allí verán “Tus respaldos ya no están en Drive” y elegirán qué hacer."
      (one erase does not wipe every phone; the `Explain` state carries the same fact so the confirmation says it
      before, task17) plus the
      permission note (Tallybook keeps its Drive permission; where to remove it and that removing it asks for
      permission again on the other devices); `Refused` → the matching message; `Incomplete` → `Idle` with the
      pending state below.
    - **Pending**: `pending: StateFlow<PendingErase?>` is non-null while the selection is `ErasePending`
      (`ownerSignedIn: Boolean` = stored link is the owner's). The pending sheet is shown once per foreground
      (`AppForeground`) and "Ahora no" holds until the next one. `retry()` = (owner signed in) reauthentication
      then `erase()`; if the owner is not signed in, `retry()` is replaced by `signInAsOwner()` (an effect that
      opens the sign-in flow) and the explicit exit is offered.
  - `LocalRemovalViewModel` (app-level): the **explicit destructive exit** and the signed-out local removal, one
    state machine `Idle` → `Confirm(variant)` → `ConfirmFinal` → `Running` → `Done`, where `variant` comes
    from `RetainedProtectionReader`: `Protected(lastBackupAt)` ("se respaldaron el {fecha} y podrás recuperarlos
    iniciando sesión con la misma cuenta"), `Unprotected`/`Unreadable` ("hay cambios que no están respaldados y
    se pierden") and `Pending` (the unfinished-erase case). Every `Confirm` carries `RetainedFacts` read through `RetainedFactsReader`
    (task7), the same facts the erasure preflight uses (`hasProtectedCopy`, `guestCopy`), so the confirmation of
    `discard()` and of the signed-out/hidden removal lists a diverged guest copy and protected copies explicitly;
    a facts read that fails is shown as "unknown" ("puede que se borren otras copias guardadas en este teléfono"),
    never as nothing. The action calls `GoogleDataErasure.discard()` (the
    only path allowed to clear a marked record, task7) for the explicit exit and for any variant when the marker
    holds, and `GoogleDataErasure.erase()` (D3 local erase, task3) otherwise. Entry points (UI in task17): the
    pending sheet, the signed-out card, and the guest Profile when a hidden retained dataset exists; the
    replacement screens (task15) call `discard()` through their own confirmation.
  - `hiddenRetained: StateFlow<Boolean>`: true when the open dataset is the guest, a retained record exists,
    no marker holds and the setting is off (the case "hidden signed-out data on the phone"), with its protection
    variant read on demand (never polled).
- All Drive-touching work is user-started and runs through `DatasetTransitions` (never from a background path).
  No class here holds a token, an email in a log, or a Drive file ID.

## Tests (commonTest/androidHostTest with fakes for the gateways)

- Every state transition and message above; wrong account and cancel leave `erase` uncalled; `CleanupPending`
  is retryable; offline disables continue and re-enables when the monitor flips; the confirmation carries
  `guestCopy` and `hasProtectedCopy` from the fake preflight; each `ErasureOutcome` → message; double taps fire
  once.
- Pending: shown once per foreground and held by "Ahora no"; `retry()` reauthenticates then resumes; with the
  owner not signed in only `signInAsOwner()` and the explicit exit are available.
- `LocalRemovalViewModel`: variant per protection result; facts from the reader shown in every variant; marker → `discard()`; no marker and signed-out →
  D3 erase; the second confirmation is always required; `hiddenRetained` truth table (guest open, record,
  marker, setting).
- Typed mappings: every outcome, refusal and variant has a string key (resolved in task17's tests).

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. No
device-visible change until task17.
