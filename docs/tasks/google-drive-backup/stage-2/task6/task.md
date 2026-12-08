# Stage 2 / Task 6 — Size, time and memory at 10k, 20k and 50k movimientos

Blocks: stage-2 exit. Blocked by: task5.

## Goal

Measure what a real base costs before anything relies on the cap, and record the numbers the
backlog's resumable-upload trigger refers to.

## Files

- `androidHostTest/.../sync/SyncCodecSizeTest.kt`: generates realistic datasets (movimientos with
  titles, descriptions, tags, several cuentas and categorías, tombstones at 5 %, recurrencias and
  budgets) at 10k, 20k and 50k movimientos with a fixed seed; encodes and decodes each.
  - Asserts: 50k stays under the cap; compressed size grows roughly linearly (each step within 2.5×
    the previous per-movimiento size); the decoder reads the input once through a counting source.
  - Records (test output, not assertions, because JVM heap is not deterministic): compressed bytes,
    bytes per movimiento, encode and decode time, peak heap sampled from `Runtime`.
- Write the measured numbers into this file's Evidence section and into the README's Size bullet if
  they differ materially from the user's estimate (≈ 75 B per movimiento).
- Tagged so the default host suite runs only the 10k case; the full run is a named Gradle test filter
  used at the stage exit.

## Evidence

_Filled in by the run._

## Checks

detekt, ktfmtCheck, the full-size run once.
