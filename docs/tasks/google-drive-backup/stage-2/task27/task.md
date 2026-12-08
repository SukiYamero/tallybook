# Stage 2 / Task 27 — Profile backup status and B wording

Blocks: stage-2 exit. Blocked by: task18, task23, task25.

## Goal

Profile tells the truth about the backup, offers Back up now and Reconnect, and the linked-account
copy finally says the data is backed up.

## Files

- `feature/profile/{ui,viewmodel}`: `AccountCard` (Google linked) shows a status line mapped from
  `SyncStatus` — Backed up · relative time / Pending / Backing up / Reconnect Drive / Couldn't back
  up · Retry / Offline / Update the app / Choice needed / Backups
  missing (opens the task25 sheet) / Too large to back up / Couldn't verify the backup / Check this
  phone's date and time / Drive full: "Tu Google Drive no tiene espacio. Tus datos siguen guardados en
  este teléfono." with "Liberar espacio", which opens Google's storage page (`https://one.google.com/storage`,
  confirmed at implementation) through Compose's `LocalUriHandler` in common code — a "Back up now" action (one call per tap, disabled while
  `BackingUp`) and "Reconnect Drive" that runs the existing interactive `authorizeDrive` from the tap
  (foreground action only), then triggers `backUpNow`. Status changes are announced (live region).
- `composeResources/values{,-en,-es-rAR,-pt-rBR}/onboarding_strings.xml`: replace
  `profile_account_google_body` with the B text (es: "Tus movimientos se guardan en este dispositivo y
  se respaldan automáticamente en tu Drive."; en/es-AR/pt-BR following [wording](../../../../wording.md));
  status strings in the same four locales, in the file that holds Profile strings.
- `ProfileViewModel` reads `SyncCoordinator.status` from the session scope (absent for guest); a
  guest with a Google link and no record shows the association entry from task23 ("Pasar mis datos a la cuenta", also for `BackupsFound`) instead of a status.
- Tests: ViewModel maps every `SyncStatus` (Drive full opens the storage page through a fake
  `UriHandler`), Back up now and Reconnect fire once per tap; previews
  for each status in light/dark.

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`;
Xiaomi visual check of the card states reachable on device (Backed up, Pending, Offline, Reconnect).
