package org.agentos.agent.home.rig

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.agentos.agent.live.TakuLiveHost
import org.agentos.agent.live.control.ScreenPoint
import org.agentos.agent.live.data.LiveSettings
import org.agentos.agent.live.recording.FilmConsent
import org.agentos.agent.live.recording.RecordingState
import org.agentos.agent.live.recording.SessionRecorder
import org.agentos.agent.live.skydive.InkPoint
import org.agentos.agent.live.skydive.InputVisual
import org.agentos.agent.live.skydive.SkydiveInk
import org.agentos.agent.live.skydive.SoundTap
import org.agentos.agent.live.skydive.overlay.SkydiveInkOverlay
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.locks.LockSupport
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Films the emulator for real. Nothing plays and no microphone opens: the sound comes from the test, through the same tap
 * as the session's microphone. run.sh collects the film, so that other tools can judge it.
 *
 * Not covered: the user's answer to Android's question, which an app op gives here, and LiveService.film(), because that
 * service ends itself without a session. [RigProjectionService] stands in for it.
 */
internal class SessionRecorderTest {
  @get:Rule val rig = TakuLiveRig()
  private val context = InstrumentationRegistry.getInstrumentation().targetContext
  private val states = CopyOnWriteArrayList<RecordingState>()

  @After fun askAgain() {
    context.stopService(Intent(context, RigProjectionService::class.java))
    rig.shell("appops set ${context.packageName} PROJECT_MEDIA default")
  }

  private fun start(tap: SoundTap?): SessionRecorder {
    rig.shell("appops set ${context.packageName} PROJECT_MEDIA allow")
    val consent = checkNotNull(runBlocking { withContext(Dispatchers.Main) { FilmConsent.ask(context) } }) { "Android did not allow the film" }
    RigProjectionService.began = null
    context.startForegroundService(Intent(context, RigProjectionService::class.java))
    rig.until("the foreground service") { RigProjectionService.began != null }
    checkNotNull(RigProjectionService.began).getOrThrow()
    rig.until("the session to share again") { runCatching { rig.service() }.isSuccess }
    return SessionRecorder.start(context, tap, consent) { states.add(it) }.also {
      rig.until("the film to begin", 10_000) { states.isNotEmpty() }
      assertTrue("$states", states.last() is RecordingState.Running)
    }
  }

  private fun saved(): File {
    rig.until("the film to be saved", 10_000) { states.last() !is RecordingState.Running && states.last() != RecordingState.Saving }
    val saved = states.last() as? RecordingState.Saved ?: throw AssertionError("$states")
    return File(Environment.getExternalStorageDirectory(), saved.path)
  }

