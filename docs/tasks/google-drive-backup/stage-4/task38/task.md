# Stage 4 / Task 38 — Screen readers cannot reach the app behind a blocking screen

Found on the device run (Xiaomi, 2026-12-10, step 4). Approved by the parent session (not user-visible copy).
Builds on: `DatasetTransitionHost` (the working and failure `BlockingScreen`s).

## Goal

While a blocking screen is shown (a transition's working screen, such as "Estamos borrando tus datos de este
teléfono y de tu Drive.", or its failure screen), assistive technology sees and announces only that screen. Nothing
of the app underneath can be focused or activated.

## Context

- `DatasetTransitionHost` draws `content()`, then a `BlockingScreen` on top, in the same window. `BlockingScreen`
  consumes pointer events, but the content's semantics stay in the tree.
- The device's accessibility dump during the resumed Google erase listed Home's controls as clickable and focusable
  under the overlay (Search, the balance card, "Add first movement", the bottom bar's Profile and Add movement, Sync
  tools), followed by "Loading…" and the working text. A TalkBack double-tap performs an accessibility click, which
  bypasses `pointerInput`, so a person could open Profile or Add movement during an erase.
- The failure screen's `MessageFrame` has a polite live region. The working screen has none, so its text is not
  announced when it appears.

## Behavior

- While `BlockingScreen` is shown (`Working` without `ownsItsProgress`, or a `Failed` that draws a screen),
  `content()` is hidden from accessibility, for example `Modifier.clearAndSetSemantics {}` on the content's
  container, applied only while blocking. When no blocking screen shows, content semantics are untouched. Keep the
  content composed: it must not be torn down or recomposed into a different tree, or the session state underneath
  could reset.
- The working screen's text is a polite live region, like the failure screen's, so it is announced when it
  appears. `TallybookLoadingState`'s content description ("Loading…") may stay. Avoid announcing both twice if a
  simple merge is possible; otherwise keep it as is and say so.
- Nothing visual changes. No new strings.

## Tests (failing first)

- Compose UI test in `commonTest/.../ui/test/` (device-only, like `DatasetTransitionHostTest`), extending that
  test if it exists:
  - with a `Working(EraseGoogleAccount)` state over content that has a clickable node, `onNodeWithText`/`onNode`
    finds no content node (`assertDoesNotExist`) while the working text exists and has the live-region semantics;
  - with `Idle`, the content node is found and clickable again.
- Confirm the test fails on the current code.
- If a host (Robolectric) Compose test can host `DatasetTransitionHost`, prefer it, so the check runs in the host
  suite. Otherwise add the device-only test and make sure `:shared:compileAndroidDeviceTest` passes. The run will
  execute it on the device.
