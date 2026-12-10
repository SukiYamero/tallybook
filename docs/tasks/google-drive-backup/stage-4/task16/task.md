# Stage 4 / Task 16 — Erasure UI, Profile wiring, pending sheet

> **Superseded or reworked:** Replaced by [task26](../task26/task.md) (and task27 for the notices): no explain sheet, completion sheet, permissions link or pending sheet was built. See [erasure-redesign.md](../erasure-redesign.md#51-entry).

Blocks: task18. Blocked by: task14, task15.

## Goal

The person can erase their Google data from the phone and from Drive, understands exactly what that does before it
happens (including that other phones keep their own copy), proves they own the account, and always sees an
unfinished erasure and how to finish it.

## Context

- `ErasureViewModel` (task15), the sheet pattern of `BackupsMissingSheetHost` (an app-level view model and a sheet
  rendered by the shell host outside `key(sessionKey)`), the Profile card and entries (`AccountCard`,
  `AccountEntries`, `ProfileRoute`; edited after tasks 13 and 14), `App.kt`, `erasure_strings.xml` (created by
  task3).
- This is the in-app deletion pathway the Play-readiness increment will point to.
- **No other erase or removal entry exists.** Profile has no signed-out card (user decision: sign-out goes
  to the welcome screen) and shows no "remove account data from this phone" row; the replacement flow and the destructive
  local exit were dropped by user decision. The D3 sheet ("Borrar de este teléfono") remains the only local erase.
- Copy proposals below are es base; en, es-AR, pt-BR adapted per [wording](../../../../wording.md).

## Behavior

- `feature/erasure/ui`: `ErasureSheetHost` rendered by the shell host (like the other app-level sheets), provided to
  Profile through `LocalErasureEntry`. Profile rows:
  - linked Google card: "Borrar mis datos de Google" (destructive text button, below sign out);
  - an unfinished erasure for the linked account (or for the active selection): the status "El borrado de tus datos
    de Google no terminó." with "Reintentar".
- Full erase flow:
  1. Sheet "¿Borrar tus datos de Google?" with the preflight's facts: "Se borran tus datos de este teléfono y todos
     los respaldos de Tallybook en el Drive de {email}." / **the other-phones line, plain and always shown**: "Los
     otros teléfonos con esta cuenta conservan su propia copia de los datos. Allí cada uno verá “Tus respaldos ya no
     están en Drive” y elegirá qué hacer; borrar aquí no los borra." / "No se borra tu cuenta de Google ni otros
     archivos de tu Drive. Tampoco se borran los datos de otras cuentas en este teléfono." / when
     `hasProtectedCopy`: "También se borran las copias de seguridad de esta cuenta guardadas solo en este
     teléfono." / when `guestCopy != NotPending`: "También se borra la copia del modo invitado que quedaba de estos
     datos" (`Diverged`: "…, con los datos que agregaste después de pasarlos a tu cuenta."; `Unknown`: "Puede que
     también se borre la copia del modo invitado que quedaba de estos datos.") / "Los archivos que ya
     compartiste y las copias del sistema no se borran." Offline: action disabled with "Necesitas conexión para
     borrar los respaldos de tu Drive." Actions "Continuar" / "Cancelar".
  2. Final dialog "Esto borra tus datos de Google y no se puede deshacer." / "Borrar" / "Cancelar".
  3. Account chooser and Drive consent (`Authenticating`). Cancelled → back to step 1; wrong account → "Esa no es la
     cuenta de estos datos. Elige la misma cuenta."; `CleanupPending` → "No pudimos terminar la comprobación.
     Inténtalo de nuevo."; other failures by the existing Google access error copy.
  4. Running: the host's blocking progress. `Erased` → an empty guest and the one-time message "Tus datos de Google se
     borraron de este teléfono y de tu Drive. Tus otros teléfonos con esta cuenta siguen teniendo sus datos; allí
     verán “Tus respaldos ya no están en Drive” y elegirán qué hacer." and the note "Tallybook sigue teniendo permiso
     en tu cuenta de Google. Puedes quitarlo en la página de permisos de tu cuenta; si lo haces, tus otros
     dispositivos te pedirán permiso otra vez." and an action opening Google's account permissions page through
     `LocalUriHandler` (URL confirmed at implementation, as "Liberar espacio" does). `Refused` → the matching message (`LocalStorage`: "No pudimos empezar el borrado. No se borró nada y tus respaldos
     siguen funcionando.", which is not a pending state),
     nothing changed. `Incomplete` → the pending sheet.
- Pending sheet (once per foreground for **every** pending entry, including an account pending while another is linked, never
  blocking the open dataset): "El borrado de tus datos de Google no terminó" / "Mientras tanto, nada se respalda en
  esa cuenta. Lo que falta se borrará cuando lo termines." Actions: "Reintentar" (reauthentication then resume) or,
  when the stored link is not the owner's, "Iniciar sesión con la cuenta de estos datos"; "Ahora no". For a pending
  account that is not the linked one: "Hay un borrado de otra cuenta sin terminar. Inicia sesión con esa cuenta para
  terminarlo." with the same sign-in action and "Ahora no"; it never blocks the linked account's dataset. There is
  no "quitar de este teléfono" action: with no local exit, the only way to remove an account's data is to finish its
  erasure (or the person clears the app's data in Android settings, documented in task18).
- Never starts from a background path; each action fires once per tap; progress and failure copy come from the host
  (`EraseGoogleAccount`).
- Strings appended to `erasure_strings.xml` (four locales); TalkBack labels on the destructive buttons and a
  live-region announcement for the outcome message.

## Tests

- Typed mappings: every `ErasureOutcome`, refusal, wrong-account and `CleanupPending` state has a string in four
  locales; the confirmation shows exactly the lines the facts flag (including a Diverged guest copy and protected
  copies); the confirmation sheet and the completion message both carry the other-phones sentence in every locale
  and reuse the D3 sheet's title text (`sync_backups_missing_title`) rather than retyping it; the confirmation
  mentions that other accounts' data on the phone is untouched.
- Host graph: real `GoogleAccountErasure` with FakeDrive: the full flow from a linked session ends with a clean
  guest and an empty drive and a second account's data intact; after an injected delete failure the pending sheet
  shows and Retry completes; a pending erase of another account does not hide the linked account's data and shows
  the sign-in message; the Profile rows appear in exactly the states above (linked, unfinished erasure) and no
  removal row exists in any state.
- Previews: sheets and dialogs, light/dark, large font.

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`; Xiaomi
(Google consent by hand): the Exit sequence "Google erasure" and, with the tablet linked, the D3 sheet on the tablet.
