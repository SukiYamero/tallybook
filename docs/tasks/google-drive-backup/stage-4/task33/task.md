# Stage 4 / Task 33 — The sign-out lock while a guest migration is unverified

Blocks: task29. Blocked by: task23, task26, task32. Redesign: [erasure-redesign.md](../erasure-redesign.md) section 6.

## Goal

While the linked account A holds a `Moved` claim (the guest data moved into A and its first backup is not verified), the person cannot sign out or switch account, so the guest copy stays a pure safety copy of A's data and new guest data never mixes with it. Erasing A stays possible and clears the claim; verifying the first backup clears it too.
The user's own message explains the block.

## Context

- `DatasetTransitions.signOut()` (transition `SignOut`; `OwedSignOut` clears the owed flag), `AccountLinkRepositoryImpl.signOut()`/`connectDrive`, Profile's sign-out entry (`AccountEntries`, `ProfileViewModel`, `ProfileRoute`; Profile files were last edited by task26), the onboarding sign-in flow, `RetainedDatasetRepository.state` (`claimed`),
  `StartupSources.retained`, the recovery migration of task32, `NetworkMonitor`. Task32 reduced the claim to `None | Moved`.
- Every path that opens the guest while a claim exists is tabulated in redesign section 6; with this lock none of them lets the guest be used. The erase's own sign-out is not the refused path: its claim is released at step 3 of the erase and the record is cleared before the sign-out.

## Behavior

- `DatasetTransitions.signOut()` returns a typed `SignOutResult`: `SignedOut` or `Refused(MigrationPending)`. It checks, under the transition lock, whether the **linked account's record holds a `Moved` claim** (a failed read of the store is also a refusal, never "no claim"); on a refusal it changes nothing. Other callers of the sign-out (recovery's owed sign-out, the erase's own) do not go
  through this check (they call `OwedSignOut`/`AccountLinkRepository.signOut` directly, as today).
- Profile's "Cerrar sesión" shows the typed refusal as the message `sign_out_blocked_migration` (a snackbar, no dialog): the user's wording "Conéctate a internet para terminar de pasar tus datos a tu cuenta. Después podrás cerrar sesión." (es-AR: "Conectate a internet para terminar de pasar tus datos a tu cuenta. Después vas a poder cerrar sesión."; en: "Connect to the internet to finish moving your data to your
  account. Then you can sign out."; pt-BR: "Conecte-se à internet para terminar de passar seus dados para a sua conta. Depois você poderá sair."), four locales in `onboarding_strings.xml` or the Profile strings file where the sign-out copy lives. The tap also asks the coordinator for one `Back up now` (no extra UI) so an online phone verifies the backup sooner.
- **Account switch**: `AccountLinkRepositoryImpl.connectDrive(account)` refuses with a typed `GoogleAccessError.MigrationPending` when a different account is chosen while the linked account holds a `Moved` claim (defense in depth: the only way to reach another account's sign-in is a sign-out, which is refused). Its message reuses `sign_out_blocked_migration`.
- When the first base verifies the claim clears (`GuestEraser`, task32) and the guest copy is deleted: sign-out works from then on without any other change; Profile's state reacts to the retained flow, so the row is a normal sign-out again.
- **Must not trap**: Profile's "Borrar datos" is not affected by the lock (online); "Volver a respaldar" and Back up now work. The block applies only to sign-out and switch.
- The lock is not a persisted flag: it is derived from the record's claim every time, so there is no state to migrate or to leave behind.

## Tests (failing first)

- `signOut()` with a `Moved` claim on the linked record → `Refused(MigrationPending)`, link, record, guest and datasets unchanged (a recording fake asserts no client sign-out call); with `None` or no record → `SignedOut` as before; an unreadable store → refused; a claim held by a **non-linked** record (a legacy case the migration releases) does not block.
- Offline and online behave the same (the lock is not network-dependent); the message appears; Back up now is requested once per tap.
- The erase of A with a `Moved` claim succeeds (task25's steps), ends signed out through its own path, and the claim is gone before the sign-out; the first-base verification (a fake coordinator) clears the claim and the next sign-out succeeds.
- Every row of redesign section 6's table has a test: startup after a kill keeps the guest closed; A's file missing opens the guest copy (the data-safe path) and `retrySelection` releases the claim; a failed transition's rollback reopens the guest behind the blocking failure screen; the welcome screen's "Continuar como invitado" is unreachable with a claim (assert no state offers it).
- `connectDrive` for another account while a claim is held → `MigrationPending`, nothing stored; for the same account or with no claim → as before.
- UI (Compose host tests): the snackbar text in four locales; the key resolves everywhere; no dialog.


## Approved addition

Test: while the lock holds, the Profile "Borrar datos" row still works online. The lock never blocks an erase.

## Approved addition (two lock messages)

There are two lock messages, both approved. The view model chooses between them from the network monitor at tap time:
- `sign_out_blocked_migration` (offline): the text above.
- `sign_out_blocked_migration_pending` (any other cause): "Todavía no terminamos de pasar tus datos a tu cuenta. Revisa el respaldo en Perfil; después podrás cerrar sesión."
  - es-AR: "Todavía no terminamos de pasar tus datos a tu cuenta. Revisá el respaldo en Perfil; después vas a poder cerrar sesión."
  - en and pt-BR: the same meaning.

Test: each message is chosen from the network state at tap time.

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`. Device: exit step 5 (hold the first base with the debug delay, try to sign out online and offline).

## Approved addition (switch refusal and storage faults)

- The account switch refusal picks its message the same way: the onboarding view model reads the network monitor when `connectDrive` refuses with `MigrationPending` and shows `sign_out_blocked_migration` (offline, `MigrationPendingOffline`) or `sign_out_blocked_migration_pending` (otherwise).
- A sign-out refused because the link or the retained store is unreadable is `Refused(StorageUnreadable)`; Profile shows its existing sign-out error (`profile_account_sign_out_error`), never a lock message, and asks for no backup.
