# Stage 2 / Task 14 — Profile backup status and B wording

Blocks: stage-2 exit. Blocked by: task10, task12. Parallel with task13 (disjoint files).

## Goal

Profile tells the truth about the backup, offers Back up now and Reconnect, and the linked-account
copy finally says the data is backed up.

## Files

- `feature/profile/{ui,viewmodel}`: `AccountCard` (Google linked) shows a status line mapped from
  `BackupStatus` — Backed up · relative time / Pending / Backing up / Reconnect Drive / Couldn't back
  up · Retry / Offline / Backups found in your Drive / Newer copy in Drive / Backups missing / Too
  large to back up / Choice needed — a "Back up now" action (one call per tap, disabled while
  `BackingUp`) and "Reconnect Drive" that runs the existing interactive `authorizeDrive` from the tap
  (foreground action only), then triggers `backUpNow`. Status changes are announced (live region).
- `composeResources/values{,-en,-es-rAR,-pt-rBR}/onboarding_strings.xml`: replace
  `profile_account_google_body` with the B text (es: "Tus movimientos se guardan en este dispositivo y
  se respaldan automáticamente en tu Drive."; en/es-AR/pt-BR following [wording](../../../../wording.md));
  status strings in the same four locales, in the file that holds Profile strings.
- `ProfileViewModel` reads `BackupCoordinator.status` from the session scope (absent for guest); a
  guest with a Google link and no record shows the association entry from task12 instead of a status.
- Tests: ViewModel maps every `BackupStatus`, Back up now and Reconnect fire once per tap; previews
  for each status in light/dark.

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`;
Xiaomi visual check of the card states reachable on device (Backed up, Pending, Offline, Reconnect).
