package com.kurobello.tallybook.core.data.dataset

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking

private const val CONTENDERS = 8
private const val ROUNDS = 2_000

class ErasureGateTest {
  @Test
  fun `a held subject is not taken again and a released one is`() {
    val gate = ErasureGate()

    assertTrue(gate.tryHold("a"))
    assertFalse(gate.tryHold("a"))
    assertTrue(gate.tryHold("b"))
    gate.release("a")

    assertTrue(gate.tryHold("a"))
  }

  @Test
  fun `exactly one of many concurrent holders gets a subject`() = runBlocking {
    repeat(ROUNDS) { round ->
      val gate = ErasureGate()
      val subject = "subject-$round"

      val winners =
          List(CONTENDERS) { async(Dispatchers.Default) { gate.tryHold(subject) } }
              .awaitAll()
              .count { it }

      assertEquals(1, winners, "round $round")
      assertTrue(gate.isHeld(subject))
    }
  }
}
