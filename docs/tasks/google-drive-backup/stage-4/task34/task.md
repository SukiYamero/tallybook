# Stage 4 / Task 34 — A dataset that needs a newer app ends on "update required", not a Retry

Found on the device run (tablet, 2026-12-10). Blocks: the device exit. Builds on: the join (stage 2,
`DatasetJoin`, `PrivateDriveApply`), the convergence (`DatasetConvergence`), the association sheet
(`AssociationViewModel`, `AssociationSheet.UpdateRequired`).

## Goal

A join or a convergence whose Drive files need a newer app shows the existing "update required" surface,
never a failure with a Retry that cannot succeed. Nothing new is written, and the guest is kept.

## Context

- Inspection (`AssociationInspector`, `joinTarget`) only compares the listing's sync-file *format* version,
  so a dataset whose base was written by a newer app with the same format but a higher *schema* version is
  offered and joined.
- During the join, `SyncFileDecoder.checkVersion` fails with `SyncDecodeError.UpdateRequired`. `SyncApplier`
  stops with `ApplyResult.Paused(SyncPause.UpdateRequired, …)` (event `NEWER_FORMAT`), and `PrivateDriveApply`
  throws `PrivateApplyFailure.ApplyBlocked` (permanent). That loses *why* it stopped.
- The join transition then ends `TransitionState.Failed(AssociationJoin)`: the host shows "No pudimos unir tus
  datos" with "Reintentar". Retrying fails the same way forever.
- Convergence: the permanent failure feeds `recordConvergenceBlock`. Find what the person sees there today
  (transition failure "No pudimos unir tus datos de Drive" and/or Profile's
  `profile_backup_convergence_blocked`).

## Behavior

- `PrivateDriveApply` keeps the reason. An apply that stops on `SyncPause.UpdateRequired` throws a distinct
  permanent failure (for example `PrivateApplyFailure.UpdateRequired`), separate from the other `ApplyBlocked`
  causes. Messages stay fixed: no IDs and no content.
- **Join**: that failure does not end in `TransitionState.Failed`. The association flow shows the existing
  `AssociationSheet.UpdateRequired` (title `association_update_required_title`, the existing store button
  when a store URI exists). It does not show the transition failure screen or a Retry. Everything else
  behaves as on any failed join: the building file is deleted, no record is written, the guest is reopened
  with its data, and the link stays as it is. Use the existing join-failure mechanics. A precedent for
  signalling a typed non-failure outcome out of `join()` is `targetChanged`.
- **Convergence**: a convergence that stops on update-required must not offer a Retry that can never
  succeed. It shows the existing update-required backup status (`BackupMessage.UPDATE_REQUIRED` /
  `profile_backup_update_required`), or the closest existing update-required surface. The loser keeps
  working and backing up as it does today for a held convergence. The convergence-block bookkeeping for
  permanent failures is unchanged.
- No new strings. No copy changes. If you believe a surface needs new copy, stop and report.
- Telemetry: the existing `NEWER_FORMAT` event is enough. Don't add a report that carries IDs.

## Tests (failing first)

- Join where Drive holds a base whose header `schemaVersion` is higher than supported. Assert:
  - the association ends on the `UpdateRequired` sheet, not a `Failed` transition;
  - the building file is gone, there is no retained record, the guest is open with its rows, and the link
    is unchanged.
  Confirm this test fails on the current code (it shows `Failed(AssociationJoin)`).
- Same for a change file at a higher schema.
- Other permanent apply failures (wrong owner, unreadable base) behave exactly as before. Pin them.
- Convergence with a winner whose base needs a newer app shows no transition failure with a Retry. The
  update-required status shows, and the loser stays open and usable.
- Use real seams (`FakeDrive`, the real decoder), not mocks of `PrivateDriveApply`.
