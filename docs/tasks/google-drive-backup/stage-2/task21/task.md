# Stage 2 / Task 21 — `DatasetTransitions`: app-level dataset switching

Blocks: task22, task24, task25. Blocked by: task20, stage-1/task9.

## Goal

One app-level owner opens and switches datasets — at startup and whenever the link or the retained
record changes — and hosts any work or UI that must outlive a session, so closing a session never
cancels the operation that closed it.

## Files

- `core/data/dataset/DatasetTransitions.kt` (app-level single, on an injected app-level
  `CoroutineScope`, serialized by one `Mutex`):
  ```kotlin
  class DatasetTransitions(...) {
    val state: StateFlow<TransitionState> // Idle(selection) | Working(kind, progress) | Failed(kind, retry)
    fun start()                                 // replaces the stage-1 startup path; observes link + record
    fun <T> runTransition(kind: TransitionKind, block: suspend TransitionScope.() -> T): Job // used by task22/task25
  }
  ```
  - `start()` runs recovery (task24 adds it), then `StartupSelection`, then opens the dataset through
    `ActiveDatasetController`; it keeps collecting the link and the record and re-runs selection on
    every change: sign-out closes the Google session and opens the guest; a link without a record
    sets `offerAssociation`; a record change opens the right dataset.
  - `runTransition` runs a block on the app-level scope (never `viewModelScope`), publishing
    `Working` while it runs. If it fails after the previous session was closed, it reopens the guest
    dataset, and the block's cleanup handler (task22) removes any `building` file; the state becomes
    `Failed` with Retry.
- Shell host (`App.kt`): renders `TransitionState` and the startup selection states (`Blocked` with
  sign out, `GuestWithError` with retry, blocking progress for `Working`, error with Retry for
  `Failed`) **above** `key(sessionKey)`, so they survive the session switch.
  Strings in a new `composeResources/values{,-en,-es-rAR,-pt-rBR}/dataset_strings.xml` following
  [wording](../../../../wording.md).
- `AppStartupViewModel` keeps only what still belongs to it (onboarding decision display); its link
  observation moves here.
- Tests (androidHostTest, real controller with test driver factory): sign-out while a Google session
  is open closes it and opens the guest; linking without a record offers association; a transition
  survives the shell's disposal (no cancellation when the session closes); a failure after closing
  reopens the guest and reports `Failed`; concurrent link changes serialize; startup with each
  selection outcome.

## Checks

Full host suite, detekt, ktfmtCheck, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.
Xiaomi: today's guest flows unchanged; sign in and out in onboarding.
