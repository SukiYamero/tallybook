# Error reporting

## Contexto

Crashes and unexpected storage failures, above all failing to save a movimiento, reach the team
through Sentry instead of failing in silence; a Profile switch turns reports off, and people can
report a problem in their own words. Approved design:
[spec](../superpowers/specs/2026-11-19-error-reporting-design.md).

## Waves

The [implementation plan](../superpowers/plans/2026-11-19-error-reporting.md) owns the task
breakdown; every task builds on the previous one's interfaces, so each wave is one task, executed and
reviewed in order.

- **Wave 1**: Task 1 (operation names, funnels) · **Wave 2**: Task 2 (common reporting service)
- **Wave 3**: Task 3 (Sentry on Android) · **Wave 4**: Task 4 (Profile card and switch)
- **Wave 5**: Task 5 (report a problem) · **Wave 6**: Task 6 (docs, device acceptance)

## Verificación

- **APIs sensibles a versión/plataforma**: Sentry Kotlin Multiplatform SDK (0.30.0 newest on
  2026-11-17, 0.29.0 previous), Android artifact only;
  [releases](https://github.com/getsentry/sentry-kotlin-multiplatform/releases),
  [KMP docs](https://docs.sentry.io/platforms/kotlin/guides/kotlin-multiplatform/). The pinned version
  and its evidence are recorded in Task 3.
- **Contrato de integración**: a Koin test boots the real modules with a fake reporter, fails a
  write on Movimiento, Transferencia and Recurrencia, and sees each named failure; a scrub test proves
  a storage message with a monto and a título leaves neither.
- **Runtime por target**: on the confirmed physical Xiaomi with the real DSN — a forced crash, a
  failed movimiento creation tagged critical, two problem reports and a refused third, and nothing
  with the switch off. iOS keeps a no-op reporter; its runtime belongs to the backlog's iOS item.
