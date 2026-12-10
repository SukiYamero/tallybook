package com.kurobello.tallybook.core.ui.resources

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every locale declares the same keys, and every key is read by production code: a copy left behind
 * by a removed screen would otherwise ship, and be translated, for nothing.
 */
class ResourceKeysHostTest {
  private val resources = File("src/commonMain/composeResources")
  private val locales = listOf("values", "values-en", "values-es-rAR", "values-pt-rBR")

  @Test
  fun `every locale declares the same keys`() {
    val base = keysOf("values")

    locales.drop(1).forEach { locale ->
      val keys = keysOf(locale)
      assertEquals(emptySet(), base - keys, "Missing from $locale")
      assertEquals(emptySet(), keys - base, "Only in $locale")
    }
  }

  @Test
  fun `every key is referenced from production code`() {
    val referenced =
        listOf("commonMain", "androidMain", "iosMain")
            .flatMap { File("src/$it/kotlin").walkTopDown().filter { f -> f.extension == "kt" } }
            .flatMap { REFERENCE.findAll(it.readText()).map { match -> match.groupValues[1] } }
            .toSet()

    assertTrue(referenced.isNotEmpty(), "No resource reference found: the scan is looking nowhere")
    assertEquals(emptySet(), keysOf("values") - referenced, "Unreferenced keys")
  }

  private fun keysOf(locale: String): Set<String> =
      File(resources, locale)
          .listFiles { file -> file.extension == "xml" }
          .orEmpty()
          .flatMap { DECLARATION.findAll(it.readText()).map { match -> match.groupValues[1] } }
          .toSet()

  private companion object {
    val DECLARATION = Regex("""<(?:string|plurals|string-array)\s+name="([^"]+)"""")
    val REFERENCE = Regex("""Res\.(?:string|plurals|array)\.(\w+)""")
  }
}
