package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.simulation.isolatedCopy
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import org.koin.core.KoinApplication
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.koinApplication
import org.koin.dsl.module

private class Singleton

private class Scoped

private val scopeQualifier = named("isolation-test-scope")

private val sharedModule = module {
  single { Singleton() }
  scope(scopeQualifier) { scoped { Scoped() } }
}

/**
 * Koin keeps `single` and `scoped` instances in the definitions of a [Module], so test fixtures
 * must boot every simulated device or restart from an isolated copy. These tests pin both sides:
 * the copy isolates, and the raw module value still leaks.
 */
class KoinIsolationTest {
  private val applications = mutableListOf<KoinApplication>()

  @AfterTest
  fun tearDown() {
    applications.forEach(KoinApplication::close)
  }

  @Test
  fun `isolated copies of one module give each app its own singleton and scoped instance`() {
    val first = start(sharedModule.isolatedCopy())
    val second = start(sharedModule.isolatedCopy())

    assertNotSame(first.singleton(), second.singleton())
    assertNotSame(first.scoped(SCOPE_ID), second.scoped(SCOPE_ID))
  }

  @Test
  fun `the raw module value shares its singleton and same-id scoped instance across live apps`() {
    val first = start(sharedModule)
    val second = start(sharedModule)

    assertSame(first.singleton(), second.singleton())
    assertSame(first.scoped(SCOPE_ID), second.scoped(SCOPE_ID))
  }

  private fun start(module: Module): KoinApplication =
      koinApplication { modules(module) }.also(applications::add)

  private fun KoinApplication.singleton(): Singleton = koin.get()

  private fun KoinApplication.scoped(id: String): Scoped =
      koin.getOrCreateScope(id, scopeQualifier).get()

  private companion object {
    const val SCOPE_ID = "dataset-shared-0"
  }
}
