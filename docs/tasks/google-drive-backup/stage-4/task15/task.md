# Stage 4 / Task 15 — Erasure flow view model (no UI)

> **Superseded or reworked:** Replaced by [task26](../task26/task.md): two dialogs, the offline info row and no explain, completion or pending state. See [erasure-redesign.md](../erasure-redesign.md#51-entry).

Blocks: task16. Blocked by: task3, task9, task11.

## Goal

The states and transitions of the Google erasure and of a pending erasure exist as a tested app-level view model
with no screen attached, so the UI task only draws them.

## Context

- `GoogleAccountErasure` (task11: `preflight`, `erase`, `ErasureOutcome`), `OwnerReauthentication` (task9), the
  per-subject store (task2: which accounts have a marked record) and `TransitionState`/selection (task8), the
  app-level view model pattern of `BackupsMissingViewModel` (a gateway interface narrow enough to fake),
  `NetworkMonitor`.
- `OwnerReauthentication` may return `GoogleAccessError.CleanupPending` (the access-check file could not be removed
  yet): the flow maps it to a retryable "Inténtalo de nuevo", never to "wrong account".
- There is **no destructive local exit** in the product (user decision): no discard, no local removal flow, no
  replacement. A pending erasure is finished, never abandoned.

## Behavior

- `feature/erasure/viewmodel` (new files only; DI lines for the orchestrator): `ErasureViewModel` (app-level, one per
  `App`), a state machine, each action firing at most once per tap: `Idle` → `Explain(preflight)` →
  `ConfirmFinal` → `Authenticating` → `Running` → `Done(outcome)`.
  - `Explain` is built from `preflight()`: it carries `RetainedFacts` (`guestCopy`, `hasProtectedCopy`, for this
    account only) so the UI can name them (`guestCopy` includes `Unknown`: neutral wording), and `canContinue = false` with a reason (`Offline`,
    `NotSignedInAsOwner`, `NoRetained`). Offline is re-read from the network monitor while the sheet is open.
  - `Authenticating` calls `OwnerReauthentication.confirm(owner)`: `Cancelled` → back to `Explain` unchanged;
    `IdentityMismatch` → `Explain` with `WrongAccount` and **nothing changed**; `CleanupPending` and `Network` →
    retryable error; other errors → the existing Google access error mapping.
  - `Running` is `GoogleAccountErasure.erase()`; the host's blocking `Working` screen shows the progress; the outcome
    maps: `Erased` → `Done(Erased)` and a one-time message "Tus datos de Google se borraron de este teléfono y de tu
    Drive. Tus otros teléfonos con esta cuenta siguen teniendo sus datos; allí verán “Tus respaldos ya no están en
    Drive” y elegirán qué hacer." (one erase does not wipe every phone; the `Explain` state carries the same fact so
    the confirmation says it before, task16) plus the permission note (Tallybook keeps its Drive permission; where to
    remove it and that removing it asks for permission again on the other devices); `Refused` → the matching
    message (including `LocalStorage`: "No pudimos empezar el borrado. No se borró nada y tus respaldos siguen
    funcionando.", which is not a pending state); `Incomplete` → `Idle` with the pending state below.
  - **Pending**: `pending: StateFlow<List<PendingErase>>` lists every account whose record carries the marker
    (normally zero or one; an account can be pending while another is linked and working). Each entry has
    `ownerSignedIn: Boolean` (the stored link is that account's) and `isActiveSelection` (it is the dataset that
    would open now, i.e. selection is `ErasePending`). The pending sheet is shown once per foreground
    (`AppForeground`) **for every pending entry**, including an account that is pending while another account is
    linked and working (its text differs, below); "Ahora no" holds until the next foreground. `retry()` = (owner signed in) reauthentication then `erase()`; if the owner is not
    signed in, `retry()` is replaced by `signInAsOwner()` (an effect that opens the sign-in flow). For a pending
    account that is **not** the linked one, the sheet only says one account's erasure is unfinished and to sign in
    with that account to finish it; it never blocks the linked account's dataset.
- All Drive-touching work is user-started and runs through `DatasetTransitions` (never from a background path). No
  class here holds a token, an email in a log, or a Drive file ID.

## Tests (commonTest/androidHostTest with fakes for the gateways)

- Every state transition and message above; wrong account and cancel leave `erase` uncalled; `CleanupPending` is
  retryable; offline disables continue and re-enables when the monitor flips; the confirmation carries `guestCopy`
  and `hasProtectedCopy` from the fake preflight; each `ErasureOutcome` → message; double taps fire once.
- Pending: shown once per foreground for **each** pending entry, including account A pending while B is linked
  (test: B linked, A marked → the A sheet shows once per foreground and never touches B's dataset), and held by
  "Ahora no"; `retry()` reauthenticates then resumes; with the owner
  not signed in only `signInAsOwner()` is available; a pending account that is not the linked one shows the
  sign-in message and does not touch the active dataset; two accounts' states do not mix.
- Typed mappings: every outcome and refusal has a string key (resolved in task16's tests).

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. No
device-visible change until task16.
