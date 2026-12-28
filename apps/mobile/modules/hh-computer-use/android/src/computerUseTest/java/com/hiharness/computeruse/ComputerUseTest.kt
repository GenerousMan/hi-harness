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
    val point = window + setOf("x", "y")
    val path = window + setOf("fromX", "fromY", "toX", "toY")
    assertEquals(true, validAction("double_click", point))
    assertEquals(false, validAction("double_click", point + "durationMs"))
    assertEquals(true, validAction("long_press", point))
    assertEquals(true, validAction("long_press", point + "durationMs"))
    assertEquals(true, validAction("swipe", path))
    assertEquals(false, validAction("swipe", path + "durationMs"))
    assertEquals(true, validAction("drag", path))
    assertEquals(true, validAction("drag", path + "durationMs"))
    assertEquals(false, validAction("drag", path - "toY"))
    assertEquals(false, validAction("key", window + setOf("key", "modifiers")))
    assertEquals(false, validAction("observe", window + "outputPath"))
    assertEquals(false, validAction("unknown", window))
  }

  @Test
  fun limitsGestureDurationsToWholeMilliseconds() {
    assertEquals(100L, gestureDuration(100, 100))
    assertEquals(2000L, gestureDuration(2000.0, 500))
    for (invalid in listOf(499, 500.5, 2001, Double.NaN))
      assertThrows(IllegalArgumentException::class.java) { gestureDuration(invalid, 500) }
  }

  @Test
  fun limitsGestureCoordinatesToWindowPixels() {
    assertEquals(0, coordinate(0, 100))
    assertEquals(99, coordinate(99.9, 100))
    for (invalid in listOf(-0.1, 100, 100.5, Double.NaN, Double.POSITIVE_INFINITY))
      assertThrows(IllegalArgumentException::class.java) { coordinate(invalid, 100) }
  }
}
