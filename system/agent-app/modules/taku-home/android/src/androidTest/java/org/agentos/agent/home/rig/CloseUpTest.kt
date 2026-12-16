package org.agentos.agent.home.rig

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.core.graphics.createBitmap
import io.github.colonelpanic8.freefall.control.ScreenPoint
import io.github.colonelpanic8.freefall.skydive.ModelView
import kotlinx.coroutines.runBlocking
import org.agentos.agent.home.assistant.HaiProScreenService
import org.agentos.agent.home.rig.RigActivity.Page
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import java.io.File

/** The picture the model receives while it looks closely at something, saved for a person to judge. */
internal class CloseUpTest {
  @get:Rule val rig = TakuLiveRig()

  private fun view(at: ScreenPoint, note: String?, name: String) = runBlocking {
    val region = ModelView.region(rig.display, at)
    Thread.sleep(500)
    rig.main { HaiProScreenService.transport() }.capture(region).use { frame ->
      val close = checkNotNull(frame.closeUp)
      assertEquals(region.width to region.height, close.width to close.height)
      val image = createBitmap(frame.bitmap.width, frame.bitmap.height)
      val canvas = Canvas(image)
      canvas.drawBitmap(frame.bitmap, 0f, 0f, null)
      ModelView(rig.display).draw(canvas, at to close, note)
      File(checkNotNull(rig.activity.getExternalFilesDir("rig")), "closeup-$name.png").outputStream()
        .use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
      assertFalse("The close-up must not cover what it shows", image.getPixel(at.x, at.y) != frame.bitmap.getPixel(at.x, at.y))
    }
  }

  @Test fun theEnlargedAreaIsReadableAndLeavesItsSourceVisible() {
    rig.show(Page.LIST)
    val (width, height) = rig.display.width to rig.display.height
    view(ScreenPoint(100, height / 4), null, "top")
    view(ScreenPoint(100, height * 3 / 4), "Not done: no text field is focused, tap one first.", "bottom-note")
    view(ScreenPoint(width - 1, 0), "Not done: the screen changed, look at the next frame first.", "corner-note")
  }
}
