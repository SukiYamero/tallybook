# Stage 4 / Task 27 — The notice on the welcome screen and the reaction's snackbar

Blocks: task29, task30. Blocked by: task23, task26 (it adds `TallybookNoticeDialog`). Redesign: [erasure-redesign.md](../erasure-redesign.md) section 4.

## Goal

After another device erased the account's data and this device reacted (task23), the person sees ONE dialog on the welcome screen that says so and names the other device, and it stays until they tap "Entendido", across a kill and a restart. If the reaction itself fails, a snackbar offers a retry.

## Context

- `ErasedElsewhereNotice` and `RetainedDatasetRepository.erasedElsewhereNotice` / `acknowledgeErasedElsewhere()`, `ErasedElsewhereReaction.failures` / `retry()` (task23), `AppStartupUiState.Onboarding` (the welcome screen, `OnboardingRoute`), `App.kt` (the app-level hosts: `GuestEraseDialogHost`, `ErasureSheetHost`), `TallybookNoticeDialog` (task26), `TallybookScreenSnackbar`.
- The reaction ends signed out (link `Undecided`), so the welcome screen is the startup state in which the notice shows. It must not appear over a dataset: if the notice exists while the state is `Ready` it waits for the next welcome screen. The notice does not name the account (decided).

## Behavior

- `ErasedElsewhereNoticeViewModel` (app level, `feature/erasure/viewmodel`): `uiState: StateFlow<NoticeUiState?>` from `erasedElsewhereNotice` (a failed read shows nothing and retries on the next collection) and `onUnderstood()` → `acknowledgeErasedElsewhere()`; a failed acknowledge keeps the dialog up with no message (the person taps again), so no copy beyond the approved text exists. Each tap fires once.
- `ErasedElsewhereNoticeHost` in `feature/erasure/ui`, rendered by `App.kt` next to the other hosts (the orchestrator applies the line), visible only while `AppStartupUiState.Onboarding`. Back and a scrim tap do not dismiss it.
- **The reaction's failure snackbar** (same host file): collects `ErasedElsewhereReaction.failures` and shows `erased_elsewhere_failed` with the existing retry action calling `retry()`; shown over whatever screen is up (the reaction runs with Home visible); a second failure replaces the first; no blocking screen.
- **Copy** (new file `erased_elsewhere_strings.xml` in `values`, `values-en`, `values-es-rAR`, `values-pt-rBR`; the es notice text is approved and final; the failure snackbar text is **PROPOSED** and lives in task23's `erasure_strings.xml`):

  | Key | es | en | pt-BR |
  | --- | --- | --- | --- |
  | `erased_elsewhere_title` | Tus datos fueron borrados | Your data was erased | Seus dados foram apagados |
  | `erased_elsewhere_body` | Se borraron desde tu otro dispositivo ({device}). | It was erased from your other device ({device}). | Foi apagado do seu outro dispositivo ({device}). |
  | `erased_elsewhere_body_unnamed` | Se borraron desde otro de tus dispositivos. | It was erased from another of your devices. | Foi apagado de outro dos seus dispositivos. |
  | `erased_elsewhere_ok` | Entendido | Got it | Entendi |

  es-AR equals es (no verb conjugated in the second person). `{device}` is `%1$s`; a `null` device (empty stored value) uses the unnamed body. The dialog pane title is the title (TalkBack). The name is shown verbatim as stored (already sanitized to 40 characters) and never logged or put in a report.

## Tests

- View model with a fake repository: notice present → dialog state with the name; `null` name → the unnamed body; no notice → nothing; `onUnderstood` once calls `acknowledge` once and the state becomes empty; two quick taps → one call; a failing acknowledge keeps the dialog.
- **Persistence across a kill**: a real repository (file-backed DataStore): write the notice through `clear(ErasedElsewhere)` (task23), recreate the host and the view model (a restart) → the dialog is there again; acknowledge, restart → gone; a second reaction before acknowledging overwrites the name and shows one dialog.
- UI (Compose host tests): the dialog shows on `Onboarding` only, never over `Ready`; Back and a scrim tap do not dismiss it; "Entendido" is the only dismissal; title, body with the name and the unnamed body in four locales; the keys resolve in every locale; the snackbar shows on a `failures` emission with a retry that calls `retry()` once.
- End to end with the real reaction (task23): a reacting device lands on the welcome screen and the dialog shows; after "Entendido" the dialog never returns on a restart.
- Previews: both bodies, light/dark, large font.

## Approved addition (user decision after the spec)

**The account-keyed "erase completed" notice** (from the silent completion in task25):
- It is shown only when the person next signs in with that same account, from the welcome screen or Profile.
- It is the modal "Tus datos fueron borrados" / "Terminamos de borrar tus datos de este teléfono y de tu Drive." / "Entendido" (approved copy), built with `TallybookNoticeDialog`.
- Then the sign-in continues normally: a fresh dataset, and the guest offer as usual.
- It is persisted until "Entendido". Signing in with another account never shows it and never consumes it.

**Tests.**
- The notice appears on a sign-in with A, and never with B.
- It survives a kill before "Entendido".
- The sign-in continues to the normal association after "Entendido".

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. Device: exit steps 6 and 7.
