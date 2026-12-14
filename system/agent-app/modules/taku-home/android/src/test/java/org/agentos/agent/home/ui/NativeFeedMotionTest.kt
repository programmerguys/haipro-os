package org.agentos.agent.home.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class NativeFeedMotionTest {
  private val metric = FeedMetric("weather", "temperature")

  @Test fun directionComparesFiniteNumbersRatherThanStrings() {
    assertEquals(1, metric.direction(metric, "9 分钟", "10分钟"))
    assertEquals(-1, metric.direction(metric, "+2.1 °C", "-1°C"))
    assertEquals(1, metric.direction(metric, "8.9%", "9%"))
    assertEquals(-1, metric.direction(metric, "78 步", "2步"))
    assertEquals(0, metric.direction(metric, "1.00", "1"))
    assertEquals(0, metric.direction(metric, "-0", "0"))
  }

  @Test fun bareNumbersNeedAnExplicitStableQuantity() {
    val count = FeedMetric("inventory", "count", "count")
    assertEquals(1, count.direction(count, "9", "10"))
    assertEquals(-1, count.direction(count, "10箱", "9箱"))
    assertEquals(0, count.direction(count, "15号", "25号"))
    assertEquals(0, count.direction(count, "10箱", "11件"))
    assertEquals(0, count.direction(count.copy(quantityId = "other"), "10", "12"))
    assertEquals(0, count.direction(count.copy(quantityId = null), "10", "12"))
    assertEquals(0, metric.direction(metric, "15", "25"))
    assertEquals(0, metric.direction(metric, "15号", "25号"))
    assertEquals(0, metric.direction(metric, "15A", "25A"))
  }

  @Test fun changesOfMeaningDoNotSuggestANumericTrend() {
    assertEquals(0, metric.direction(null, "10", "20"))
    assertEquals(0, metric.direction(FeedMetric("calendar", "temperature"), "20", "30"))
    assertEquals(0, metric.direction(FeedMetric("weather", "wind"), "8", "1"))
    assertEquals(0, metric.direction(metric, "10 km", "90 m"))
    assertEquals(0, metric.direction(metric, "1", "2%"))
    assertEquals(0, metric.direction(metric, "°C", "3°C"))
  }

  @Test fun mixedNumbersAndAmbiguousFormatsOnlyFade() {
    for ((before, after) in listOf(
      "12:15" to "12:20", "12-18" to "13-19", "3 / 5" to "4 / 5",
      "1,234" to "2,345", "9e9" to "1e9", "A1" to "A2", "" to "1",
      "9".repeat(400) to "0", "1.2.3" to "1.2.4",
    )) {
      assertEquals("$before → $after", 0, metric.direction(metric, before, after))
    }
  }
}
