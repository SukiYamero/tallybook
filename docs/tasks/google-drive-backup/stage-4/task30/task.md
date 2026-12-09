# Stage 4 / Task 30 — Documentation sync

Blocks: stage-4 exit. Blocked by: tasks 19–29. Replaces task18. Redesign: [erasure-redesign.md](../erasure-redesign.md#docs-task30).

## Goal

The product docs and the stage spec describe what the erasure redesign shipped, so `docs/business-logic.md` stays the single reference for
rules, including everything the UI no longer says. Only this task edits these files; no code changes.

## Behavior (documentation only)

- `docs/business-logic.md`, "Access, association and backup". Every other bullet of task18's list (several accounts, what opens at sign-in, signing out, no
  local exit, guest data moved into an account) stands as written there. **Replace** the Google-erasure content and amend the rest:
  1. *Erasing Google data* (replaces task18 item 4's Google half). "'Borrar datos' in Profile erases only the signed-in account's data, in this order and
     after two confirmations ('¿Borrar tus datos de Drive y de este teléfono?', then 'Esta acción no se puede deshacer. ¿Estás seguro?') and a fresh sign-in
     with that account: it stops that account's backups, leaves a small marker in the hidden Drive folder saying which datasets were erased on purpose (the
     marker is never removed and holds no data, only the dataset identifiers, the time and the name of the erasing device), deletes every Tallybook backup it
     can find in that account's Drive (all its devices and datasets; never other Drive files, the Google account or Moneta) and checks none is left, then
     deletes that account's data on this phone: its dataset, former-dataset leftovers, protected copies and the last CSV export. Other accounts' data on the phone
     and the guest data are never touched; the guest data that had moved into the account stays in guest mode and stops being attributed to the account.
     The app signs out and lands on the welcome screen. If the erase cannot finish it stays visibly pending (also after a restart), the account's backups stay
     stopped, other accounts keep working, and it is finished by signing in with that account. Tallybook's Drive permission is not revoked (the grant is
     account-wide); the person removes it in their Google account's permissions page. Files already shared from the CSV sheet and the system's own backups
     (Android's backup service) are outside the app and are not erased; the confirmations do not mention them, nor offline phones, other Drive files, shared
     files, system copies or protected copies."
  2. *Other devices with the same account* (replaces the 'other phones show D3' text of task18 item 4). "The next time another phone or tablet with that account
     syncs or opens its data, it finds the marker, erases its own data for that account (including unsent edits, which are lost), clears that account's
     record, signs the account out and shows 'Tus datos fueron borrados' — 'Se borraron desde tu otro dispositivo ({device})' ('...desde otro de tus
     dispositivos' when the device has no name) — on the welcome screen until the person taps 'Entendido', even across restarts. A phone that was offline does
     this whenever it comes back. Guest data and other accounts on that phone are untouched. Signing in again with the same account starts a new dataset (or
     joins the one another device created): the old marker never affects it."
  3. *The guarantee* (new). "The erase removes every Tallybook backup it can find and checks that none is left. Drive cannot lock a folder, so a device that was
     uploading at that very moment can leave one file behind; that file is invisible to every device and is deleted by the next device of the account that
     syncs. There is no guarantee beyond that."
  4. *Backups disappeared* (amends task18 item 5). "Only when this device's backups are gone and **no** erase marker names its data (for example the person
     deleted the hidden app data in Google's settings), it asks 'Volver a respaldar', 'No por ahora' or 'Borrar de este teléfono'..." (the rest as merged).
  Remove the mentions of 'Tus otros teléfonos... verán Tus respaldos ya no están en Drive' for an erasure, of the completion message and the permissions link, and the
  text that the other phones keep their copy.
- `docs/tasks/google-drive-backup/README.md`: *Decisions* (D3: "No cross-device erasure record" → "an erase marker for erasures; D3 only for vanishing"),
  *Drive layout* (the `erase-marker` kind, its properties, never deleted, hidden datasets), *Sync cycle* (step 3: the marker check precedes the analysis; a marker
  naming the dataset stops the cycle; strays are swept; the post-upload re-list; `MarkersOnly`), *Observability* (the new events, reason codes and counts), the
  boundary matrix (rows: erase marker present, marker race, corrupt marker, old marker vs new dataset; the D3 row says "without a marker"), and the stage 4 row.
- `docs/tasks/google-drive-backup/stage-4/tasks.md`: the table gains tasks 19–30 and marks task11 (reworked by 24/25), task12 (28), task15 and task16 (26), task17 (29) and
  task18 (30); the waves line; the oracle vocabulary (the erasure oracle is "zero Tallybook files except erase markers"); **decisions** 1 to 3 and the exit's Google
  erasure and D3 items are replaced by the redesign's; the accepted risks gain the publish-race residual and "a corrupt marker is reported, not acted on". Each
  superseded or reworked task file (`task10`, `task11`, `task12`, `task15`, `task16`, `task17`, `task18`) gets a one-line note at the top pointing to
  [erasure-redesign.md](../erasure-redesign.md) and the replacing task; their bodies are not rewritten.
- `docs/features/profile.md`: the "Borrar datos" entry and the pending status (no setting, no signed-out card, no completion sheet);
  `docs/features/error-reporting.md`: the new events (`ERASE_MARKER_UNREADABLE`, `ERASE_STRAY_REMOVED`), the `ErasedElsewhere` outcome and breadcrumb, `MARKER_MISSING`,
  counts and enums only, never the device name.
- `docs/wording.md`: nothing unless a rule emerged; the strings stay the source.
- `docs/backlog.md`: each with its trigger: follow D3 to the guest rule of decision 4 (trigger: the user's answer to the open point); a "data on this phone" screen
  (as task18 listed); marker housekeeping (trigger: a measured account with more than a few hundred markers; never delete before then); erasing an account's Drive from a phone
  with no local dataset for it; an optional "revoke Tallybook's Drive access"; the production deletion page reusing this pathway; native-speaker review of the new es-AR and pt-BR
  copy; the iPhone's device name entitlement if "iPhone" proves too vague.
- `AGENTS.md` only if a convention changed (expected: none; the named-constant rule for checkpoints may be added to the Sync section if the user wants it).

## Checks

`git diff --stat` touches only the files above; links and anchors resolve (`rg` for the moved anchors and for stale wording: "Tus respaldos ya no están en Drive" next
to an erasure, "completion", "Abrir permisos", "alsoGuestCopy" in the docs, "zero files with any"); no code changed. The "As built" of each task is the source; this task
reconciles the docs with what was built, not with these specs.
