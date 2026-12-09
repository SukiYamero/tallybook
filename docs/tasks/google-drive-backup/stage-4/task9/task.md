# Stage 4 / Task 9 — `OwnerReauthentication`

Blocks: task11, task16. Blocked by: —.

## Goal

Erasing an account's data can demand a fresh, interactive proof that the person at the phone holds the
data's owner account; it stores no token and does not change the link.

## Context

- `GoogleAccessClient` (`signIn`, `authorizeDrive`, `driveToken`, `invalidate`, `signOut`),
  `DriveAccessVerifier` (`GoogleDriveAccessVerifier`), `AccountLinkRepositoryImpl.connectDrive`,
  `VerifiedDriveTokens`.
- Fresh owner authentication = the Credential Manager account chooser (`signIn()`, a foreground user action
  that always asks) returning the owner's subject, then an interactive `authorizeDrive`, then the end-to-end
  verification. A stored link or a cached token alone is not "fresh".
- **What the verifier does on Drive** (`GoogleDriveAccessVerifier`): after the UserInfo `sub` check it **creates,
  reads and deletes a small non-financial file** in `appDataFolder`, content `{"tallybookAccessCheck":1,...}`,
  with `appProperties = {tallybookKind: "access-check"}` (`CheckFileMetadata`). Because it carries a
  `tallybookKind`, **it is listed** by `DriveSyncRemote.list`, as `SyncFile.Unrecognized(kindValue =
  "access-check", formatVersion = null)`, for as long as it exists (normally well under a second; longer when
  its delete is unconfirmed: the verifier remembers it per account and retries before the next check,
  reporting `GoogleAccessError.CleanupPending`). Consequences, stated once for every later task:
  (a) in every oracle of tasks 7, 11, 12 and 18 a **sync file** means a created or listed file whose
  `tallybookKind` is `base` or `change`; the access-check file is not one, and the reauthentication is the only
  flow allowed to create one while an erasure is pending; (b) it needs connectivity; (c) `CleanupPending`
  means "the check passed but its temporary file could not be removed yet": the erasure flow treats it as
  retryable ("Inténtalo de nuevo"), never as success and never as wrong account; (d) `DriveErasure` (task10)
  counts access-check files apart from the files it erases and deletes them with the rest, since they are
  listed Tallybook-tagged files.
- **Open issue found while checking stage-2 code, reported to the orchestrator and not specified around**:
  `ListingRules.updateRequired()` treats every `SyncFile.Unrecognized` as "requires a newer app", so any
  listing that sees the check file (another device's cycle or this one's, during the check's lifetime; or
  indefinitely if its delete stays unconfirmed) pauses the device with `UpdateRequired` and raises the
  `NEWER_FORMAT` event. Foreground re-evaluates `UpdateRequired`, so a transient file clears itself; a stuck
  one does not. Stage 4 does not change or work around it.
- Security: tokens stay in memory (`DriveAccessGrant.toString` is redacted); nothing here writes a token, an
  email or a subject to DataStore, SQL, logs or reports.
- **Revocation is not part of this stage.** `AuthorizationClient.revokeAccess` revokes Tallybook's grant for
  the whole Google account, so every other device would hit `ConsentRequired` instead of the product's D3
  choice; the erasure therefore only clears this device's token and signs out locally (task11). An optional
  revoke action is a backlog item; no `revokeDriveAccess` seam is added.

## Behavior

- `core/data/auth/OwnerReauthentication.kt` (commonMain): `suspend fun confirm(owner: Dataset.Google):
  GoogleAccessResult<GoogleAccount>`:
  1. `client.signIn()`; failures pass through (`Cancelled`, `Unavailable`, `Busy` …);
  2. `account.subject != owner.subject` → `Failure(IdentityMismatch)`: nothing else is requested;
  3. `client.authorizeDrive(account)` (interactive, may show consent);
  4. `verifier.verify(account, grant)` (`CleanupPending` passes through unchanged for the caller to map);
  5. `Success(account)`. It does not write the link and does not retain the grant: later Drive calls go
     through `VerifiedDriveTokens.forOwner`, whose silent token now exists for that account.
- Binding line for the orchestrator.

## Tests

- `OwnerReauthenticationTest` with the existing fake client pattern (`AccountLinkRepositoryTest`): matching
  subject → Success after exactly one `signIn`, one `authorizeDrive`, one `verify`, no link write (the fake
  link repository records none); different subject → `IdentityMismatch` and `authorizeDrive`/`verify` never
  called; picker cancelled → `Cancelled`; consent denied → `PermissionDenied`; verifier failure and
  `CleanupPending` pass through; the grant never appears in any `toString` or captured log line.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
