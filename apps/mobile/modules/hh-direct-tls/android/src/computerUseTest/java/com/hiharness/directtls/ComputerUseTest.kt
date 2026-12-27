package com.hiharness.directtls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ComputerUseTest {
  @Test
  fun usesOnlyTheSecureRuntimeOriginAndFixedDevicePath() {
    assertEquals("wss://127.0.0.1:9443/v1/devices/executor", deviceSocketUrl("https://127.0.0.1:9443/"))
    for (invalid in listOf("http://127.0.0.1", "https://user@host", "https://host/x", "https://host?x"))
      assertThrows(IllegalArgumentException::class.java) { deviceSocketUrl(invalid) }
  }

  @Test
  fun acceptsOnlyTheExposedWindowActionsAndFields() {
    val window = setOf("type", "appId", "windowId")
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
