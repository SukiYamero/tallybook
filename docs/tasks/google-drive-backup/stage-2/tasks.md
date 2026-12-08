# Stage 2 — Backup from this device

Objective: a linked Google dataset is backed up automatically and verifiably to `appDataFolder`, and
a guest who links an account with no Tallybook file in Drive gets a Google dataset (with this
device's data after confirmation). Restore is stage 3; here a Drive that already holds Tallybook files
pauses safely. Architecture: [README](../README.md#architecture). Depends on decisions D1–D4.
Execution rules: [README](../README.md#execution-rules).

| Task | Unit | Blocked by |
| --- | --- | --- |
| [task1](task1/task.md) | Snapshot row DTOs, raw read/insert/delete queries, schema-coverage tests | stage 1 |
| [task2](task2/task.md) | `SnapshotCodec`: envelope, encode/decode/validate, digests, gzip evidence, version rules | task1 |
| [task3](task3/task.md) | `DatasetSnapshotStore`: capture and `replaceWith` transactions, round-trip integration test | task1, task2 |
| [task4](task4/task.md) | `GoogleApiTransport` extracted from the access verifier: per-call caps and timeouts, error reasons | stage 1 |
| [task5](task5/task.md) | `DriveSnapshotRemote` + bounded backoff | task4, task1 (`SnapshotFile`) |
| [task6](task6/task.md) | Silent `driveToken`/`invalidate`, sign-out awaits in-flight authorization, `VerifiedDriveTokens` | task4 |
| [task7](task7/task.md) | `NetworkMonitor` (Android callback, iOS always available) | stage 1 |
| [task8](task8/task.md) | `backup_state` table (14→15), `BackupStateStore`, pure `HeadAnalysis` | stage 1 |
| [task9](task9/task.md) | `BackupCoordinator`: cycle, triggers, status, retention | task3, task5, task6, task7, task8 |
| [task10](task10/task.md) | Startup selection, account-mismatch guard, `DatasetAssociation` move and recovery | task9 |
| [task11](task11/task.md) | Profile backup status, Back up now, Reconnect, B wording in 4 locales | task9 (parallel with task10) |

Waves: A = task1, task4, task7, task8 · B = task2, task5, task6 · C = task3 · D = task9 ·
E = task10, task11. Each wave's tasks own disjoint files; `.sq` files touched by task1 (new queries)
and task8 (`BackupState.sq`, `14.sqm`) are different files; Koin modules: task5/task6/task7 each add
one app-level module file, task9 adds the coordinator to the dataset scope.

## Exit

- Integration test: file-backed SQLDelight → production codec → production Ktor client on MockEngine
  → acknowledged revision; the same bytes restored into a fresh database reproduce every row and the
  primary currency. A normal cycle is asserted at ≤ 4 Drive calls.
- Xiaomi (the user does consent by hand): link with an empty Drive and keep this device's data;
  create/edit/delete + Undo → Profile shows Backed up with a time; airplane-mode edit → Pending →
  reconnect → Backed up; kill the app during an upload and reopen → one verified head, no duplicate;
  revoke Tallybook in Google account settings → Reconnect Drive, local edits still saved;
  `profile_account_google_body` shows the B wording in es, en, es-AR, pt-BR. Record whether Drive
  returned `md5Checksum` for `appDataFolder` files and whether `clearToken` after a 401 works.
- Sonnet boundary review of the stage diff, findings resolved; then the parent session's review.
