# Stage 4 / Task 26 — Erasure UI: info-icon row, two dialogs, no sheets

Blocks: task27, task28, task33. Blocked by: task25. Replaces task15 and task16. Redesign: [erasure-redesign.md](../erasure-redesign.md) sections 5.1 to 5.3.

## Goal

The person erases the linked account's data with exactly two plain dialogs and the account chooser, only while online; offline the row says why; an interrupted erase shows its working text while the app resumes it by itself online, and waits silently offline. The explain sheet, the separate final dialog, the completion sheet, the permissions link, the pending sheet and Profile's pending status are gone. All copy
comes from string resources in four locales.

## Context

- `feature/erasure/viewmodel` (`ErasureViewModel`, `ErasureUiState`, `ErasureActions`, `ErasureEntry`, `ErasureGateway`), `feature/erasure/ui` (`ErasureSheetHost`, `ErasureSheets`, `ErasureSurfaces`, `ErasureCopy`, `ErasurePreviews`), `feature/profile/ui/ProfileErasure.kt`, `TallybookConfirmationDialog` + `TallybookConfirmationDialogCopy`, `TallybookBusyButton`,
  `GuestEraseDialogHost` (the pattern), `DatasetTransitionHost` (`GuestErrorDialog`, the `ErasePending` branch), `NetworkMonitor`, `erasure_strings.xml` in `values`, `values-en`, `values-es-rAR`, `values-pt-rBR`.
- Task25: `ErasePreflight.Ready(owner)` (no facts, no offline), `PendingErasureResumer`, the working text. The dialogs outlive the session the erasure closes, so they stay app-level.

## Behavior

- **States** (`ErasureStep`): `Idle` → `ConfirmFirst(owner)` → `ConfirmFinal(owner)` → `Authenticating` → `Running` → `Done(message)` for refusals only. `Explain`, `ErasureBlock`, `erasesGuestCopy`, `facts`, `ErasureMessage.Erased`, the pending entries, `PendingSheet`, `notNow`, `retry`, `signInAsOwner`, `markedOwners`, `refreshExplain` and the offline re-read are deleted.
- **Profile row**: `ErasureEntry.available: StateFlow<Boolean>` from `NetworkMonitor.available`. Online: the "Borrar datos" destructive text button. **Offline: a non-interactive row**: a small info icon with `contentDescription = "Requiere conexión a internet"` and the same visible text; no `onClick`, no button role, not focusable as an action (TalkBack reads the text once). Profile's pending
  status row and its "Reintentar" are removed. `erasure_profile_action` = "Borrar datos".
- **Tap** (online only): `start()` runs the local preflight; `Ready` → dialog 1; `NoRetained`/`NotSignedInAsOwner`/`LocalStorage` → the existing message as a snackbar, no dialog.
- **Dialog 1**: title "¿Borrar tus datos de Drive y de este teléfono?", body "Vamos a eliminar tus movimientos, cuentas y categorías, y las copias de seguridad que guardamos.", "Continuar" (primary) / "Cancelar".
- **Dialog 2**: title "Esta acción no se puede deshacer. ¿Estás seguro?" with **no body**, "Borrar" (`TallybookBusyButton`, `destructiveColors`) / "Cancelar". `TallybookConfirmationDialogCopy.message` becomes nullable (default `null`); a null or blank message renders no text node and no spacing (the guest erase and every other caller unchanged). The button is busy through `Authenticating` and `Running`; Back and a scrim tap are ignored while busy.
- **Authentication** as before: cancelled → dialog 2 (not busy); wrong account → snackbar "Esa no es la cuenta de estos datos. Elige la misma cuenta." and nothing changed; `CleanupPending`/`Network` → the retryable snackbar; other errors → the existing Google access error copy. `confirm()` re-runs the local preflight after authentication and erases only if the owner is unchanged. A connection that dropped between the dialogs
  surfaces as `Refused(Offline)` from the first Drive call with the existing `erasure_offline` snackbar and nothing changed. `Refused(TooManyDatasets)` shows `erasure_message_could_not_start`.
- **Running** hands over to the host's blocking progress. `Erased` shows nothing: the sign-out lands on the welcome screen. `Refused` → the matching snackbar. `Incomplete` shows nothing here: the resume is automatic (task25) and the host draws it.
- **The resume message and the waiting strip** (superseded by the "No waiting strip" addition below: offline draws nothing; only the working text of the running transition survives) (`DatasetTransitionHost`, which this task edits in this wave): while the `EraseGoogleAccount` transition runs (also the auto-resume after a kill), the blocking progress shows `erasure_google_working` ("Estamos borrando tus datos de este teléfono y de tu Drive."). When the selection is `ErasePending` and the app is **offline**, no blocking screen is shown: the guest is usable behind a non-interactive status strip with
  the same text and, under it, the info icon and "Requiere conexión a internet" (accessibility text on the icon). When the network returns the resumer runs the transition and the strip gives way to the progress; a non-network failure shows the host's existing failure screen with its Retry (task25). There is **no "Continuar como invitado"** on this state (redesign 5.3).
