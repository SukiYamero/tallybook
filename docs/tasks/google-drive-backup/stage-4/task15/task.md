# Stage 4 / Task 15 — Account replacement flow and host

Blocks: task17, task19. Blocked by: task8.

## Goal

Signing in with an account that is not the one this phone retains shows what is retained and whether
replacing it is safe, replaces it after an explicit confirmation, and continues to the new account's Drive
consent, all in a flow that survives the session being closed underneath it; it never leaves a half-linked
state, and it always offers a way out.

## Context

- **Why app-level**: replacing while the retained dataset is open `SignedOut` closes that session, which
  disposes the shell, its navigation and every shell-scoped view model. The onboarding route that started
  the flow (opened from Profile inside the shell) would be destroyed mid-replacement. So the flow's state
  and screens live in an app-level view model and a host rendered above `key(sessionKey)` (like
  `AssociationSheetHost` and `BackupsMissingSheetHost`), exactly the pattern `DatasetTransitions` follows for
  work that outlives a session.
- `OnboardingViewModel` (Welcome → DriveAccess), entries `FirstLaunch` and `Profile`; `AccountReplacement`
  (task8); `GoogleDataErasure.discard()` (task3); `DriveAccessScreen`/`DriveAccessUiState` (the Drive consent
  screen onboarding already has); `AccountLinkRepository.connectDrive`.
- The retained record has no email, so the screens say "otra cuenta de Google", never a name.
- `connectDrive`'s mismatch guard stays as a backstop: this flow clears the record first.

## Behavior

- `feature/replacement/{viewmodel,ui}`: `ReplacementViewModel` (Koin `viewModel`, resolved in `App` next to
  `AssociationViewModel`) holds `ReplacementState?` = `null` · `Offer(account, assessment)` ·
  `ConfirmReplace(account, assessment)` · `ConfirmRemove(account)` · `Connect(account)` · `Error`. A host
  (`ReplacementHost`) draws it above the shell. `App.kt` edit: provide the host and the view model (this task
  owns `App.kt` in wave E; task17 edits it in wave F).
- Start: after `signIn()` succeeds, `OnboardingViewModel` asks `AccountReplacement.assess(subject)`.
  `NothingRetained`/`SameAccount` → `DriveAccess(account)` as today. Anything else → it **hands the account to
  `ReplacementViewModel.begin(account, assessment)` and finishes** (`Finished`), so onboarding's own screens
  are gone before anything can close a session.
