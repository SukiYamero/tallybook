# Stage 3 / Task 3 — Cuenta currency and type lock in Google datasets (decision P1)

Blocks: task7, task12, task26. Blocked by: stage 2.

## Goal

In a Google dataset a cuenta's currency and type cannot change once the cuenta exists, so a
currency or type change can never merge with another device's new movimiento and silently
reinterpret its amount. Lands before any second device can join.

## Context

- [README — Merge, decision P1](../../README.md#merge). Business logic already states the rule
  ([Cuentas](../../../../business-logic.md#cuentas), the Locks bullet); this task makes the code match
  it and re-reads the wording.
- Today `CuentaRepositoryImpl.update` locks the currency while the cuenta is referenced or is the
  default cash, and the type while referenced (`CuentaWrite.CurrencyLocked` / `TypeLocked`); one
  device cannot know what other devices reference. `AccountsViewModel` mirrors the locks from
  `observeReferencedIds()`; `AccountSheet.typeLocked` / `currencyLocked` drive the form.
- Dataset-bound bindings read the open dataset (`get<Dataset>() is Dataset.Google`, as the
  bootstrapper's `stampsSeedRows` does).

## Behavior

- `CuentaRepositoryImpl` gets `locksCurrencyAndType: Boolean` (constructor, default `false`;
  `di/RepositoryModule.kt` passes `get<Dataset>() is Dataset.Google`). `CuentaRepository` exposes it
  as `val locksCurrencyAndType: Boolean`. In `update`, when it is `true`, a different `moneda` returns
  `CurrencyLocked` and a different `tipo` returns `TypeLocked` whether or not the cuenta is
  referenced (the duplicate-name check still comes first, as today). Everything else (name, saldo
  inicial, día de corte, color, archive, delete, create) is unchanged, and the guest dataset keeps
  today's rules exactly.
- `AccountSheet.forEdit`/`AccountsViewModel`: `referenced` becomes `locks || id in referencedIds`, so
  the sheet shows the type and currency read-only before Save, with a reason that is true for an
  unreferenced cuenta: new strings `account_type_locked_synced` and `account_currency_locked_synced`
  in `strings_accounts.xml` (es base, en, es-rAR, pt-BR), e.g. "Para que tus saldos cuadren en todos tus
  dispositivos, la moneda no cambia una vez creada la cuenta. Si necesitas otra, crea una cuenta
  nueva." The existing strings stay for the guest dataset. `QuickCuentaViewModel` needs no change
  (it only creates).
- The sync simulation: `SimStep.ChangeCuentaMoneda` and its runner step now expect
  `CuentaWrite.CurrencyLocked` in the Google dataset (the model stays unchanged) — adapt
  `ScenarioRunner` and its tests; the seeded scenarios still pass.
- Business logic: re-read the Locks bullet and the Access section; change only wording that is now
  inaccurate (edits in the Cuentas section only).

Tests: repository (file-backed): Google mode refuses a moneda change and a tipo change on an
unreferenced, a referenced and a default-cash cuenta, and allows renaming, color, archive and delete;
guest mode keeps today's table (the existing tests, unchanged); a repository built with the flag off
over the same data still allows the change (the flag, not the data, decides); view model: the sheet
of a Google cuenta has both locks and the synced reason, a guest unreferenced cuenta has neither;
the simulation still passes at 20 seeds.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
Xiaomi (Google dataset open): edit a cuenta with no movimientos → type and currency read-only with the
new reason; guest dataset behavior unchanged. This is also the first device look at the locked sheet.
