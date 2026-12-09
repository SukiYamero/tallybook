# Stage 3 / Task 20 — Join UI

Blocks: stage-3 exit. Blocked by: task5, task14.

## Goal

The person linking an account that already has Tallybook data is asked once, in plain words, whether
this phone joins it, sees progress, and ends with this phone's data merged into the account's. Replaces
the stage-2 "Backups found" sheet.

## Context

- Business logic: [Access, association and backup](../../../../business-logic.md#access-association-and-backup)
  (D2 wording for the move; "the device joins it and its guest data is moved into it by the same
  merge"). `feature/association/{viewmodel,ui}` (`AssociationViewModel`, `AssociationSheet`,
  `AssociationUiState`, previews), the transition host's progress and failure copy
  (`TransitionKind.AssociationJoin`, task12), `LocalAssociationOfferEntry` (Profile re-entry, "Ahora no"
  stays available).
- Inspection results from task12 and the join of task14: `Join(datasetId, email, guestCounts?, tooLarge)`, `UpdateRequired`,
  `Unreadable`, plus the stage-2 results.

## Behavior

- `AssociationSheet` replaces `BackupsFound` with:
  - `Join(email, counts)` — offer: title "¿Unir este teléfono a tu cuenta de Google?", body "{email} ya
    tiene datos de Tallybook. Los movimientos, cuentas y categorías de este teléfono se suman a esos
    datos y se respaldan en tu Drive. El modo invitado queda vacío.", actions "Unir a mi cuenta" /
    "Ahora no"; shows the counts of what moves like the move offer does;
  - `UpdateRequired` — "Actualiza Tallybook para unir tus datos" + the Play Store action of task5
    (`StoreLink`) and "Cerrar";
  - `Unreadable` — "No pudimos leer los datos de tu cuenta ahora. Tus datos siguen guardados en este
    teléfono." with "Reintentar" (re-inspects) and "Cerrar".
  `TooLarge` is reused when `tooLarge` is set (the join is not offered).
  Strings in `association_strings.xml` (es base, en, es-rAR, pt-BR per [wording](../../../../wording.md));
  the obsolete `association_backups_found_*` strings are removed from all four. Proposed copy is for
  the product owner's review at the stage checkpoint.
- `AssociationViewModel.associateSheet()`: `Join` with `guestCounts == null` (guest holds only seeds)
  runs `gateway.join(datasetId)` straight away, waiting for the foreground first, like
  `createFromSeeds`; with counts it shows `Join`; `onConfirm` on `Join` calls `gateway.join(datasetId)`,
  the offer is remembered as handled like the move's. `AssociationGateway` gains `join(datasetId)`;
  `canConfirm` includes `Join`. "Ahora no" changes nothing and the offer returns from Profile.
- Progress and failure: the transition host already shows `TransitionKind.AssociationJoin` working and
  failed states (task12's strings) with Retry; nothing new here beyond checking the copy in context.
- Profile's entry for the offer keeps its label ("Pasar mis datos a Google"/equivalent) — check it
  reads true for a join, and adjust the string in all four locales if it says "pasar" only about a
  new copy.
- Business logic: Access section — state the join prompt (wording above in prose), the seeds-only
  direct join and that "Ahora no" keeps the guest data untouched (edits in the Access section only).
- Previews for each sheet and its dark theme; accessibility labels as in the move sheet; no new
  composable state outside the view model.

Tests: view model (fake gateway): `Join` with counts shows the sheet and confirm calls `join` once
with the ID and clears it; `Join` without counts calls `join` after the foreground and never shows a
sheet; `UpdateRequired`/`Unreadable` sheets, Retry re-inspects; "Ahora no" then Profile re-entry shows
it again; a second tap while Working does nothing; the existing move and merge-guest flows still pass;
string parity across the four locales.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
**First two-device device step** (needs task17's debug readout) (Xiaomi has data in Google; the Android tablet has guest data):
link the same account on the tablet → the join sheet with the tablet's counts → "Unir a mi cuenta" →
progress → Profile shows "Respaldado"; after a foreground the Xiaomi shows the tablet's movimientos;
the tablet shows the Xiaomi's; the guest copy on the tablet disappears only after the debug inspector
shows the change file acknowledged; both devices' debug hash readouts (task17) match.
