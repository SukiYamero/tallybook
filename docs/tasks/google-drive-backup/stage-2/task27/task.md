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

## As built

- `ProfileViewModel` takes an optional `ProfileBackupSource` (`status` + `backUpNow()`), bound in
  `datasetScopeModule` only when the scope's `Dataset` is `Google` and `getOrNull<SyncCoordinator>()`
  resolves; a guest scope has none, so `ProfileUiState.backup` stays empty. `SyncStatus` maps to a
  `BackupLine` (message + actions) in `ProfileBackup.kt`; the UI maps messages and actions to strings
  through typed maps and the age of `UpToDate` through `backupAge`.
- Back up now and Retry call `backUpNow()` once per tap (`isRequesting` bridges the gap before the
  coordinator reports `BackingUp`); both are disabled while `BackingUp`, requesting or reconnecting.
  Reconnect Drive runs `AccountLinkRepository.connectDrive(account)` (the interactive
  `authorizeDrive` plus its end-to-end verification, from the tap) and then `backUpNow()`; a failure
  other than `Cancelled` shows the onboarding Google-access message under the status.
- "Liberar espacio" sends `ProfileEffect.OpenUri(GOOGLE_STORAGE_URL)`; `ProfileRoute` opens it with
  `LocalUriHandler` (`collectProfileEffects`, tested with a fake `UriHandler`).
- URL: `https://one.google.com/storage/management`. Fetched on 2026-12-08: it answers 302 to Google
  sign-in with `continue=` set to itself, as does `https://one.google.com/storage`. Google's Drive
  help (support.google.com/drive/answer/6374270) names `/storage/management` as the page to manage
  and delete files, so that one is used.
- The card reads `LocalBackupsMissingEntry` (the "Ver opciones" action of `BackupsMissing`) and
  `LocalAssociationOfferEntry` ("Pasar mis datos a la cuenta") in `ProfileRoute` and hands them down
  as `AccountEntries`. A Google-linked guest session has no status, so the card shows the local body
  (`profile_account_google_local_body`) and the association entry instead; the B body is shown only
  when a coordinator backs the dataset up.
- The status line is a polite live region. The relative time is read when the tab becomes active or
  the status changes, never on a timer, so the live region does not announce every minute.
- Strings: `onboarding_strings.xml` in the four locales.
