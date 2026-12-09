# Stage 4 / Task 14 — Guest erase UI in Profile

Blocks: task17 (shared Profile files). Blocked by: task5, task6, task13.

## Goal

In guest use the person can erase their data from this phone, offline, after one clear confirmation, on
Android and on iOS.

## Context

- `GuestErasure` (task6), iOS path (task5: without it the erase would fail on iOS, which is why this task
  waits for it), Profile (`ProfileViewModel`, `ProfileUiState`, `ProfileScreen`, `AccountCard`),
  `TallybookConfirmationDialog` (used by the D3 sheet), the `EraseGuest` working/failed copy (task3).
- The confirmation must be truthful about what is not erased: files already shared from the CSV sheet, and
  Android's system backup copy until its next backup, are outside the app.

## Behavior

- Profile's data section shows the entry "Borrar los datos de este teléfono" whenever the open dataset is the
  guest (guest card, guest with a Google link, guest with a hidden retained dataset). It is not shown for a
  Google or signed-out Google session (task17 owns those entries).
- Tap opens a destructive confirmation (a dialog over Profile, no second question): title "¿Borrar los datos de
  este teléfono?"; body "Se borran tus movimientos, cuentas y categorías de este teléfono y no se puede
  deshacer. Los archivos que ya compartiste y las copias del sistema no se borran."; actions "Borrar"
  (destructive) / "Cancelar". Cancel changes nothing. If a hidden retained Google dataset exists, the body adds
  nothing about it (it is untouched and stays hidden or signed out as before).
- Confirm calls `GuestErasure.erase()` once (the confirmation state lives in the Profile view model; the
  work runs on the app scope, so closing the session that hosts it does not cancel it) and Profile shows the
  host's blocking `Working` screen; `Failed` shows the host's Retry. When it ends the guest is open and empty
  and Profile shows the empty state of the app.
- Works with no connectivity and no Google link; no Drive, client or network class is involved.
- Strings extend the Profile strings in `onboarding_strings.xml` (four locales, per wording).

## Tests

- ViewModel: entry visibility per account state; confirm fires `erase` once per tap, double tap ignored,
  Cancel/dismiss does nothing; failure leaves the dialog closed and the host shows Retry.
- Host graph: with a real `GuestErasure` over a file-backed guest, a Profile confirm erases and the reopened
  session is empty; a Google session never sees the entry.
- Previews of the dialog, light/dark, large font.

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`;
Xiaomi: the Exit sequence "Guest erase" in airplane mode; iPhone: the same, plus Download Container (task5);
if no iPhone is available the step stops and the user is asked.
