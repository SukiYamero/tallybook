# Stage 4 / Task 26 — Erasure UI: Profile "Borrar datos", two dialogs, no completion sheet

Blocks: task29, task30. Blocked by: task25. Replaces task15 and task16 (their pending-sheet part is kept). Redesign: [erasure-redesign.md](../erasure-redesign.md#decisions-user-binding).

## Goal

The person erases the linked account's data with exactly two plain dialogs and the account chooser, lands on the welcome screen,
and always sees an unfinished erasure and how to finish it. The explain sheet, the separate final dialog, the completion sheet and
the "Abrir permisos de Google" link are gone. All copy comes from string resources in four locales.

## Context

- `feature/erasure/viewmodel` (`ErasureViewModel`, `ErasureUiState`: `Idle → Explain → ConfirmFinal → Authenticating → Running →
  Done`, `ErasureActions`, `ErasureEntry`, `ErasureGateway`), `feature/erasure/ui` (`ErasureSheetHost`, `ErasureSheets`,
  `ErasureSurfaces`, `ErasureCopy`, `ErasurePreviews`), `feature/profile/ui/ProfileErasure.kt`, `TallybookConfirmationDialog` and
  `TallybookConfirmationDialogCopy` (`core/ui/component`), `TallybookBusyButton`, `GuestEraseDialogHost` (the pattern to follow),
  `erasure_strings.xml` in `values`, `values-en`, `values-es-rAR`, `values-pt-rBR`.
- The dialogs outlive the session the erasure closes, so they stay app-level (the pattern the merged host already uses).
- Task25's `ErasePreflight.Ready(owner)` has no facts.

## Behavior

- **States** (`ErasureStep`): `Idle` → `ConfirmFirst(owner, email)` → `ConfirmFinal(owner)` → `Authenticating` → `Running` → `Done(message)`
  for refusals only. `Explain`, `ErasureBlock` as a sheet state, `erasesGuestCopy`, `facts` and `ErasureMessage.Erased` are deleted;
  a completed erasure ends on the welcome screen through the sign-out and shows nothing. `ErasureActions`: `start()`,
  `continueToFinal()`, `cancel()`, `confirm()`, `dismissResult()`, `retry()`, `signInAsOwner()`, `notNow()` (unchanged names where
  they still apply).
- **Profile**: the entry label is `erasure_profile_action` = "Borrar datos" (destructive text button, where "Borrar mis datos de
  Google" was); the pending status row and its "Reintentar" are unchanged.
- **Tap**: `start()` runs the preflight. Ready → dialog 1. A blocked preflight (offline, not signed in as the owner, no data here,
  local storage) shows the existing refusal message as a snackbar and opens no dialog (the proposal of the redesign's open point 2;
  the alternative is a one-line change in `start()`); the offline line of the old sheet and its re-read on connectivity are removed.
- **Dialog 1** (`TallybookConfirmationDialog`): title "¿Borrar tus datos de Drive y de este teléfono?", body "Vamos a eliminar tus
  movimientos, cuentas y categorías, y las copias de seguridad que guardamos.", "Continuar" (primary) / "Cancelar". No email, no
  other line.
- **Dialog 2**: title "Esta acción no se puede deshacer. ¿Estás seguro?" with **no body**, "Borrar" (`TallybookBusyButton`,
  `destructiveColors`) / "Cancelar". `TallybookConfirmationDialogCopy.message` becomes nullable (default `null`); a null or blank
  message renders no text node and no spacing (a one-line change in `TallybookConfirmationDialog`, with the guest erase and every
  other caller unchanged).
  The same file also gains the panel extraction and `TallybookNoticeDialog` (below). The button is busy through `Authenticating` and `Running`, and Back and a scrim tap are ignored while busy.
- **Component work for task27** (this task owns `TallybookConfirmationDialog.kt` in this wave): the dialog panel (surface, title, message,
  spacing) is extracted into a private composable shared in the file, and `TallybookNoticeDialog(visible, title, message, buttonLabel,
  onConfirm)` is added: one primary button, Back and a scrim tap do nothing. Tests: the existing dialog renders identically (screenshot-free
  semantics test), the notice dialog has exactly one actionable node and ignores Back.
- **Authentication**: the account chooser under dialog 2, as today: cancelled → back to dialog 1's successor, dialog 2 (not busy); a
  wrong account → snackbar "Esa no es la cuenta de estos datos. Elige la misma cuenta." and nothing changed; `CleanupPending` and
  `Network` → the retryable snackbar; other errors → the existing Google access error copy. `confirm()` re-runs the preflight right
  after authentication and erases only if the owner is unchanged (the merged check, without facts).
- **Running** hands over to the host's blocking progress (unchanged). `Erased` → nothing shown: the sign-out lands on the welcome
  screen. `Refused` → the snackbar of the matching message; `Incomplete` → the pending sheet.
- **Deleted**: `ExplainSheet`, `ExplainSheetContent`, `CompletionSheetContent`, `GOOGLE_PERMISSIONS_URL`, `onOpenPermissions`,
  `LocalUriHandler` use, `SnackbarLayer.ExplainSheet` and `CompletionSheet`, `factLines`, `guestCopyLines`, `blockCopy` as a sheet
  line, and the strings `erasure_explain_deletes`, `_deletes_no_email`, `_other_phones`, `_untouched`, `_protected`, `_guest_copy*`,
  `_shared_files`, `erasure_final_message`, `erasure_final_guest_data`, `erasure_done_*`, `erasure_explain_title`. Kept:
  `erasure_explain_offline`, `erasure_not_signed_in`, `erasure_no_retained`, `erasure_problem_*`, `erasure_message_could_not_start`,
  the host working/failed copy, and every `erasure_pending_*` string.
- **The pending sheet** (an erasure left unfinished on this device, or another account's) is unchanged in wording and behavior: once
  per foreground, for every pending entry, "Reintentar" (re-authentication then `erase()`, which now ends on the welcome screen) or
  "Iniciar sesión con la cuenta de estos datos", "Ahora no"; it never blocks another account. It loses only its shared
  `SnackbarLayer` neighbors. Its copy stays as merged (redesign, open point 4).
- **Strings** (`erasure_strings.xml`, four locales; es is the approved final text, the others translate the same meaning and follow
  [wording](../../../../wording.md); es-AR has no verb that changes under voseo here, so it equals es):

  | Key | es | en | pt-BR |
  | --- | --- | --- | --- |
  | `erasure_profile_action` | Borrar datos | Erase data | Apagar dados |
  | `erasure_confirm_title` | ¿Borrar tus datos de Drive y de este teléfono? | Erase your data from Drive and this phone? | Apagar seus dados do Drive e deste telefone? |
  | `erasure_confirm_body` | Vamos a eliminar tus movimientos, cuentas y categorías, y las copias de seguridad que guardamos. | We’ll delete your movements, accounts and categories, and the backups we keep. | Vamos excluir seus movimentos, contas e categorias, e os backups que guardamos. |
  | `erasure_confirm_continue` | Continuar | Continue | Continuar |
  | `erasure_final_title` | Esta acción no se puede deshacer. ¿Estás seguro? | This can’t be undone. Are you sure? | Esta ação não pode ser desfeita. Você tem certeza? |
  | `erasure_final_confirm` | Borrar | Erase | Apagar |

  `cancel` is the existing common string. TalkBack: both dialogs use the dialog pane title; the destructive button keeps its role and a
  live-region announcement for a refusal.
- No other erase or removal entry exists (the decision of task16 stands).

## Tests

- Typed mappings: every `ErasureStep` and refusal has a string in four locales; the keys above resolve in every locale; the deleted
  keys are gone from all four files (a test lists `Res.string` keys and fails on any `erasure_explain_*`/`erasure_done_*` leftover).
- View model with a fake gateway: `start()` blocked (offline, not signed in as owner, no data) shows the message and never opens dialog 1;
  Ready → dialog 1 → `continueToFinal` → dialog 2 → `confirm` → authentication → `erase()` called once; cancel at each step calls nothing;
  wrong account and cancelled authentication call `erase` zero times; double taps fire once; `Erased` leaves the state `Idle` with no
  message; `Incomplete` shows the pending sheet; `CleanupPending` is retryable.
- UI (Compose host tests): dialog 2 shows its title and **no body node**; the busy button disables both actions and Back; dialog 1 shows
  no email, no offline, guest, protected-copies, shared-files, system-copies or permissions text anywhere (assert the absence of each
  deleted string's text); the completion sheet and the permissions link do not exist in any state.
- Host graph: real `GoogleAccountErasure` with `FakeDrive`: the full flow ends on the welcome screen (`AppStartupUiState.Onboarding`),
  the guest data intact, Drive holding only markers; after an injected delete failure the pending sheet shows and "Reintentar" completes
  on the welcome screen; a pending erase of another account shows the sign-in message and never touches the linked account's dataset.
- Previews: both dialogs and the pending sheet, light/dark, large font.

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. Device (Xiaomi, Google consent by
hand): exit steps 2 and 6.
