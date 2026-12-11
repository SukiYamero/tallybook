# Stage 4 / Task 13 — Profile: access setting and signed-out card

> **Superseded (user decision 2026-12-09):** the Profile toggle, the signed-out card (`ProfileAccount.SignedOut`) and
> their strings, previews and tests were removed; sign-out goes to the welcome screen with no notice. Nothing below is
> built.

Blocks: task14, task16. Blocked by: task1, task6.

## Goal

The person can turn local access after sign-out on or off from Profile, and a phone that is signed out
with its Google data open says so honestly and offers to sign in again.

## Context

- Setting and selection: task6 (`LocalAccessRepository`, `last`). Session access: task1 (`DatasetAccess`; Profile's view
  model lives in the session scope, so it can be handed the session's access).
- Profile today: `ProfileAccount.Guest(canLink)` / `Google(email, isSigningOut, signOutFailed)`;
  `AccountCard`; `AccountEntries`; strings in `onboarding_strings.xml`; the link CTA starts the
  onboarding flow with `OnboardingEntry.Profile` (signing in with another account is just a link: selection opens that account's dataset or its association, task6).
- Wording: [wording](../../../../wording.md) — reason first, reassure about data, no jargon, two
  sentences at most.

## Behavior

- The toggle row appears in the Google card when the link is `Google` (linked) and also in the signed-out
  card. Proposed es copy (en, es-AR, pt-BR adapted, not translated word for word):
  - label "Seguir usando mis datos al cerrar sesión";
  - supporting, on: "Tus datos de la cuenta siguen en este teléfono y puedes editarlos sin iniciar sesión.
    No se respaldan hasta que vuelvas a entrar con la misma cuenta.";
  - supporting, off: "Al cerrar sesión, tus datos de la cuenta quedan ocultos en este teléfono hasta que
    vuelvas a entrar con la misma cuenta."
  Both sentences are the consequence of the next sign-out; nothing is erased either way.
- Signed-out card (`ProfileAccount.SignedOut`, chosen when the session's access is `SignedOut`): title
  "Cuenta de Google"; body "Tus datos de la cuenta siguen en este teléfono. Se respaldarán cuando
  inicies sesión con la misma cuenta."; no backup status line, no sign-out button, no email (the device
  keeps none after sign-out); actions: "Iniciar sesión" (the existing link CTA path with
  `OnboardingEntry.Profile`) and the toggle. Turning the toggle off here hides the data at once (selection
  re-runs, the guest opens) and is not destructive: signing in with the same account brings it back; the
  guest card that follows has no toggle, because with the setting off the data cannot be reopened without
  signing in, as the product rule says.
- A guest phone with a Google link and a retained dataset hidden (setting off) shows today's guest card
  unchanged.
- `ProfileViewModel` takes the session's `DatasetAccess` and `LocalAccessRepository`; the setting write
  is one call per tap, disabled while pending, and a failed write shows a field error and keeps the old
  value (the repository is the single source; the UI never shows a value it has not stored). A failed read
  of the setting disables the toggle with the existing unavailable treatment.
- Live-region announcement of the signed-out card's state change, as the status line does.

## Tests

- ViewModel (commonTest style of `ProfileViewModelTest`): account mapping for linked, signed-out,
  guest, guest-with-hidden-data; toggle fires once per tap, disabled while pending, failure keeps the old
  value and shows the error, read failure disables; signed-out card has no sign-out and no backup
  actions.
- Host graph test (`ProfileViewModelGraphHostTest`): a `SignedOut` scope resolves a Profile view model with
  `DatasetAccess.SignedOut` and no backup source; a linked scope as before.
- Previews: signed-out card, toggle on/off, light/dark; the existing preview files are extended.

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`;
Xiaomi (confirmed device): toggle on, sign out → card and data; toggle off while signed out → guest; sign
in again → data back.
