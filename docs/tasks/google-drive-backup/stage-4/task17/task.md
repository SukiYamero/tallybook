# Stage 4 / Task 17 — Erasure and local-removal UI, Profile wiring, pending sheet

Blocks: task19. Blocked by: task14, task15, task16.

## Goal

The person can erase their Google data from the phone and from Drive, understands exactly what that does
before it happens, proves they own the account, always sees an unfinished erasure and how to finish or
knowingly abandon it, and can remove hidden or signed-out account data from this phone with an honest
warning.

## Context

- `ErasureViewModel` and `LocalRemovalViewModel` (task16), the sheet pattern of `BackupsMissingSheetHost`
  (an app-level view model and a sheet rendered by the shell host outside `key(sessionKey)`), the Profile
  card and entries (`AccountCard`, `AccountEntries`, `ProfileRoute`; edited after tasks 13 and 14),
  `App.kt` (edited after task15), `erasure_strings.xml` (created by task3).
- This is the in-app deletion pathway the Play-readiness increment will point to.
- Copy proposals below are es base; en, es-AR, pt-BR adapted per [wording](../../../wording.md).

## Behavior

- `feature/erasure/ui`: `ErasureSheetHost` rendered by the shell host (like the other app-level sheets),
  provided to Profile through `LocalErasureEntry`/`LocalRemovalEntry`. Profile rows:
  - linked Google card: "Borrar mis datos de Google" (destructive text button, below sign out);
  - signed-out card (task13): "Quitar de este teléfono";
  - guest card while `hiddenRetained` is true (the setting is off and account data is hidden on the phone):
    "Quitar los datos de la cuenta guardados en este teléfono";
  - guest with `ErasePending`: the status "El borrado de tus datos de Google no terminó." with "Reintentar".
- Full erase flow:
  1. Sheet "¿Borrar tus datos de Google?" with the preflight's facts: "Se borran tus datos de este teléfono y
     todos los respaldos de Tallybook en el Drive de {email}." / **the other-phones line, plain and always
     shown**: "Los otros teléfonos con esta cuenta conservan su propia copia de los datos. Allí cada uno verá
     “Tus respaldos ya no están en Drive” y elegirá qué hacer; borrar aquí no los borra." / "No se borra tu cuenta de Google ni otros
     archivos de tu Drive." / when `hasProtectedCopy`: "También se borran las copias de seguridad guardadas
     solo en este teléfono." / when `guestCopy != NotPending`: "También se borra la copia del modo invitado que
     quedaba de estos datos" (`Diverged`: "…, con los datos que agregaste después de pasarlos a tu cuenta.") /
     "Los archivos que ya compartiste y las copias del sistema no se borran." Offline: action disabled with
     "Necesitas conexión para borrar los respaldos de tu Drive." Actions "Continuar" / "Cancelar".
  2. Final dialog "Esto borra tus datos de Google y no se puede deshacer." / "Borrar" / "Cancelar".
  3. Account chooser and Drive consent (`Authenticating`). Cancelled → back to step 1; wrong account → "Esa no es
     la cuenta de estos datos. Elige la misma cuenta."; `CleanupPending` → "No pudimos terminar la
     comprobación. Inténtalo de nuevo."; other failures by the existing Google access error copy.
  4. Running: the host's blocking progress. `Erased` → an empty guest and the one-time message "Tus datos de
     Google se borraron de este teléfono y de tu Drive. Tus otros teléfonos con esta cuenta siguen teniendo sus
     datos; allí verán “Tus respaldos ya no están en Drive” y elegirán qué hacer." and the note "Tallybook sigue teniendo permiso en tu cuenta de Google. Puedes quitarlo
     en la página de permisos de tu cuenta; si lo haces, tus otros dispositivos te pedirán permiso otra vez."
     and an action opening Google's account permissions page through `LocalUriHandler` (URL confirmed at
     implementation, as "Liberar espacio" does). `Refused` → the matching message, nothing changed.
     `Incomplete` → the pending sheet.
- Pending sheet (once per foreground while `ErasePending`, never blocking the guest dataset): "El borrado de tus
  datos de Google no terminó" / "Mientras tanto, nada se respalda. Lo que falta se borrará cuando lo termines."
  Actions: "Reintentar" (reauthentication then resume) or, when the stored link is not the owner's,
  "Iniciar sesión con la cuenta de estos datos"; "Ahora no"; and **"Quitar de este teléfono (se pierden los
  cambios sin respaldar)"**, the explicit destructive exit, always offered here, with its second confirmation
  ("Se pierde lo que no se respaldó y no se puede deshacer. Lo que haya quedado en tu Drive no se borra.").
- Local removal and the pending sheet's exit **list the facts** (`RetainedFacts`): "También se borran las copias de
  seguridad guardadas solo en este teléfono." when `hasProtectedCopy`; "También se borra la copia del modo invitado
  de esos datos" when `Moved` and, when `Diverged`, "…, con los datos que agregaste después de pasarlos a tu
  cuenta"; an unknown facts read shows "puede que se borren otras copias guardadas en este teléfono".
- Local removal (`LocalRemovalViewModel` variants): `Protected` → "Se respaldaron en tu Drive el {fecha} y podrás
  recuperarlos iniciando sesión con la misma cuenta."; `Unprotected`/`Unreadable`/`Pending` → "Hay cambios que no
  están respaldados y se pierden. No se puede deshacer."; always a second confirmation; actions "Quitar" /
  "Cancelar"; Drive is never touched and the copy says remnants there stay.
- Never starts from a background path; each action fires once per tap; progress and failure copy come from the
  host (`EraseGoogleAccount`, `EraseGoogleData`).
- Strings appended to `erasure_strings.xml` (four locales); TalkBack labels on the destructive buttons and a
  live-region announcement for the outcome message.

## Tests

- The confirmation sheet and the completion message both carry the other-phones sentence in every locale and
  reuse the D3 sheet's title text (`sync_backups_missing_title`) rather than retyping it.
- Typed mappings: every `ErasureOutcome`, refusal, protection variant, wrong-account and `CleanupPending` state
  has a string in four locales; the confirmations show exactly the lines the facts flag (preflight for the erasure, `RetainedFactsReader` for the
  removals), including a Diverged guest copy and protected copies.
- Host graph: real `GoogleAccountErasure` with FakeDrive: the full flow from a linked session ends with a clean
  guest and an empty drive; after an injected delete failure the pending sheet shows, Retry completes; with the
  wrong-account state the explicit exit removes the Google dataset and the marker and leaves Drive alone; the
  Profile rows appear in exactly the states above (linked, signed-out, guest with hidden data, guest pending).
- Previews: sheets and dialogs, light/dark, large font.

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`; Xiaomi
(Google consent by hand): the Exit sequences "Google erasure" and "Destructive exit" and, with the tablet linked,
the D3 sheet on the tablet.
