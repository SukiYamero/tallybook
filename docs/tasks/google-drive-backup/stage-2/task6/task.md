# Stage 2 / Task 6 — Size, time and memory at 10k, 20k and 50k movimientos

Blocks: stage-2 exit. Blocked by: task5.

## Goal

Measure what a real base costs before anything relies on the cap, and record the numbers the
backlog's resumable-upload trigger refers to.

## Files

- `androidHostTest/.../sync/SyncSizeDataset.kt`: the seeded generator (random UUID ids, titles and
  descriptions from word pools, tags, six cuentas, 40 categorías, recurrencias, presupuestos,
  correcciones, 5 % tombstones, a base envelope with its content hash).
- `androidHostTest/.../sync/SyncCodecSizeTest.kt`: encodes and decodes each size.
  - Asserts: every size stays under the cap; per-movimiento size changes by at most 2.5× between
    consecutive sizes (either direction); the encoded bytes decode to an equal envelope.
  - Records (report file, not assertions, because JVM time and heap are not deterministic):
    compressed and inflated bytes, bytes per movimiento, encode and decode time, peak live heap
    sampled after a forced GC every 20 ms (a lower bound: a spike between samples is missed).
    The report is `shared/build/reports/sync-codec-size.txt`. Encode time includes its own
    self-decode; decode time is a separate run with the SHA-256 given.
- The default host suite runs only the 10k case. The 20k and 50k cases are gated by the Gradle
  property `tallybook.syncSizeFull` (wired in `shared/build.gradle.kts`).
- **Single-read property.** `SyncCodec.decode` takes a `ByteArray`, so there is no source to count
  and a counting seam cannot be added without changing task5's API. What holds instead: the
  inflated stream is consumed once, line by line, and its length is bounded by `maxInflated`; the
  input array is traversed at most twice (SHA-256 when an expectation carries one, then inflate) and
  is copied once into an okio `Buffer`, bounded by `maxBytes`. The test
  `inflatedCapBoundsEverythingTheDecoderReads` proves the bound: a cap equal to the inflated size
  decodes, one byte less fails `InflatedTooLarge`, so the decoder never reads past the cap.
- Full run (stage exit), from the worktree root:
  `./gradlew :shared:testAndroidHostTest --tests '*SyncCodecSizeTest*' -Ptallybook.syncSizeFull`

## Evidence

Default test heap (no change needed). Generated data, fixed seed, base envelope (content hash
verified on decode), cap = 4,934,464 B.

| Movimientos | Compressed B | Inflated B | B / movimiento | Encode ms (with self-decode) | Decode ms | Dataset heap MiB | Peak live heap over dataset, encode / decode MiB |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 10,000 | 924,158 | 6,124,076 | 92.4 | 141 | 61 | 4.9 | 21.2 / 20.2 |
| 20,000 | 1,828,431 | 12,182,767 | 91.4 | 273 | 122 | 9.8 | 41.7 / 39.7 |
| 50,000 | 4,540,356 | 30,321,743 | 90.8 | 662 | 294 | 24.1 | 103.0 / 98.0 |

- Bytes are identical between runs (fixed seed). A second full run measured encode 214 / 352 / 856 ms
  and decode 132 / 168 / 331 ms, so times vary by up to about 50 %; heap figures moved by under 1 MiB.
- 50k fits: 92 % of the cap. Growth is linear (92.4, 91.4, 90.8 B per movimiento).
- Against the estimate: about 91 B per movimiento against 75 B (+21 %). The cap is reached at about
  54k movimientos, not 65k to 70k, and 4 MiB (the resumable-upload trigger) is about 46k. README Size
  bullet and the backlog item were updated; the trigger stays "a measured base above 4 MiB".
- Encode holds about two copies of the aggregate list (the input and the self-decoded envelope):
  peak live heap over the dataset is about 4.3× the dataset at 50k (103 MiB over 24 MiB), so the
  50k encode needs about 130 MiB live, well inside the 512 MiB default test heap. Decode alone peaks
  at about 98 MiB over (the inflated lines and the JSON trees before they become rows).
- Inflated size at 50k is 30 MB, under the 64 MiB `maxInflated`: the cap would trip at about 110k
  movimientos, past the compressed cap.
- Times were taken after a warm-up on a 2k dataset and on a laptop JVM; phone
  timings were not measured here.
- The generated data is a conservative proxy (random UUID ids, random dates, few repeated
  descriptions); real data may compress better, as the user's 75 B suggests.

## Checks

detekt, ktfmtCheck, the full-size run once.
