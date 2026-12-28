package com.hiharness.computeruse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ComputerUseTest {
  @Test
  fun acceptsOnlyTheExposedWindowActionsAndFields() {
    val window = setOf("type", "appId", "windowId")
    assertEquals(true, validAction("status", setOf("type")))
    assertEquals(false, validAction("status", window))
    assertEquals(true, validAction("release", setOf("type")))
    assertEquals(true, validAction("observe", window))
    assertEquals(true, validAction("click", window + setOf("x", "y")))
    assertEquals(false, validAction("click", window))
    assertEquals(false, validAction("key", window + setOf("key", "modifiers")))
    assertEquals(false, validAction("observe", window + "outputPath"))
    assertEquals(false, validAction("unknown", window))
  }

  @Test
  fun limitsGestureCoordinatesToWindowPixels() {
    assertEquals(0, coordinate(0, 100))
    assertEquals(99, coordinate(99.9, 100))
    for (invalid in listOf(-0.1, 100, 100.5, Double.NaN, Double.POSITIVE_INFINITY))
      assertThrows(IllegalArgumentException::class.java) { coordinate(invalid, 100) }
  }
}
