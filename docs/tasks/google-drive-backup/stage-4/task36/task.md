# Stage 4 / Task 36 — Check the connection at the final Erase tap

Found on the device run (Xiaomi, 2026-12-10); approved by the user. Builds on: task26 (`ErasureViewModel`, the
two dialogs), task25 (`ErasePreflight`).

## Goal

When the connection is gone by the time the person taps "Borrar" in dialog 2, the app says so straight away with
the approved offline sentence. It does not open Google's account chooser, which cannot work offline, and nothing
changes.

## Context

- `ErasureViewModel.start()` checks `available` (from `NetworkMonitor` via `gateway.online`) only at the Profile row
  tap. `continueToFinal()` and `confirm()` do not check it.
- On the device, airplane mode was turned on with dialog 1 open. "Continuar", then "Borrar", opened Google's account
  chooser. Picking the account failed at sign-in with `GoogleAccessError.Network`, which shows the generic access
  error ("No pudimos conectar con Google…"). Nothing was deleted, but the person was sent through a sign-in that
  could not succeed.
- `ErasureMessage.Offline` maps to `erasure_offline` ("Requiere conexión a internet para borrar tus datos.").

## Behavior

- `confirm()`: when `available.value` is false, it does not call `gateway.reauthenticate`, launches no work, and
  emits `ErasureEffect.Refused(ErasureMessage.Offline)`. The step stays `ConfirmFinal(owner)` (re-derived with
  `forAccount(owner.value)`, as the sign-in failure path does), so the person can tap again once online.
- Nothing else changes: no preflight write, no plan, no link change, no Drive call.
- Online, `confirm()` behaves exactly as today.
- `continueToFinal()` is unchanged. Only the destructive tap is gated.
- No new strings.

As built: the snackbar renders inside the dialog window (`ErasureDialogHost`'s `overlay = snackbar`), so it shows
over dialog 2 and the step does not need to go to `Idle` for it to be visible. Each offline tap emits one refusal.

## Tests (failing first)

- ViewModel, using the existing fakes: online → `start()` → `continueToFinal()` → the network goes offline →
  `confirm()`.
  - `reauthenticate` is never called.
  - The effect is `Refused(Offline)`.
  - The step is `Idle`.
  - The gateway records no erase and no preflight side effect.
  - Confirm this test fails on the current code, which calls `reauthenticate`.
- Online `confirm()` still calls `reauthenticate` and erases as before. Pin it.
- Compose host test, if the existing dialog tests make it cheap: after the offline tap, the snackbar shows the
  `erasure_offline` text and no dialog is showing.
