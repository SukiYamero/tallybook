package com.kurobello.tallybook.core.ui.resources

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OnboardingStringsHostTest {

  // Compose resources fall back to the default locale, so a missing key would still resolve.
  @Test
  fun everyLocaleDeclaresExactlyTheDefaultKeys() {
    val defaultKeys = resourceKeys("values")
    LOCALE_FOLDERS.forEach { folder -> assertEquals(defaultKeys, resourceKeys(folder), folder) }
  }

  @Test
  fun theConvergingStatusesHaveTheirLineInEveryLocale() {
    (listOf("values") + LOCALE_FOLDERS).forEach { folder ->
      val keys = resourceKeys(folder)
      assertTrue("profile_backup_converging" in keys, folder)
      assertTrue("profile_backup_convergence_blocked" in keys, folder)
    }
  }

  private fun resourceKeys(folder: String): Set<String> =
      RESOURCE_NAME.findAll(File(RESOURCES_DIR, "$folder/onboarding_strings.xml").readText())
          .map { it.groupValues[1] }
          .toSet()

  private companion object {
    const val RESOURCES_DIR = "src/commonMain/composeResources"
    val LOCALE_FOLDERS = listOf("values-en", "values-es-rAR", "values-pt-rBR")
    val RESOURCE_NAME = Regex("""<(?:string|plurals|string-array) name="([^"]+)"""")
  }
}
