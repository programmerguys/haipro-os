package org.agentos.agent.home.panels

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class PinnedWidgetsStoreTest {
  private val sampleIcon = "......../..####../.#....#./.#.*..#./.#..*.#./.#....#./..####../........"

  @Test
  fun normalizeIconMatrixValidatesAndNormalizes() {
    assertEquals(sampleIcon, PinnedWidget.normalizeIconMatrix(sampleIcon))
    assertEquals(
      sampleIcon,
      PinnedWidget.normalizeIconMatrix(
        "........ | ..XXXX.. | .#....#. | .#.*..#. | .#..*.#. | .#....#. | ..####.. | ........",
      ),
    )
    assertNull(PinnedWidget.normalizeIconMatrix("......../..####.."))
    assertNull(PinnedWidget.normalizeIconMatrix("......../......../......../......../......../......../......../........"))
    assertNull(PinnedWidget.normalizeIconMatrix("......../..#Z##../.#....#./.#.*..#./.#..*.#./.#....#./..####../........"))
    assertNull(PinnedWidget.normalizeIconMatrix(null))
  }

  @Test
  fun jsonRoundTripPersistsIconMatrixAndFallsBackSafely() {
    val obj = JSONObject()
      .put("id", "pin-timer")
      .put("title", "番茄钟")
      .put("engine", "html")
      .put("iconMatrix", sampleIcon)
    val widget = PinnedWidget.fromJson(obj)!!
    assertEquals(sampleIcon, widget.iconMatrix)
    assertEquals(sampleIcon, widget.toJson().getString("iconMatrix"))
    assertEquals("html", widget.engine)
    assertEquals("html", widget.toJson().getString("engine"))

    val updatedWithInvalid = JSONObject()
      .put("id", "pin-timer")
      .put("title", "番茄钟")
      .put("iconMatrix", "invalid")
    val merged = PinnedWidget.fromJson(updatedWithInvalid, widget)!!
    assertEquals(sampleIcon, merged.iconMatrix)
    assertEquals("html", merged.engine)

    val withoutIcon = PinnedWidget.fromJson(JSONObject().put("id", "pin-plain").put("title", "普通卡"))!!
    assertNull(withoutIcon.iconMatrix)
    assertFalse(withoutIcon.toJson().has("iconMatrix"))
  }
}