- **Deleted**: `ExplainSheet(Content)`, `CompletionSheetContent`, `GOOGLE_PERMISSIONS_URL`, `onOpenPermissions`, `LocalUriHandler` use, `SnackbarLayer.ExplainSheet`/`CompletionSheet`/`PendingSheet`, `factLines`, `guestCopyLines`, the pending sheet content and its strings (`erasure_pending_*`), and `erasure_explain_deletes`, `_deletes_no_email`, `_other_phones`, `_untouched`, `_protected`,
  `_guest_copy*`, `_shared_files`, `erasure_final_message`, `erasure_final_guest_data`, `erasure_done_*`, `erasure_explain_title`, `erasure_explain_continue` (renamed). Kept: `erasure_offline`, `erasure_not_signed_in`, `erasure_no_retained`, `erasure_problem_*`, `erasure_message_could_not_start`, the host copy.
- **Component work for task27** (this task owns `TallybookConfirmationDialog.kt` in this wave): the dialog panel is extracted into a private shared composable in the file and `TallybookNoticeDialog(visible, title, message, buttonLabel, onConfirm)` is added: one primary button; Back and a scrim tap do nothing.
- **Strings** (`erasure_strings.xml`, four locales; es is approved final, the others translate the same meaning and follow [wording](../../../../wording.md); es-AR has no verb that changes under voseo here, so it equals es):

  | Key | es | en | pt-BR |
  | --- | --- | --- | --- |
  | `erasure_profile_action` | Borrar datos | Erase data | Apagar dados |
  | `erasure_requires_connection` | Para borrar tus datos se requiere conexión a internet | An internet connection is required to erase your data | Para apagar seus dados é preciso conexão com a internet |
  | `erasure_confirm_title` | ¿Borrar tus datos de Drive y de este teléfono? | Erase your data from Drive and this phone? | Apagar seus dados do Drive e deste telefone? |
  | `erasure_confirm_body` | Vamos a eliminar tus movimientos, cuentas y categorías, y las copias de seguridad que guardamos. | We’ll delete your movements, accounts and categories, and the backups we keep. | Vamos excluir seus movimentos, contas e categorias, e os backups que guardamos. |
  | `erasure_confirm_continue` | Continuar | Continue | Continuar |
  | `erasure_final_title` | Esta acción no se puede deshacer. ¿Estás seguro? | This can’t be undone. Are you sure? | Esta ação não pode ser desfeita. Você tem certeza? |
  | `erasure_final_confirm` | Borrar | Erase | Apagar |
  | `erasure_google_working` | Estamos borrando tus datos de este teléfono y de tu Drive. | We’re erasing your data from this phone and your Drive. | Estamos apagando seus dados deste telefone e do seu Drive. |

  `cancel` is the existing common string. There is no failure screen: the `erasure_google_failed_title`/`_body` keys are removed (see the redesign's copy status).

## Tests

- Typed mappings: every `ErasureStep` and refusal has a string in four locales; the keys resolve in every locale; the deleted keys are gone from all four files (a test fails on any `erasure_explain_*`/`erasure_done_*`/`erasure_pending_*` leftover).
- View model with a fake gateway: online → button; `available` flips to false → the row is the info row and `start()` does nothing; blocked preflight shows the message and opens no dialog; Ready → dialog 1 → dialog 2 → `confirm` → authentication → `erase()` once; cancel at each step calls nothing; wrong account and cancelled authentication call `erase` zero times; double taps fire once;
  `Erased` leaves the state `Idle` with no message; `Refused(Offline)` and `Refused(TooManyDatasets)` map to their strings.
- UI (Compose host tests): offline the row has **no click action, no button role** and exposes "Requiere conexión a internet" as text and as the icon's description; online it is a button; dialog 2 shows its title and **no body node**; the busy button disables both actions and Back; dialog 1 shows no email, no offline, guest, protected-copies, shared-files, system-copies or permissions text; the completion
  sheet, the permissions link and the pending sheet do not exist in any state.
- Host (the strip part is superseded; no strip is drawn): with the selection `ErasePending` and the monitor offline, `DatasetTransitionHost` draws the strip (text + info line) over a working guest and **no blocking screen**; online and running it draws the blocking progress with the text; a failure draws the existing failure screen.
- Host graph: real `GoogleAccountErasure` with `FakeDrive`: the full flow from a linked session ends on the welcome screen (`AppStartupUiState.Onboarding`), Drive holds only the marker; a delete failure then the network → the automatic resume completes with no user action.
- Previews: both dialogs, the info row and the strip, light/dark, large font.

## Approved addition (user decisions after the spec; supersede the redesign where they differ)

- **Errors.** The Google erase has no failure screen.
  - First run: a snackbar above dialog 2 (the `TallybookConfirmationDialog` `overlay`), with "Borrar" enabled again.
  - Online auto-resume: a snackbar with "Reintentar".
  - One shared string (approved): "No pudimos terminar de borrar tus datos. Inténtalo de nuevo."
- **No waiting strip.** The offline-wait completion is silent (see task25). This task draws nothing for it.
- Profile's "Actualizando tus datos." status (task22) is approved.

## Approved addition (removals)

Remove the superseded Google-erase UI completely: the explain sheet, the completion sheet and the pending sheet, their
previews and tests, and every one of their strings in all four locales. That covers the `erasure_explain_*` keys, the
`erasure_done_*` completion keys and the `erasure_pending_*` keys. Also remove the facts strings task32 left unused:
`erasure_explain_protected`, `erasure_explain_guest_copy*` and `erasure_final_guest_data`. Nothing that only served
these may survive.

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. Device (Xiaomi, Google consent by hand; the user toggles airplane mode): exit steps 2, 3 and 4.