- Screens (es proposals; others adapted, the retained account is never named):
  - `Replaceable(lastBackupAt, hasProtectedCopy, guestCopy)`: title "Este teléfono guarda los datos de otra
    cuenta"; body "Se respaldaron en el Drive de esa cuenta el {fecha}. Para usar {email}, se quitan de este
    teléfono." (no date: "Se respaldaron en el Drive de esa cuenta."; never "siguen respaldados", the date is
    the last contact with Drive); actions "Reemplazar" and "Usar la otra cuenta";
  - confirmation: "¿Quitar de este teléfono los datos de la otra cuenta?" / "Su respaldo en Drive no se toca y
    podrás recuperarlos iniciando sesión con esa cuenta." / "Quitar"; **when `hasProtectedCopy`** the body adds
    the line "Hay una copia de seguridad guardada solo en este teléfono; también se borra." (the protected
    copies of the whole-copy choice exist nowhere else); when `guestCopy == Moved` it adds "También se borra la
    copia del modo invitado que quedaba de esos datos.";
  - `Refused(...)` (typed `when`, exhaustive over `UnprotectedReason` including `OtherOwner`, `ErasePending`,
    `BackupsMissing`, `Paused`, plus `SameAccount` and `GuestCopyDiverged`): same title; the body always leads
    with the reassurance. `UnsentChanges`/`UploadInProgress`/`NoBase`/`NotAssociated`: "Tiene cambios que
    todavía no están en su Drive, así que no se pueden quitar sin perderlos. Inicia sesión con esa cuenta para
    respaldarlos."; `BackupsMissing`/`Paused`: "Su respaldo necesita atención. Inicia sesión con esa cuenta
    para revisarlo."; `ErasePending`: "Su borrado no terminó. Inicia sesión con esa cuenta para completarlo.";
    `OtherOwner`: "No pudimos comprobar el respaldo de esos datos."; `GuestCopyDiverged`: "En el modo invitado
    hay datos que todavía no pasaron a esa cuenta. Inicia sesión con esa cuenta para terminar de pasarlos.";
    actions "Usar la otra cuenta" and **"Quitar de este teléfono (se pierden los cambios sin respaldar)"**;
  - `Unreadable`: "No pudimos comprobar el respaldo de esos datos. Siguen guardados en este teléfono." with
    "Reintentar" (re-assess), "Usar la otra cuenta" and the same "Quitar de este teléfono …" exit;
  - the explicit exit opens a second confirmation (`ConfirmRemove`): "¿Quitar de este teléfono los datos de la
    otra cuenta?" / "Se pierden los cambios que no se respaldaron y no se puede deshacer. Lo que haya quedado
    en el Drive de esa cuenta no se borra." plus **the facts of the assessment (`RetainedFacts`, task8), listed
    explicitly**: when `hasProtectedCopy` "También se borran las copias de seguridad guardadas solo en este
    teléfono."; when the guest copy is `Moved` "También se borra la copia del modo invitado de esos datos.";
    when `Diverged` (the `GuestCopyDiverged` refusal leads straight here) "También se borra la copia del modo
    invitado, con los datos que agregaste después de pasarlos a esa cuenta." / "Quitar" →
    `GoogleDataErasure.discard()`; it ends in the same
    `Connect` step;
  - `Connect(account)`: the existing `DriveAccessScreen` composable over a `DriveAccessUiState`, driven by
    `ReplacementViewModel`: "Permitir Drive" runs `connectDrive(account)`; success clears the flow (the
    selection then offers the association); a failure shows the existing Google access error; Back / "Ahora no"
    clears the flow and leaves the phone a guest with an empty guest dataset (the other account's data is safe
    in Drive when replacement ran, which is why replacement required protection).
  - "Usar la otra cuenta" clears the flow without touching anything; the person taps "Conectar con Google"
    again to reopen the chooser.
- Confirm calls `replace()` once per tap and is disabled while the transition is `Working` (its blocking
  screen covers the host; `Failed` + Retry come from the host's copy, task3). When the transition ends the view
  model re-assesses: `NothingRetained` → `Connect(account)` (so a retried replacement the host completed
  still advances); a `Refused` result shows the refusal screen with the fresh reason. The state is in memory
  only: after a process death nothing is pending (the record is cleared or intact, the link is `guest`).
- Strings in `replacement_strings.xml` (four locales).

## Tests

- ViewModel (fakes): every assessment → state; confirm fires `replace` once per tap and is ignored while busy;
  `Replaced` → `Connect`; `Refused` result → refusal screen; Failed transition then retried to success
  advances; the protected-copy and moved-guest lines appear exactly when flagged; "Usar la otra cuenta" and
  Back change nothing (fake `AccountReplacement` asserts no calls); the exit needs its second confirmation, shows exactly the facts' lines (a Diverged guest copy and a protected
  copy are never omitted) and calls `discard()` once; `Connect` failure shows the error and keeps the account.
- Typed mapping test: every `UnprotectedReason`, `SameAccount` and `GuestCopyDiverged` has a body string in all
  four locales.
- **Host test of the SignedOut case** (real controller, real `AccountReplacement`, file-backed): the retained
  dataset open `SignedOut` with an attached shell host; the onboarding view model is started from inside that
  shell and hands off; confirming replaces and **closes the session under it**; the app-level flow survives
  (state still `Connect(account)`), the guest opens, and `connectDrive` for the new account then stores the link
  with the record gone. Also the case where onboarding was not inside the closed session (guest open).
- Previews: each screen and confirmation, light/dark, large font.

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`; Xiaomi
(Google consent by hand, a second Google account needed): the Exit sequence "Replacement".
