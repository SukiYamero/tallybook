# Stage 3 / Task 5 — Update required: the status and the Play Store hint

Blocks: task20, task22, task27. Blocked by: stage 2.

## Goal

A device that meets a file written by a newer version of the app stops syncing, tells the person
why in plain words, and points to the update — never publishing, compacting or deleting over it.

## Context

- [README — Drive layout](../../README.md#drive-layout) (forward compatibility): a listed file with a
  newer `formatVersion` or an unknown kind, or a decoded file the codec reports as `UpdateRequired`,
  pauses the device. Stage 2 already persists `SyncPause.UpdateRequired`, shows
  `SyncStatus.UpdateRequired` and the Profile line `BackupMessage.UPDATE_REQUIRED`
  ("profile_backup_update_required"), with no action.
- Foreground re-evaluates this pause (README — Pauses), so installing the update and returning to
  the app resumes by itself.

## Behavior

- `BackupAction.OPEN_STORE` on the `UpdateRequired` line of `ProfileBackup.toBackupLine()`; its
  button label "Actualizar la app" (`profile_backup_update_action`; add the key to the four locales of
  `onboarding_strings.xml`, the existing file of the Profile backup strings). Tapping opens the Play
  Store page of this app through Compose's `LocalUriHandler`: `StoreLink.detailsUri()` (the `market://
  details?id=` URI of the application ID), falling back to `StoreLink.webUri()` (`https://play.google.com/
  store/apps/details?id=`) when the handler fails. `StoreLink` is a new interface in `core/data` — **not**
  a `fun interface`, so it can carry the second accessor:
  `interface StoreLink { fun detailsUri(): String?; fun webUri(): String? = null }`. Android implements it
  from the application ID; iOS (guest-only) returns `null` and the line shows the message without a
  button. The package name is never a literal in common code (`AppInfo` is a SAM with only
  `versionName()` and stays as it is).
- The existing message ("Para seguir respaldando, actualiza Tallybook. Tus datos siguen guardados en
  este teléfono.") already says what to do; keep it and the four locales, and only add the action
  label.
- The association sheet's "update required" case (task20) reuses the same action; this task only
  provides `StoreLink` and the Profile wiring.
- Dismissal: none; the pause clears itself at the next foreground once the files are readable.
- Registry (orchestrator): `StoreLink` binding in the module that provides `AppInfo`.

Tests: `ProfileBackup` line for `UpdateRequired` has the action when a store URL exists and none
when it does not; the view model opens the primary URI once and the fallback only after a failure;
`StoreLink` Android test for both URIs; no string is missing in any locale (the repo's string-parity
test); the singleton table test still walks every `SyncStatus`.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
Xiaomi, **after task17 provides the debug actions** (record "host-verified" in the meantime): upload the
newer-format file with the Sync tools, confirm Profile shows the message and "Actualizar la app", that
the button opens the Play Store entry (or its "not found" page for an unpublished debug build), then
delete the file with the tools' "Delete poison files" action and confirm the pause clears at the next
foreground.
