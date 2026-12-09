# Stage 2 / Task 2 — Platform seams: gzip and streaming digests

Blocks: task3, task5. Blocked by: stage 1.

## Goal

Streaming gzip and streaming SHA-256/MD5 usable from common code, decided on evidence from the
resolved dependencies before anything is built on them.

## Files

- Evidence first (recorded in this file): the resolved okio version in the Gradle dependency report,
  and whether its common source set offers `GzipSink`/`GzipSource` (or `Deflater`/`Inflater`) and a
  streaming hashing sink for Android and iOS Native. Declare okio explicitly in the version catalog if
  it is only transitive today.
- `core/data/sync/Compression.kt` and `core/data/sync/StreamingDigest.kt`: okio in common if the
  evidence says so; otherwise `expect`/`actual` — Android with `java.util.zip` and
  `java.security.MessageDigest`, iOS `actual`s that fail as unsupported (iOS is guest-only).
  ```kotlin
  interface StreamingDigest { fun update(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size); fun hex(): String }
  fun sha256Digest(): StreamingDigest
  fun md5Digest(): StreamingDigest
  fun gzip(sink: okio.Sink): okio.Sink           // or the expect/actual equivalent
  fun gunzip(source: okio.Source, maxInflated: Long): okio.Source // fails past maxInflated
  ```
- Tests (commonTest where the platform allows, androidHostTest otherwise): known-answer vectors for
  SHA-256 and MD5 (empty, short, multi-chunk); gzip round trip; `gunzip` fails past the inflated cap
  (zip-bomb fixture); interoperability with `java.util.zip` output.

## Checks

detekt, ktfmtCheck, targeted host tests, `:androidApp:assembleDebug`, `:shared:compileKotlinIosArm64`.

## Evidence and decision (recorded)

- Resolved okio: `com.squareup.okio:okio:3.9.1` (`./gradlew :shared:dependencies`: `okio-jvm`,
  `okio-iosarm64`, `okio-iossimulatorarm64` 3.9.1, pulled transitively and pinned `strictly` by
  `datastore-core-okio:1.2.1`). It is now declared explicitly in the catalog (`okio = "3.9.1"`, same
  version as the strict constraint) and as a `commonMain` dependency of `:shared`.
- Android (`okio-jvm-3.9.1.jar`): `okio.GzipSink`, `GzipSource`, `DeflaterSink`, `InflaterSource`,
  `HashingSink`, `HashingSource` (java.util.zip / MessageDigest underneath).
- iOS Native (`okio.klib` of `okio-iosarm64` and `okio-iossimulatorarm64`; declarations read from the
  klib metadata, `depends=` includes `org.jetbrains.kotlin.native.platform.zlib`): `GzipSink`,
  `GzipSource`, `Deflater`, `Inflater`, `DeflaterSink`, `InflaterSource`, `HashingSink`,
  `HashingSource`, and the pure-Kotlin `Md5`/`Sha256` hash functions. zlib-backed, so gzip works on
  iOS too, not only on Android.
- Confirmed by compiling: `:shared:compileKotlinIosArm64` and `:shared:compileAndroidMain` both build
  `commonMain` code that calls `Sink.gzip()`, `GzipSource` and `HashingSink.sha256/md5`.
- Decision: okio in `commonMain`, no `expect`/`actual`. `gzip`/`gunzip` live in `Compression.kt`
  (`gunzip` wraps `GzipSource` in a cap that throws `InflatedSizeExceededException`), the digests in
  `StreamingDigest.kt` (`HashingSink` over `blackholeSink()`). Tests: `commonTest` (`CompressionTest`,
  `StreamingDigestTest`), JVM interop in `androidHostTest` (`CompressionInteropTest`: `GZIPInputStream`
  / `GZIPOutputStream` / `MessageDigest`).
