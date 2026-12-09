# Stage 4 / Task 14 — Guest erase UI in Profile

Blocks: task16 (shared Profile files). Blocked by: task4, task5, task13.

## Goal

In guest use the person can erase their data from this phone, offline, after one clear confirmation, on
Android and on iOS. A successful erase leaves the app on the welcome screen, like a first launch.

## Context

- `GuestErasure` (task5), iOS path (task4), Profile (`ProfileViewModel`, `ProfileScreen`), the shared
  `TallybookConfirmationDialog` and `TallybookBusyButton`, the app-level hosts of `App.kt`.
- User decisions (2026-12-10): the copy below; the confirmation mentions nothing else (no other accounts, no
  shared files or system copies: `docs/business-logic.md` states those); no "Borrando…" text anywhere; the
  dialog is the whole experience; success behaves like a first launch.

## Behavior

- Profile's data section shows the entry "Borrar datos de invitado" whenever the open dataset is the guest (guest
  card, guest with a Google link, guest with a hidden retained dataset); not for a Google session (task16 owns that
  entry). The entry only asks the app-level `GuestEraseViewModel` (handed down as `LocalGuestEraseEntry`, like the
  association offer) to open the dialog: a dialog hosted by Profile would disappear with the guest session that
  the erase closes.
- Dialog (`GuestEraseDialogHost` in `App.kt`, over `TallybookConfirmationDialog`): title "Borrar datos de
  invitado"; body "Se borrará todo lo que registraste como invitado. No se puede deshacer."; "Borrar"
  (destructive) / "Cancelar". es and es-AR are identical; en and pt-BR say the same.
- Confirm calls `GuestErasure.erase()` once per tap. While it runs: the "Borrar" button is a
  `TallybookBusyButton` (the progress indicator leads the label, the size does not change, announced with the
  `loading` string), both buttons are disabled, Back and a scrim tap are ignored. `DatasetTransitionHost` draws
  nothing for `EraseGuest`.
- Success: the dialog closes; the link is `Undecided`, so the app is on the welcome screen. Failure: the dialog
  stays open, both buttons are enabled again, and one snackbar says "No pudimos borrar los datos de invitado.
  Inténtalo de nuevo." (`erasure_guest_failed`; es-AR "Intentá de nuevo."), drawn inside the dialog window so it
  shows above the scrim. Tapping "Borrar" again retries.
- Works with no connectivity and no Google link.

## Tests

- `GuestEraseViewModelTest`: one erase per tap, extra taps ignored, not dismissible or reopenable while running,
  Cancel does nothing, success closes, failure keeps it open and reports once, a retry runs again.
- `GuestEraseDialogTest` (UI; runs with the Compose UI tests on a device or simulator, compile-checked on the
  host): busy shows the indicator and both buttons are disabled, a failure shows its message with both buttons
  enabled, a closed dialog shows nothing.
- `TallybookBusyButtonTest`: label plus indicator, not clickable, same size as idle.
- Host graph (`ProfileGuestEraseGraphHostTest`): with a real `GuestErasure` over a file-backed guest, a confirm
  erases, the reopened guest is empty, the link is `Undecided`, another account's file and record stay; a Google
  session is never offered the entry.
- Resource test: `TransitionCopyHostTest` (the guest kind has no host copy); previews of the dialog.

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`;
Xiaomi: the Exit sequence "Guest erase" in airplane mode. iPhone: **deferred by the user's decision
(2026-12-09)** to the backlog item "iOS physical end-to-end".
