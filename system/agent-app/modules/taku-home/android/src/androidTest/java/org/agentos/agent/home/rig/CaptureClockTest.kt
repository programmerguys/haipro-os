package org.agentos.agent.home.rig

import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.agentos.agent.live.skydive.CaptureClock
import org.agentos.agent.live.skydive.ScreenWebRtcFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.JavaI420Buffer
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsReport
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SoftwareVideoDecoderFactory
import org.webrtc.SoftwareVideoEncoderFactory
import org.webrtc.VideoFrame
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * What [CaptureClock] says about WebRTC is true: the time it sends with the pictures does not follow the phone's clock.
 * Two connections in this process send to each other. The emulator cannot sleep, so its clock is moved instead, which is
 * the same to a timer that only counts.
 */
internal class CaptureClockTest {
  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private fun shell(command: String) =
    ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes().decodeToString() }

  private open class Sdp(private val done: CompletableFuture<SessionDescription?>) : SdpObserver {
    override fun onCreateSuccess(description: SessionDescription) { done.complete(description) }
    override fun onSetSuccess() { done.complete(null) }
    override fun onCreateFailure(error: String?) { done.completeExceptionally(IllegalStateException(error)) }
    override fun onSetFailure(error: String?) { done.completeExceptionally(IllegalStateException(error)) }
  }

  private fun sdp(start: (SdpObserver) -> Unit) = CompletableFuture<SessionDescription?>().also { start(Sdp(it)) }.get(10, TimeUnit.SECONDS)

  private class Side : PeerConnection.Observer {
    lateinit var other: () -> PeerConnection
    override fun onIceCandidate(candidate: IceCandidate) { other().addIceCandidate(candidate) }
    override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
    override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
    override fun onAddStream(stream: MediaStream) = Unit
    override fun onRemoveStream(stream: MediaStream) = Unit
    override fun onDataChannel(channel: DataChannel) = Unit
    override fun onRenegotiationNeeded() = Unit
  }

  /** How far the time in the sender's last report is behind the phone's clock. */
  private fun behind(receiver: PeerConnection): Long? {
    val stats = CompletableFuture<RTCStatsReport>()
    receiver.getStats { stats.complete(it) }
    val sent = stats.get(5, TimeUnit.SECONDS).statsMap.values.firstOrNull { it.type == "remote-outbound-rtp" }?.members?.get("remoteTimestamp") as? Number
    return sent?.let { System.currentTimeMillis() - it.toLong() }
  }

  @Test fun webRtcLooksAtTheClockOnce() {
    ScreenWebRtcFactory(instrumentation.targetContext).load()
    val factory = PeerConnectionFactory.builder().setVideoEncoderFactory(SoftwareVideoEncoderFactory()).setVideoDecoderFactory(SoftwareVideoDecoderFactory())
      .createPeerConnectionFactory()
    CaptureClock.shared.connecting()
    val before = CaptureClock.shared.behind()
    val (a, b) = Side() to Side()
    val from = checkNotNull(factory.createPeerConnection(PeerConnection.RTCConfiguration(emptyList()), a))
    val to = checkNotNull(factory.createPeerConnection(PeerConnection.RTCConfiguration(emptyList()), b))
    a.other = { to }
    b.other = { from }
    val source = factory.createVideoSource(true)
    val track = factory.createVideoTrack("clock", source)
    from.addTrack(track)
    val offer = checkNotNull(sdp { from.createOffer(it, MediaConstraints()) })
    sdp { from.setLocalDescription(it, offer) }
    sdp { to.setRemoteDescription(it, offer) }
    val answer = checkNotNull(sdp { to.createAnswer(it, MediaConstraints()) })
    sdp { to.setLocalDescription(it, answer) }
    sdp { from.setRemoteDescription(it, answer) }
    source.capturerObserver.onCapturerStarted(true)

    fun settled(wanted: Long): Long {
      val end = System.nanoTime() + 20_000_000_000
      var seen: Long? = null
      while (System.nanoTime() < end) {
        val frame = VideoFrame(JavaI420Buffer.allocate(320, 240), 0, System.nanoTime())
        source.capturerObserver.onFrameCaptured(frame)
        frame.release()
        Thread.sleep(50)
        seen = behind(to) ?: continue
        if (abs(seen - wanted) < REPORT_MS) return seen
      }
      throw AssertionError("wanted $wanted, the last report was $seen ms behind")
    }
    val automatic = shell("settings get global auto_time").trim()
    var moved = 0L
    try {
      Log.i("CaptureClock", "before: ${settled(before)} ms behind, we say $before")
      shell("settings put global auto_time 0")
      for (step in listOf(STEP_MS, -2 * STEP_MS)) {
        shell("cmd alarm set-time ${System.currentTimeMillis() + step}")
        moved += step
        val ours = CaptureClock.shared.behind() - before
        assertTrue("the clock did not move: $ours", abs(ours - moved) < 2_000)
        Log.i("CaptureClock", "moved by $moved: ${settled(before + moved)} ms behind, we say ${before + ours}")
      }
    } finally {
      shell("cmd alarm set-time ${System.currentTimeMillis() - moved}")
      shell("settings put global auto_time $automatic")
      source.capturerObserver.onCapturerStopped()
      from.dispose()
      to.dispose()
      track.dispose()
      source.dispose()
    }
    assertEquals("and back", before.toDouble(), CaptureClock.shared.behind().toDouble(), 2_000.0)
  }

  private companion object {
    const val STEP_MS = 3_600_000L

    /** The sender reports about once a second. */
    const val REPORT_MS = 5_000L
  }
}
