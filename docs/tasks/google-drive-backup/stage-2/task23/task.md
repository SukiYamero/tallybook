# Stage 2 / Task 23 — Association UI

Blocks: task27. Blocked by: task22.

## Goal

The user sees and decides the move in the agreed words, with honest progress and no way to start it
twice.

## Files

- `feature/association/{ui,viewmodel}`: an app-level ViewModel (resolved outside the session scope)
  over `DatasetAssociation` and `DatasetTransitions.state`; a sheet rendered by the shell host above
  `key(sessionKey)`:
  - `Offer`: title "¿Pasar tus datos a tu cuenta de Google?", body "Tus movimientos, cuentas y
    categorías de este teléfono pasan a {email} y se respaldan en tu Drive. El modo invitado queda
    vacío.", actions "Pasar a mi cuenta" / "Ahora no";
  - `BackupsFound`: explains that this account already has Tallybook data and that joining it arrives
    in a later version; guest data stays;
  - `tooLarge`: explains that the data is too large to back up yet; nothing moves;
  - `mergeGuest` (same account after a sign-out): "Pasar los datos del modo invitado a tu cuenta" with
    the guest counts;
  - progress while `Working`, error with Retry on `Failed`.
- Strings in a new `composeResources/values{,-en,-es-rAR,-pt-rBR}/association_strings.xml`; es is the
  base above, the others adapted per [wording](../../../../wording.md).
- Entry points: after `connectDrive` in onboarding, the `offerAssociation`/`offerMergeGuest`
  selection states, and Profile (task27). "Ahora no" records nothing; the offer stays available.
- Tests: ViewModel maps every state; confirm fires `move` once per tap and is disabled while
  `Working`; previews for each state in light/dark.

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`;
Xiaomi: the user links an empty Drive and moves the data (consent by hand).

## As built

- `feature/association/{viewmodel,ui}`. `AssociationViewModel` (Koin `viewModel`, resolved in `App`
  next to `AppStartupViewModel`) watches the `Idle` selections of `DatasetTransitions.state` only:
  `OpenGuest(offerAssociation)` runs `inspect()`, `OpenGoogle(offerMergeGuest)` reads the new
  `DatasetAssociation.guestCounts()`. `SeedsOnly` calls `createFromSeeds()` with no question once the
  app is in the foreground. Sheets: `Offer(email)`, `MergeGuest(counts)`, `BackupsFound`, `TooLarge`,
  `InspectFailed` (Retry / Ahora no). It reaches the dataset layer through the narrow
  `AssociationGateway` so the tests fake it.
- The sheet is rendered by `AssociationSheetHost` inside `DatasetTransitionHost`'s content, outside
  `key(sessionKey)`, and hides while a transition is `Working` (its blocking screen covers the shell;
  progress and `Failed` + Retry use the association copy in `DatasetTransitionHost`). Confirm calls
  `move()` / `mergeGuestInto()` once, clears the sheet at once and is ignored while `Working`.
- "Ahora no" is remembered in memory only, for the current selection (nothing is persisted, so the
  offer returns at the next start); the same selection repeating after a finished move does not ask
  again. Onboarding needs no code of its own: `connectDrive` changes the link and the selection
  becomes `OpenGuest(offerAssociation = true)`.
- Profile (task27): read `LocalAssociationOfferEntry.current` (provided by `App`, no-op default):
  show the row while `offerAvailable.collectAsStateWithLifecycle()` is true and call `onOpenOffer()`
  on tap.
