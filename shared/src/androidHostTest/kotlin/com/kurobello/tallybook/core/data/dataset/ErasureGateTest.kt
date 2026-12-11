package com.kurobello.tallybook.core.data.dataset

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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

    val first = assertNotNull(gate.tryHold("a"))
    assertNull(gate.tryHold("a"))
    assertNotNull(gate.tryHold("b"))
    gate.release(first)

    assertNotNull(gate.tryHold("a"))
  }

  @Test
  fun `a hold is lifted only by its owner`() {
    val gate = ErasureGate()
    val reaction = gate.hold("a")
    val erase = gate.hold("a")

    gate.release(erase)

    assertTrue(gate.isHeld("a"), "the erase lifted the reaction's hold")

    gate.release(reaction)

    assertFalse(gate.isHeld("a"))
  }

  @Test
  fun `a hold released twice changes nothing for the holds that came after it`() {
    val gate = ErasureGate()
    val first = gate.hold("a")
    gate.release(first)
    val second = checkNotNull(gate.tryHold("a"))

    gate.release(first)

    assertTrue(gate.isHeld("a"), "a spent hold lifted a later one")

    gate.release(second)
    gate.release(second)

    assertFalse(gate.isHeld("a"))
  }

  @Test
  fun `a hold on one subject never touches another`() {
    val gate = ErasureGate()
    val a = gate.hold("a")
    gate.hold("b")

    gate.release(a)

    assertFalse(gate.isHeld("a"))
    assertTrue(gate.isHeld("b"))
  }

  @Test
  fun `releasing a subject lifts every hold on it for the clear of its record`() {
    val gate = ErasureGate()
    gate.hold("a")
    gate.hold("a")
    gate.hold("b")

    gate.release("a")

    assertFalse(gate.isHeld("a"))
    assertTrue(gate.isHeld("b"))
  }

  @Test
  fun `exactly one of many concurrent holders gets a subject`() = runBlocking {
    repeat(ROUNDS) { round ->
      val gate = ErasureGate()
      val subject = "subject-$round"

      val winners =
          List(CONTENDERS) { async(Dispatchers.Default) { gate.tryHold(subject) } }
              .awaitAll()
              .count { it != null }

      assertEquals(1, winners, "round $round")
      assertTrue(gate.isHeld(subject))
    }
  }
}
