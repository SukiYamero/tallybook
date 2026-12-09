package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncBaseInfo
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SyncCodecTest {
  private val codec = SyncCodec()

  private fun encoded(envelope: SyncEnvelope): SyncEncodeResult.Encoded =
      assertIs<SyncEncodeResult.Encoded>(codec.encode(envelope))

  private fun changeBytes() = encoded(changeEnvelope()).bytes

  private fun baseBytes() = encoded(baseEnvelope()).bytes

  private fun SyncCodec.errorOf(
      bytes: ByteArray,
      expected: SyncExpectation = expectation,
  ): SyncDecodeError = assertIs<SyncDecodeResult.Failed>(decode(bytes, expected)).error

  private fun assertRejected(
      expected: SyncDecodeError,
      bytes: ByteArray,
      using: SyncCodec = codec,
  ) = assertEquals(expected, using.errorOf(bytes))

  @Test
  fun changeFileRoundTripsEqual() {
    val envelope = changeEnvelope()
    val decoded = codec.decode(encoded(envelope).bytes, expectation)
    assertEquals(envelope, assertIs<SyncDecodeResult.Decoded>(decoded).envelope)
  }

  @Test
  fun baseFileRoundTripsEqualWithItsManifest() {
    val envelope = baseEnvelope()
    val decoded =
        assertIs<SyncDecodeResult.Decoded>(codec.decode(encoded(envelope).bytes, expectation))
    assertEquals(envelope, decoded.envelope)
    assertEquals(listOf("file-a", "file-b"), decoded.envelope.base?.manifest)
  }

  @Test
  fun emptyChangeRoundTrips() {
    val envelope = changeEnvelope(aggregates = emptyList())
    val decoded =
        assertIs<SyncDecodeResult.Decoded>(codec.decode(encoded(envelope).bytes, expectation))
    assertEquals(envelope, decoded.envelope)
  }

  @Test
  fun encodingIsDeterministic() {
    assertTrue(changeBytes().contentEquals(changeBytes()))
  }

  @Test
  fun digestsDescribeTheProducedBytes() {
    val result = encoded(baseEnvelope())
    assertEquals(sha256Digest().updateAll(result.bytes).hex(), result.digests.sha256)
    assertEquals(md5Digest().updateAll(result.bytes).hex(), result.digests.md5)
    assertEquals(result.bytes.size.toLong(), result.digests.size)
  }

  @Test
  fun matchingDigestIsAccepted() {
    val result = encoded(changeEnvelope())
    val expected = expectation.copy(sha256 = result.digests.sha256)
    assertIs<SyncDecodeResult.Decoded>(codec.decode(result.bytes, expected))
  }

  @Test
  fun wrongDigestIsRejectedBeforeInflating() {
    val bytes = changeBytes()
    assertEquals(
        SyncDecodeError.DigestMismatch,
        codec.errorOf(bytes, expectation.copy(sha256 = "0".repeat(64))),
    )
  }

  @Test
  fun stringsNeedingEscapesSurvive() {
    val decoded = assertIs<SyncDecodeResult.Decoded>(codec.decode(changeBytes(), expectation))
    assertEquals(fixtureAggregates(), decoded.envelope.aggregates)
    assertEquals(
        "almuerzo \"del día\" \\ \u0001 ñ 🍽",
        (decoded.envelope.aggregates.first { it.key.id == "mov-1" }.root as MovimientoRow).titulo,
    )
  }

  @Test
  fun capBoundaryIsInclusiveOnTheCompressedOutput() {
    val size = encoded(changeEnvelope()).bytes.size.toLong()
    assertIs<SyncEncodeResult.Encoded>(SyncCodec(maxBytes = size).encode(changeEnvelope()))
    assertEquals(
        SyncEncodeResult.TooLarge(size),
        SyncCodec(maxBytes = size - 1).encode(changeEnvelope()),
    )
  }

  @Test
  fun defaultCapIsFiveMegabytesMinusMargin() {
    assertEquals(5_000_000L - 65_536L, SyncCodec.DEFAULT_MAX_BYTES)
  }

  @Test
  fun decodeRejectsFilesOverTheCapBeforeReadingThem() {
    val bytes = changeBytes()
    assertRejected(SyncDecodeError.FileTooLarge, bytes, SyncCodec(maxBytes = bytes.size - 1L))
    assertIs<SyncDecodeResult.Decoded>(
        SyncCodec(maxBytes = bytes.size.toLong()).decode(bytes, expectation)
    )
  }

  @Test
  fun hostileInflationFailsCleanly() {
    val bomb = deflate("a".repeat(2_000_000))
    assertRejected(SyncDecodeError.InflatedTooLarge, bomb, SyncCodec(maxInflated = 100_000))
    assertRejected(SyncDecodeError.Malformed, bomb)
  }

  @Test
  fun notGzipAndTruncatedGzipAreBadCompression() {
    assertRejected(SyncDecodeError.BadCompression, "plain".encodeToByteArray())
    assertRejected(SyncDecodeError.BadCompression, byteArrayOf())
    val bytes = changeBytes()
    assertRejected(SyncDecodeError.BadCompression, bytes.copyOf(bytes.size - 10))
    val flipped = bytes.copyOf().also { it[it.size - 6] = (it[it.size - 6] + 1).toByte() }
    assertRejected(SyncDecodeError.BadCompression, flipped)
  }

  @Test
  fun emptyAndNonJsonFilesAreMalformed() {
    assertRejected(SyncDecodeError.Malformed, deflate(""))
    assertRejected(SyncDecodeError.Malformed, deflate("not json\n"))
    assertRejected(SyncDecodeError.Malformed, deflate("[1]\n"))
  }

  @Test
  fun aFinalLineWithoutItsNewlineIsMalformed() {
    val text = inflate(changeBytes())
    assertRejected(SyncDecodeError.Malformed, deflate(text.removeSuffix("\n")))
  }

  @Test
  fun unknownFormatIsRejected() {
    assertRejected(
        SyncDecodeError.UnknownFormat,
        changeBytes().edited("\"tallybook.sync\"", "\"moneta.backup\""),
    )
    assertRejected(SyncDecodeError.UnknownFormat, deflate("{\"other\":1}\n"))
  }

  @Test
  fun newerFormatVersionNeedsAnUpdateEvenWhenTheHeaderLayoutChanged() {
    assertRejected(
        SyncDecodeError.UpdateRequired,
        changeBytes().edited("\"formatVersion\":1", "\"formatVersion\":2"),
    )
    val future = "{\"format\":\"tallybook.sync\",\"formatVersion\":9,\"somethingNew\":[1,2]}\n"
    assertRejected(SyncDecodeError.UpdateRequired, deflate(future))
  }

  @Test
  fun newerSchemaVersionNeedsAnUpdate() {
    val current = SyncCodec.CURRENT_SCHEMA_VERSION
    assertRejected(
        SyncDecodeError.UpdateRequired,
        changeBytes().edited("\"schemaVersion\":$current", "\"schemaVersion\":${current + 1}"),
    )
  }

  @Test
  fun versionsThatAreNotPositiveIntegersAreMalformed() {
    val bytes = changeBytes()
    assertRejected(
        SyncDecodeError.Malformed,
        bytes.edited("\"formatVersion\":1", "\"formatVersion\":\"1\""),
    )
    assertRejected(
        SyncDecodeError.Malformed,
        bytes.edited("\"formatVersion\":1", "\"formatVersion\":0"),
    )
    assertRejected(
        SyncDecodeError.Malformed,
        bytes.edited("\"formatVersion\":1", "\"formatVersion\":1.5"),
    )
  }

  @Test
  fun anOlderSchemaVersionDecodesWithTheRowsAsWritten() {
    val older = changeEnvelope(schemaVersion = SyncCodec.CURRENT_SCHEMA_VERSION - 1)
    val decoded =
        assertIs<SyncDecodeResult.Decoded>(codec.decode(encoded(older).bytes, expectation))
    assertEquals(older, decoded.envelope)
  }

  @Test
  fun foreignOwnerAndDatasetAreRejected() {
    val bytes = changeBytes()
    assertEquals(
        SyncDecodeError.WrongOwner,
        codec.errorOf(bytes, expectation.copy(ownerSubject = "someone-else")),
    )
    val otherDataset = DatasetId.parse("dataset-2") ?: error("id")
    assertEquals(
        SyncDecodeError.WrongDataset,
        codec.errorOf(bytes, expectation.copy(datasetId = otherDataset)),
    )
  }

  @Test
  fun countsMustEqualTheRows() {
    val bytes = changeBytes()
    val lines = inflate(bytes).lines()
    assertRejected(
        SyncDecodeError.CountMismatch,
        deflate((lines.take(5) + lines.drop(6)).joinToString("\n")),
    )
    assertRejected(
        SyncDecodeError.CountMismatch,
        bytes.edited("\"movimiento\":4", "\"movimiento\":5"),
    )
  }

  @Test
  fun countsNamingAnUnknownTableAreMalformed() {
    assertRejected(
        SyncDecodeError.Malformed,
        changeBytes().edited("\"movimiento\":4", "\"viaje\":4"),
    )
  }

  @Test
  fun repeatedAndUnsortedRootKeysAreRejected() {
    val lines = inflate(changeBytes()).lines().filter { it.isNotEmpty() }
    val header = lines.first()
    val rows = lines.drop(1)
    assertRejected(
        SyncDecodeError.KeyOrder,
        deflate((listOf(header) + rows.reversed()).joinToString("\n", postfix = "\n")),
    )
    val duplicated = rows.take(1) + rows
    assertRejected(
        SyncDecodeError.KeyOrder,
        deflate((listOf(header) + duplicated).joinToString("\n", postfix = "\n")),
    )
  }

  @Test
  fun unsortedChildrenAreRejected() {
    val bytes = changeBytes()
    val first =
        "{\"table\":\"movimiento_etiqueta\",\"row\":{\"movimiento_id\":\"mov-1\",\"etiqueta_id\":\"tag-a\",\"posicion\":0}}"
    val second =
        "{\"table\":\"movimiento_etiqueta\",\"row\":{\"movimiento_id\":\"mov-1\",\"etiqueta_id\":\"tag-b\",\"posicion\":1}}"
    assertRejected(SyncDecodeError.KeyOrder, bytes.edited("$first,$second", "$second,$first"))
  }

  @Test
  fun aChildOfAnotherRootIsMalformed() {
    assertRejected(
        SyncDecodeError.Malformed,
        changeBytes()
            .edited("\"movimiento_id\":\"mov-1\"", "\"movimiento_id\":\"mov-9\"", all = true),
    )
  }

  @Test
  fun aChildTableThatDoesNotBelongToTheRootIsMalformed() {
    assertRejected(
        SyncDecodeError.Malformed,
        changeBytes()
            .edited("\"table\":\"movimiento_etiqueta\"", "\"table\":\"recurrencia_etiqueta\""),
    )
  }

  @Test
  fun unknownEnumValuesNeedAnUpdate() {
    val bytes = changeBytes()
    val cases =
        listOf(
            "\"tipo\":\"GASTO\"" to "\"tipo\":\"AHORRO\"",
            "\"medio_pago\":\"CREDITO\"" to "\"medio_pago\":\"CHEQUE\"",
            "\"frecuencia\":\"MENSUAL\"" to "\"frecuencia\":\"DIARIA\"",
            "\"tipo\":\"EFECTIVO\"" to "\"tipo\":\"CRIPTO\"",
            "\"moneda\":\"CLP\"" to "\"moneda\":\"EUR\"",
            "\"moneda_principal\":\"COP\"" to "\"moneda_principal\":\"EUR\"",
            "\"origen\":\"sistema\"" to "\"origen\":\"importada\"",
            "\"origen\":\"DICTADO\"" to "\"origen\":\"VOZ\"",
            "\"campo\":\"MONTO\"" to "\"campo\":\"NOTAS\"",
            "\"icono\":\"utensils\"" to "\"icono\":\"rocket\"",
            "\"color\":\"emerald\"" to "\"color\":\"magenta\"",
            "\"color\":\"blue\"" to "\"color\":\"magenta\"",
        )
    for ((from, to) in cases) {
      assertRejected(SyncDecodeError.UpdateRequired, bytes.edited(from, to))
    }
  }

  @Test
  fun flagsOtherThanZeroAndOneAreInvalid() {
    val bytes = changeBytes()
    assertRejected(SyncDecodeError.InvalidValue, bytes.edited("\"oculta\":1", "\"oculta\":2"))
    assertRejected(
        SyncDecodeError.InvalidValue,
        bytes.edited("\"archivada\":1", "\"archivada\":-1"),
    )
    assertRejected(SyncDecodeError.Malformed, bytes.edited("\"oculta\":1", "\"oculta\":true"))
  }

  @Test
  fun amountsMustBeJsonIntegers() {
    val bytes = changeBytes()
    for (bad in listOf("1500.0", "1.5e3", "\"1500\"", "true", "null")) {
      assertRejected(
          SyncDecodeError.Malformed,
          bytes.edited("\"monto_minor\":1500", "\"monto_minor\":$bad"),
      )
    }
  }

  @Test
  fun columnsViolatingTheSchemaChecksAreInvalid() {
    val bytes = changeBytes()
    assertRejected(
        SyncDecodeError.InvalidValue,
        bytes.edited("\"dia_corte\":15", "\"dia_corte\":32"),
    )
    assertRejected(
        SyncDecodeError.InvalidValue,
        bytes.edited("\"dia_corte\":15", "\"dia_corte\":0"),
    )
    assertRejected(
        SyncDecodeError.InvalidValue,
        bytes.edited("\"monto_origen_minor\":10000", "\"monto_origen_minor\":0"),
    )
    assertRejected(
        SyncDecodeError.InvalidValue,
        bytes.edited("\"monto_minor\":800000", "\"monto_minor\":-5"),
    )
    assertRejected(
        SyncDecodeError.InvalidValue,
        bytes.edited("\"monto_minor\":90000", "\"monto_minor\":0"),
    )
    assertRejected(
        SyncDecodeError.InvalidValue,
        bytes.edited("\"cuenta_destino_id\":\"cue-usd\"", "\"cuenta_destino_id\":\"cue-cop\""),
    )
    assertRejected(SyncDecodeError.InvalidValue, bytes.edited("\"id\":1,", "\"id\":2,"))
  }

  @Test
  fun missingNullAndUnexpectedColumnsAreMalformed() {
    val bytes = changeBytes()
    assertRejected(SyncDecodeError.Malformed, bytes.edited("\"nombre\":\"Cuenta cue-cop\",", ""))
    assertRejected(
        SyncDecodeError.Malformed,
        bytes.edited("\"nombre\":\"Cuenta cue-cop\"", "\"nombre\":null"),
    )
    assertRejected(
        SyncDecodeError.Malformed,
        bytes.edited("\"nombre\":\"Cuenta cue-cop\"", "\"nombre\":\"x\",\"extra\":1"),
    )
    assertRejected(SyncDecodeError.Malformed, bytes.edited("\"children\":[]", "\"children\":{}"))
    assertRejected(
        SyncDecodeError.Malformed,
        bytes.edited("\"table\":\"cuenta\"", "\"table\":\"cuenta\",\"x\":1"),
    )
    assertRejected(
        SyncDecodeError.Malformed,
        bytes.edited("\"table\":\"cuenta\"", "\"table\":\"viaje\""),
    )
    assertRejected(
        SyncDecodeError.Malformed,
        bytes.edited("\"table\":\"cuenta\"", "\"table\":\"movimiento_etiqueta\""),
    )
  }

  @Test
  fun malformedStampsAreRejected() {
    val bytes = changeBytes()
    val stamp = stamp(1)
    assertRejected(
        SyncDecodeError.InvalidStamp,
        bytes.edited("\"updated_at\":\"$stamp\"", "\"updated_at\":\"yesterday\""),
    )
    assertRejected(
        SyncDecodeError.InvalidStamp,
        bytes.edited("\"updated_at\":\"$stamp\"", "\"updated_at\":\"${stamp.uppercase()}\""),
    )
    assertRejected(
        SyncDecodeError.InvalidStamp,
        bytes.edited(
            "\"deleted_at\":\"${stamp(2, 3)}\"",
            "\"deleted_at\":\"2026-01-01T00:00:00Z\"",
        ),
    )
  }

  @Test
  fun malformedDatesAreRejected() {
    val bytes = changeBytes()
    assertRejected(
        SyncDecodeError.InvalidDate,
        bytes.edited("\"fecha\":\"2026-01-15\"", "\"fecha\":\"15/01/2026\""),
    )
    assertRejected(
        SyncDecodeError.InvalidDate,
        bytes.edited("\"fecha\":\"2026-01-15\"", "\"fecha\":\"2026-02-31\""),
    )
    assertRejected(
        SyncDecodeError.InvalidDate,
        bytes.edited("\"created_at\":\"2026-01-01T10:00:00.5Z\"", "\"created_at\":\"ayer\""),
    )
    assertRejected(
        SyncDecodeError.InvalidDate,
        bytes.edited("\"proxima_fecha\":\"2026-02-05\"", "\"proxima_fecha\":\"\""),
    )
    assertRejected(
        SyncDecodeError.InvalidDate,
        bytes.edited(
            "\"createdAt\":\"2026-03-01T12:30:45.123456789Z\"",
            "\"createdAt\":\"mañana\"",
        ),
    )
  }

  @Test
  fun aBaseHashMustMatchItsContent() {
    val bytes = baseBytes()
    assertRejected(
        SyncDecodeError.ContentHashMismatch,
        bytes.edited("\"descripcion\":\"con Ana\"", "\"descripcion\":\"con Eva\""),
    )
  }

  @Test
  fun aTamperedHashIsCaughtAtEncodeTime() {
    val result = codec.encode(baseEnvelope(contentHash = "f".repeat(64)))
    assertEquals(SyncEncodeResult.NotRestorable(SyncDecodeError.ContentHashMismatch), result)
  }

  @Test
  fun baseAndChangeFieldsMustMatchTheKind() {
    assertRejected(
        SyncDecodeError.Malformed,
        changeBytes().edited("\"counts\"", "\"manifest\":[\"file-a\"],\"counts\""),
    )
    assertRejected(
        SyncDecodeError.Malformed,
        baseBytes().edited("\"manifest\":[\"file-a\",\"file-b\"],", ""),
    )
    assertRejected(
        SyncDecodeError.Malformed,
        baseBytes().edited("\"kind\":\"base\"", "\"kind\":\"snapshot\""),
    )
  }

  @Test
  fun encodeRefusesDataThatCannotBeRestored() {
    val broken =
        fixtureAggregates().map {
          if (it.key.id == "mov-1") SyncAggregate.of(movimiento("mov-1", tipo = "AHORRO")) else it
        }
    assertEquals(
        SyncEncodeResult.NotRestorable(SyncDecodeError.UpdateRequired),
        codec.encode(changeEnvelope(broken)),
    )
  }

  @Test
  fun encodeRefusesTextThatWouldNotSurviveUtf8() {
    val lone =
        fixtureAggregates().map {
          if (it.key.id == "mov-1") SyncAggregate.of(movimiento("mov-1", descripcion = "x\uD800y"))
          else it
        }
    assertIs<SyncEncodeResult.NotRestorable>(codec.encode(changeEnvelope(lone)))
  }

  @Test
  fun aLargeDatasetStreamsThroughAndStaysUnderTheCap() {
    val many =
        (0 until 5_000).map {
          SyncAggregate.of(
              movimiento("mov-${it.toString().padStart(5, '0')}", montoMinor = it * 137L)
          )
        }
    val envelope = baseEnvelope(many)
    val result = encoded(envelope)
    assertTrue(result.bytes.size < SyncCodec.DEFAULT_MAX_BYTES)
    assertEquals(
        envelope,
        assertIs<SyncDecodeResult.Decoded>(codec.decode(result.bytes, expectation)).envelope,
    )
  }

  @Test
  fun anEnvelopeRejectsUnsortedAggregatesAndOversizedSupersedes() {
    val sorted = fixtureAggregates()
    assertFailsWith<IllegalArgumentException> { changeEnvelope(sorted.reversed()) }
    assertFailsWith<IllegalArgumentException> {
      SyncBaseInfo(emptyList(), List(9) { "base-$it" }, "a".repeat(64))
    }
    assertFailsWith<IllegalArgumentException> {
      SyncBaseInfo(listOf("a", "a"), emptyList(), "a".repeat(64))
    }
    assertFailsWith<IllegalArgumentException> { SyncBaseInfo(emptyList(), emptyList(), "short") }
  }
}
