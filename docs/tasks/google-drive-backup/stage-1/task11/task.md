# Stage 1 / Task 11 — Seed localization as a session effect

Blocks: task12. Blocked by: task9. Parallel with task10.

## Goal

`AppDisplayViewModel` stops holding dataset repositories; seeded-category localization runs for the
open session whenever the app language or the session changes.

## Context

`AppDisplayViewModel` takes `CategoriaRepository` + `CategorySeedProvider` and runs
`localizeSeeded` from `onLocaleApplied()`, called by `App.kt` after the locale is applied.

## Changes

- `core/data/SeedLocalizer.kt`: `suspend fun localize(): DataOutcome<Unit>` wrapping
  `categoriaRepository.localizeSeeded(categorySeedProvider.getCategories())`; declared global now,
  moved into the scope by task12.
- `App.kt` shell: `LaunchedEffect(resolvedLocale, sessionKey) { seedLocalizer.localize() }` after the
  locale is the process default (same ordering guarantee as today's `onLocaleApplied`).
- `AppDisplayViewModel` keeps only display settings; remove `onLocaleApplied` and its call.
- Tests: `AppDisplayViewModel` tests updated; a test that a locale change and a new session key each
  trigger one localization.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`;
Xiaomi: switch the app language in Profile and see seeded category names follow.