  private fun pending(): Int {
    val query = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY) }
    return context.contentResolver.query(VIDEOS, arrayOf(MediaStore.Video.Media._ID), query, null)!!.use { it.count }
  }

  private fun tracks(film: File): Map<String, MediaFormat> {
    val extractor = MediaExtractor().apply { setDataSource(film.path) }
    return (0 until extractor.trackCount).map(extractor::getTrackFormat).associateBy { it.getString(MediaFormat.KEY_MIME)!! }.also { extractor.release() }
  }

  private fun remove(film: File) = context.contentResolver.delete(VIDEOS, "${MediaStore.Video.Media.DISPLAY_NAME}=?", arrayOf(film.name))

  /** Every second the screen turns white for 200 ms and the microphone hears a tone for as long. The film has to agree. */
  @Test fun pictureAndSoundStayInStep() {
    val tap = SoundTap(16_000).apply { open = true }
    val light = rig.main {
      View(rig.activity).apply {
        setBackgroundColor(Color.WHITE)
        visibility = View.INVISIBLE
        (rig.activity.window.decorView as ViewGroup).addView(this, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
      }
    }
    val recorder = start(tap)
    val began = System.nanoTime()
    val block = ByteBuffer.allocate(640 * 2).order(ByteOrder.LITTLE_ENDIAN)
    repeat(SECONDS * 25) { i ->
      val on = i % 25 < 5
      if (i % 25 == 0 || i % 25 == 5) light.post { light.visibility = if (on) View.VISIBLE else View.INVISIBLE }
      repeat(640) { block.putShort(2 * it, if (on) (9_000 * sin(2 * PI * 1_000 * it / 16_000)).toInt().toShort() else 0) }
      LockSupport.parkNanos(began + (i + 1) * 40_000_000L - System.nanoTime())
      tap.sink?.invoke(block, block.limit())
    }
    recorder.stop(keep = true)
    val film = saved()
    assertEquals(listOf("Running", "Saving", "Saved"), states.map { it::class.simpleName })
    val tracks = tracks(film)
    assertEquals(setOf("video/avc", "audio/mp4a-latm"), tracks.keys)
    val lengths = tracks.values.map { it.getLong(MediaFormat.KEY_DURATION) / 1_000 }
    assertTrue("$lengths", lengths.all { abs(it - SECONDS * 1_000) < 1_000 } && abs(lengths[0] - lengths[1]) < 300)
    assertTrue(film.name, Regex("taku_live_\\d{8}_\\d{6}\\.mp4").matches(film.name))
    film.copyTo(File(checkNotNull(context.getExternalFilesDir("rig")), "in-step.mp4"), overwrite = true)
    assertEquals(1, remove(film))
    assertEquals(0, pending())
  }

  /** With the local model another process has the microphone. The marks are there for a person to see in the film. */
  @Test fun withoutAMicrophoneTheFilmIsSilentButWhole() {
    val recorder = start(null)
    val overlay = rig.main { SkydiveInkOverlay(rig.service(), rig.display) }
    try {
      fun at(x: Double, y: Double) = InkPoint((x * rig.display.width).toFloat(), (y * rig.display.height).toFloat())
      rig.main {
        overlay.apply(SkydiveInk.Mark(listOf(at(0.1, 0.4), at(0.9, 0.4), at(0.9, 0.5), at(0.1, 0.5), at(0.1, 0.4)), 5f, "primary"))
        overlay.apply(SkydiveInk.Mark(listOf(at(0.3, 0.55)), 26f, "primary", "录屏里看得见标注"))
      }
      repeat(6) {
        Thread.sleep(400)
        rig.main { overlay.showInput(InputVisual.Tap(ScreenPoint(rig.display.screenWidth / 2, rig.display.screenHeight * 3 / 4))) }
      }
    } finally {
      rig.main { overlay.close() }
    }
    recorder.stop(keep = true)
    val film = saved()
    assertEquals(setOf("video/avc", "audio/mp4a-latm"), tracks(film).keys)
    film.copyTo(File(checkNotNull(context.getExternalFilesDir("rig")), "silent.mp4"), overwrite = true)
    remove(film)
  }

  @Test fun aSessionThatNeverBeganLeavesNothing() {
    val recorder = start(SoundTap(48_000))
    Thread.sleep(500)
    recorder.stop(keep = false)
    rig.until("the film to be dropped") { states.last() == RecordingState.Off }
    assertEquals(0, pending())
  }

  @Test fun theSwitchIsOffUntilTheUserTurnsItOnAndIsRemembered() {
    val settings = TakuLiveHost.get(context).settings
    assertFalse(settings.current.recordSession)
    try {
      settings.setRecordSessionByUser(true)
      assertTrue(LiveSettings(context).current.recordSession)
    } finally {
      settings.setRecordSessionByUser(false)
    }
    assertFalse(LiveSettings(context).current.recordSession)
  }

  private companion object {
    const val SECONDS = 12
    val VIDEOS: Uri = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
  }
}

/** Android films only for an app with such a service in the foreground. */
internal class RigProjectionService : Service() {
  override fun onBind(intent: Intent?) = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    began = runCatching {
      getSystemService(NotificationManager::class.java)
        .createNotificationChannel(NotificationChannel(CHANNEL, "Taku Live rig", NotificationManager.IMPORTANCE_LOW))
      val notification = Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_menu_camera).build()
      startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    }
    return START_NOT_STICKY
  }

  companion object {
    private const val CHANNEL = "rig-film"

    @Volatile var began: Result<Unit>? = null
  }
}
