# Stage 2 — Backup from this device

Objective: a linked Google dataset is backed up automatically and verifiably to `appDataFolder`, and
a guest who links an account with no Tallybook file in Drive gets a Google dataset (with this
device's data after confirmation). Restore is stage 3; here a Drive that already holds Tallybook files
pauses safely. Architecture: [README](../README.md#architecture). Depends on decisions D1–D4 and on
the Drive evidence and fallbacks of [stage-1/task13](../stage-1/task13/task.md). Execution rules:
[README](../README.md#execution-rules).

Every task ends with an installable, working app: tasks 1–11 add code that no user path reaches until
task12 creates the first Google dataset, so the guest app is unchanged until then.

| Task | Unit | Blocked by |
| --- | --- | --- |
| [task1](task1/task.md) | Snapshot row DTOs, raw read/insert/delete queries, `SnapshotFile`, schema-coverage tests | stage 1 |
| [task2](task2/task.md) | `SnapshotCodec`: envelope, encode/decode/validate, digests, gzip evidence, version rules | task1 |
| [task3](task3/task.md) | `DatasetSnapshotStore`: capture and `replaceWith` transactions, round-trip integration test | task1, task2 |
| [task4](task4/task.md) | `GoogleApiTransport` extracted from the access verifier: per-call caps and timeouts, error reasons | stage 1 |
| [task5](task5/task.md) | `DriveSnapshotRemote` + bounded backoff; stage-1 probe removed | task4, task1, stage-1/task13 |
| [task6](task6/task.md) | Silent `driveToken`/`invalidate`, sign-out awaits in-flight authorization, `VerifiedDriveTokens` | task4 |
| [task7](task7/task.md) | `NetworkMonitor` (Android callback, iOS always available) | stage 1 |
| [task8](task8/task.md) | `backup_state` table (14→15), `BackupStateStore`, pure `HeadAnalysis` + retention | stage 1 |
| [task9](task9/task.md) | `BackupCycle`: the eight steps, `verifyUpload` chain, error mapping | task3, task5, task6, task8 |
| [task10](task10/task.md) | `BackupCoordinator`: triggers, debounce, serialization, pause gating, ON_STOP flush, status, scope wiring | task7, task9 |
| [task11](task11/task.md) | `StartupSelection` + account-mismatch guard in `connectDrive` | stage 1 |
| [task12](task12/task.md) | `DatasetAssociation` happy path + association sheet | task3, task6, task8, task10, task11 |
| [task13](task13/task.md) | Association crash recovery at startup + failure injection | task12 |
| [task14](task14/task.md) | Profile backup status, Back up now, Reconnect, B wording in 4 locales | task10, task12 |

Waves (one owner per shared file per wave): A = task1, task4, task7, task8, task11 · B = task2, task5,
task6 · C = task3 · D = task9 · E = task10 · F = task12 · G = task13, task14. `.sq` files touched by
task1 (new queries) and task8 (`BackupState.sq`, `14.sqm`) are different files; app-level Koin modules:
task5/task6/task7 each add one module file; the dataset-scope module is edited by task10, then task12.
The shell host file is edited by task11, then task12; the startup path by task11, then task13.

## Exit

- Integration test: file-backed SQLDelight → production codec → production Ktor client on MockEngine
  → acknowledged revision; the same bytes restored into a fresh database reproduce every row and the
  primary currency. A normal cycle is asserted at the request budget of the `verifyUpload` branch the
  device evidence selected (≤ 4 Drive calls on the md5 branch).
- Xiaomi (the user does consent by hand): link with an empty Drive and keep this device's data;
  create/edit/delete + Undo → Profile shows Backed up with a time; edit then leave the app at once →
  the ON_STOP flush uploads (Logcat shows the acknowledgment while the app is in the background;
  reopening shows Backed up with that time and issues no create); airplane-mode edit →
  Pending → reconnect → Backed up; kill the app during an upload and reopen → one verified head, no
  duplicate; kill during the association move and reopen → one dataset with the data; revoke Tallybook
  in Google account settings → Reconnect Drive, local edits still saved; `profile_account_google_body`
  shows the B wording in es, en, es-AR, pt-BR.
- Sonnet boundary review of the stage diff, findings resolved; then the parent session's review.
