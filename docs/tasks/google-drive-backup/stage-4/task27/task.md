# Stage 4 / Task 27 — The notice on the welcome screen: "Tus datos fueron borrados"

Blocks: task29, task30. Blocked by: task23, task26 (it adds `TallybookNoticeDialog`). Redesign: [erasure-redesign.md](../erasure-redesign.md#4-the-reaction-on-another-device-erasedelsewhere).

## Goal

After another device erased the account's data and this device reacted (task23), the person sees ONE dialog on the welcome screen
that says so and names the other device, and it stays until they tap "Entendido", across a kill and a restart.

## Context

- `ErasedElsewhereNotice` and `RetainedDatasetRepository.erasedElsewhereNotice` / `acknowledgeErasedElsewhere()` (task23),
  `AppStartupUiState.Onboarding` (the welcome screen, `OnboardingRoute`), `App.kt` (the app-level hosts: `GuestEraseDialogHost`,
  `ErasureSheetHost`), `TallybookConfirmationDialog` (two buttons, no single-action variant), `TallybookBusyButton`.
- The reaction ends signed out (link `Undecided`), so the welcome screen is the startup state in which the notice shows. It must not
  appear over a dataset: if the notice exists while the state is `Ready` (it cannot be reached through the flow, but a restart ordering
  may), it waits for the next welcome screen.

## Behavior

- Uses `TallybookNoticeDialog` (task26 adds it with the dialog component work, so `TallybookConfirmationDialog.kt` has one owner per
  wave): a one-button dialog from the same panel (title, body, one primary button; Back and a scrim tap do **not** dismiss it, only the
  button does).
- `ErasedElsewhereNoticeViewModel` (app level, `feature/erasure/viewmodel`): `uiState: StateFlow<NoticeUiState?>` from
  `erasedElsewhereNotice` (a failed read shows nothing and retries on the next collection) and `onUnderstood()` →
  `acknowledgeErasedElsewhere()`; a failed acknowledge keeps the dialog up with no message (the person taps again), so no copy beyond
  the approved text exists. Each tap fires once.
- `ErasedElsewhereNoticeHost` in `feature/erasure/ui`, rendered by `App.kt` next to the other hosts (the orchestrator applies the line),
  visible only while `AppStartupUiState.Onboarding`.
- **Copy** (new file `erased_elsewhere_strings.xml` in `values`, `values-en`, `values-es-rAR`, `values-pt-rBR`; the es text is approved
  and final):

  | Key | es | en | pt-BR |
  | --- | --- | --- | --- |
  | `erased_elsewhere_title` | Tus datos fueron borrados | Your data was erased | Seus dados foram apagados |
  | `erased_elsewhere_body` | Se borraron desde tu otro dispositivo ({device}). | It was erased from your other device ({device}). | Foi apagado do seu outro dispositivo ({device}). |
  | `erased_elsewhere_body_unnamed` | Se borraron desde otro de tus dispositivos. | It was erased from another of your devices. | Foi apagado de outro dos seus dispositivos. |
  | `erased_elsewhere_ok` | Entendido | Got it | Entendi |

  es-AR equals es (no verb conjugated in the second person). `{device}` is the format argument `%1$s`; a `null` device (empty stored
  value) uses `erased_elsewhere_body_unnamed`. The dialog pane title is the title (TalkBack).
- The device name is shown verbatim as stored (already sanitized to 40 characters); it is never logged or put in a snackbar or a report.

## Tests

- View model with a fake repository: notice present → dialog state with the name; `null` name → the unnamed body; no notice → nothing;
  `onUnderstood` once calls `acknowledge` once and the state becomes empty; two quick taps → one call; a failing acknowledge keeps the
  dialog.
- **Persistence across a kill**: a real repository (file-backed DataStore): write the notice (through `clear(ErasedElsewhere)` of task23),
  recreate the host and the view model (a restart) → the dialog is there again; acknowledge, restart → gone; a second reaction before
  acknowledging overwrites the name and shows one dialog.
- UI (Compose host tests): the dialog shows on `Onboarding` only, never over `Ready`; Back and a scrim tap do not dismiss it; "Entendido" is
  the only dismissal; the title, body with the name, and the unnamed body in the four locales; the string keys resolve in every locale.
- End to end with the real reaction (task23): a reacting device lands on the welcome screen and the dialog shows; after "Entendido" the
  welcome screen is visible and the dialog never returns on a restart.
- Previews: both bodies, light/dark, large font.

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. Device: exit steps 3 and 4.
