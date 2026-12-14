// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.regions

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.RequiresApi
import java.util.UUID

/** One pointer lease. No other presentation path receives this reference. Only the channel
 * worker evaluates. End, lease revocation and detach can close immediately on main. */
internal class RegionDragProcess(context: Context) {
  private val app = context.applicationContext
  private val fence = RegionDragFence()
  private var link: RegionDragLink? = null

  fun evaluate(key: RegionDragKey, source: String, input: String): String {
    check(Looper.myLooper() !== Looper.getMainLooper()) { "REGION_WORKER_REQUIRED" }
    check(Build.VERSION.SDK_INT >= 34) { "REGION_UNSUPPORTED" }
    try {
      val connection = synchronized(this) {
        if (fence.begin(key, source, SystemClock.elapsedRealtime())) {
          link?.close()
          link = RegionDragLink(app, RegionWire.program(source))
        }
        checkNotNull(link)
      }
      val result = RegionCall(connection.program, RegionWire.encode(input), connection).run(app)
      fence.finish()
      return result
    } catch (error: Exception) {
      close()
      throw error
    }
  }

  @Synchronized fun close() {
    fence.close()
    if (Build.VERSION.SDK_INT >= 34) link?.close()
    link = null
  }
}

/** A connection holds at most one call. No restart/rebind after an unexpected disconnect.
 * Only callback delivery and lifecycle changes use main. Warm IPC goes from worker to worker. */
@RequiresApi(34)
internal class RegionDragLink(private val app: Context, val program: ByteArray) : ServiceConnection {
  val peer = RegionPeer()
  private var bound = false // main only
  @Volatile private var closed = false
  private var remote: IBinder? = null
  private var current: RegionCall? = null

  fun submit(call: RegionCall) {
    val service = synchronized(this) {
      check(!closed && current == null) { "REGION_CANCELLED" }
      current = call
      remote
    }
    if (service != null) {
      call.send(service, SAMPLE)
      return
    }
    app.mainExecutor.execute {
      if (closed) return@execute
      bound = try {
        val instance = "preview" + UUID.randomUUID().toString().replace("-", "")
        app.bindIsolatedService(Intent(app, RegionProgramService::class.java),
          Context.BIND_AUTO_CREATE, instance, app.mainExecutor, this)
      } catch (_: RuntimeException) { false }
      if (!bound) close("REGION_BIND")
    }
  }

  @Synchronized fun release(call: RegionCall) {
    if (current === call) current = null
  }

  override fun onServiceConnected(name: ComponentName, service: IBinder) {
    val call = synchronized(this) {
      if (closed) return
      if (remote != null) null else {
        remote = service
        current
      }
    }
    if (call == null) close("REGION_CRASH") else call.send(service, BEGIN_DRAG)
  }

  fun close(reason: String = "REGION_CANCELLED") {
    val call = synchronized(this) {
      if (closed) return
      closed = true
      remote = null
      current.also { current = null }
    }
    call?.fail(reason)
    app.mainExecutor.execute {
      if (bound) {
        bound = false
        runCatching { app.unbindService(this) }
      }
    }
  }

  override fun onNullBinding(name: ComponentName) = close("REGION_BIND")
  override fun onBindingDied(name: ComponentName) = close("REGION_CRASH")
  override fun onServiceDisconnected(name: ComponentName) = close("REGION_CRASH")
}
