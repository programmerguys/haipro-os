// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.regions

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import androidx.annotation.RequiresApi
import com.facebook.soloader.nativeloader.NativeLoader
import com.facebook.soloader.nativeloader.SystemDelegate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

private const val RUN = IBinder.FIRST_CALL_TRANSACTION
private const val START = RUN + 1
private const val COMPLETE = RUN + 2
internal const val BEGIN_DRAG = RUN + 3
internal const val SAMPLE = RUN + 4
private const val EXECUTION_MS = 1500L
private const val TOTAL_MS = 3500L

internal object RegionWire {
  const val LIMIT = 65536

  fun encode(text: String): ByteArray {
    check(text.length in 1..LIMIT && Charsets.UTF_8.newEncoder().canEncode(text)) { "REGION_INPUT" }
    return text.toByteArray().also { check(it.size <= LIMIT) { "REGION_INPUT" } }
  }

  fun program(text: String): ByteArray {
    check(text.length <= LIMIT) { "REGION_INPUT" }
    return encode(text.trim().removeSuffix(";").trimEnd())
  }

  fun decode(bytes: ByteArray?): String? {
    if (bytes == null || bytes.size !in 1..LIMIT) return null
    return runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }.getOrNull()
  }
}

/**
 * Each ordinary call has a fresh Android isolated UID and fresh Hermes heap. No object from the
 * application is bound to the JS global. This class is internal to the verified region
 * loader: neither the caller nor the program receives a general Binder execution API.
 */
internal class RegionEvaluator(context: Context) {
  private val app = context.applicationContext

  fun evaluate(source: String, input: String): String {
    check(Looper.myLooper() !== Looper.getMainLooper()) { "REGION_WORKER_REQUIRED" }
    check(Build.VERSION.SDK_INT >= 34) { "REGION_UNSUPPORTED" }
    val call = RegionCall(RegionWire.program(source), RegionWire.encode(input))
    return call.run(app)
  }
}

/** A private, single-use return channel. Only one isolated sender can start and finish. */
@RequiresApi(34)
internal class RegionCall(private val source: ByteArray, private val input: ByteArray,
  private val preview: RegionDragLink? = null) :
  Binder(), ServiceConnection {
  private val done = CountDownLatch(1)
  private val deadline = SystemClock.elapsedRealtime() + TOTAL_MS
  private var started = -1L
  private var uid = -1
  private var pid = -1
  private var output: String? = null
  private var error = "REGION_UNAVAILABLE"

  @Synchronized private fun finish(reason: String, result: String? = null) {
    if (done.count > 0) {
      output = result
      error = reason
      done.countDown()
    }
  }

  fun fail(reason: String) { finish(reason) }

  fun run(context: Context): String {
    if (preview != null) {
      try {
        preview.submit(this)
        return awaitResult()
      } finally {
        preview.release(this)
      }
    }
    val name = "region" + UUID.randomUUID().toString().replace("-", "")
    val intent = Intent(context, RegionProgramService::class.java)
    val connected = try {
      context.bindIsolatedService(intent, Context.BIND_AUTO_CREATE, name, context.mainExecutor, this)
    } catch (_: RuntimeException) { false }
    check(connected) { "REGION_BIND" }
    return try { awaitResult() } finally { runCatching { context.unbindService(this) } }
  }

  private fun awaitResult(): String {
    try {
      if (!done.await((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L), TimeUnit.MILLISECONDS)) {
        finish("REGION_TIMEOUT")
      }
    } catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
      finish("REGION_CANCELLED")
    }
    return output ?: error(error)
  }

  override fun onServiceConnected(name: ComponentName, service: IBinder) = send(service, RUN)

  fun send(service: IBinder, code: Int) {
    if (done.count == 0L) return
    val parcel = Parcel.obtain()
    try {
      parcel.writeStrongBinder(this)
      if (code != SAMPLE) parcel.writeByteArray(source)
      parcel.writeByteArray(input)
      if (!service.transact(code, parcel, null, IBinder.FLAG_ONEWAY)) finish("REGION_SEND")
    } catch (_: Exception) {
      finish("REGION_SEND")
    } finally {
      parcel.recycle()
    }
  }

  @Synchronized override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
    val sender = getCallingUid()
    val process = getCallingPid()
    if (reply == null || done.count == 0L || !Process.isIsolatedUid(sender) || process <= 0) return false
    if (preview != null && !preview.peer.accepts(true, sender, process)) return false
    val now = SystemClock.elapsedRealtime()
    if (now >= deadline) {
      finish("REGION_TIMEOUT")
      return false
    }
    when (code) {
      START -> {
        if (started >= 0) return false
        data.enforceNoDataAvail()
        uid = sender
        pid = process
        started = now
      }
      COMPLETE -> {
        if (started < 0 || uid != sender || pid != process) return false
        val value = RegionWire.decode(data.createByteArray())
        data.enforceNoDataAvail()
        if (now - started >= EXECUTION_MS) finish("REGION_TIMEOUT")
        else finish("REGION_EVALUATION", value)
      }
      else -> return false
    }
    reply.writeInt(1)
    return true
  }

  @Synchronized override fun onServiceDisconnected(name: ComponentName) {
    finish(if (started >= 0 && SystemClock.elapsedRealtime() - started >= EXECUTION_MS) "REGION_TIMEOUT" else "REGION_CRASH")
  }

  override fun onNullBinding(name: ComponentName) = finish("REGION_BIND")
  override fun onBindingDied(name: ComponentName) = finish("REGION_CRASH")
}

/** Never load the interpreter or user code in the normal application process. */
internal class RegionProgramService : Service() {
  private val used = AtomicBoolean()
  @Volatile private var stroke: Stroke? = null

  override fun onUnbind(intent: Intent): Boolean {
    if (stroke != null && Process.isIsolated()) Process.killProcess(Process.myPid())
    return false
  }

  /** The serialized one-way Binder endpoint belongs to one isolated instance. The watchdog
   * runs on its own thread and cannot be cancelled by an older or later evaluation. */
  private inner class Stroke(private val host: Int, private val source: ByteArray) {
    private val deadline = RegionDeadline(SystemClock.elapsedRealtime())
    private val timer = java.util.concurrent.ScheduledThreadPoolExecutor(1) { task ->
      Thread(task, "region-drag-deadline").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private var task: java.util.concurrent.ScheduledFuture<*>? = null

    private fun arm(ms: Long) {
      task?.cancel(false)
      val now = SystemClock.elapsedRealtime()
      val ticket = deadline.arm(now, ms)
      task = timer.schedule({
        if (deadline.expire(ticket)) Process.killProcess(Process.myPid())
      }, ticket.delay, TimeUnit.MILLISECONDS)
    }

    fun frame(sink: IBinder, input: ByteArray, caller: Int): Boolean {
      check(caller == host && input.size in 1..RegionWire.LIMIT)
      check(deadline.admit(SystemClock.elapsedRealtime()))
      arm(EXECUTION_MS)
      check(signal(sink, START, null))
      val value = evaluateOnceLoaded(source, input)
      check(signal(sink, COMPLETE, value) && value != null)
      arm(RegionDragFence.MAX_IDLE_MS)
      return true
    }
  }

  private fun evaluateOnceLoaded(source: ByteArray, input: ByteArray): ByteArray? {
    return try {
      NativeLoader.initIfUninitialized(SystemDelegate())
      System.loadLibrary("fbjni")
      System.loadLibrary("taku_region")
      // Native function constructs and tears down a new hardened VM on *every* call.
      evaluateOnce(source, input)
    } catch (_: Throwable) { null }
  }
  private external fun evaluateOnce(source: ByteArray, input: ByteArray): ByteArray?

  override fun onBind(intent: Intent): IBinder? {
    if (Build.VERSION.SDK_INT < 34 || !Process.isIsolated()) return null
    return object : Binder() {
      @Synchronized override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == BEGIN_DRAG || code == SAMPLE) {
          val sender = getCallingUid()
          val identity = clearCallingIdentity()
          return try {
            check(flags and FLAG_ONEWAY != 0)
            val sink = checkNotNull(data.readStrongBinder())
            if (code == BEGIN_DRAG) {
              check(used.compareAndSet(false, true))
              val source = checkNotNull(data.createByteArray())
              check(source.size in 1..RegionWire.LIMIT)
              stroke = Stroke(sender, source)
            }
            val input = checkNotNull(data.createByteArray())
            data.enforceNoDataAvail()
            checkNotNull(stroke).frame(sink, input, sender)
          } catch (_: Throwable) {
            Process.killProcess(Process.myPid())
            false
          } finally { restoreCallingIdentity(identity) }
        }
        if (code != RUN || !used.compareAndSet(false, true)) return false
        val sink = data.readStrongBinder() ?: return false
        val source = data.createByteArray() ?: return false
        val input = data.createByteArray() ?: return false
        data.enforceNoDataAvail()
        if (source.size !in 1..RegionWire.LIMIT || input.size !in 1..RegionWire.LIMIT) return false
        thread(name = "region-once") { execute(sink, source, input) }
        return true
      }
    }
  }

  private fun execute(sink: IBinder, source: ByteArray, input: ByteArray) {
    try {
      // The supervisor must remain independent of a wedged interpreter thread.
      thread(name = "region-deadline", isDaemon = true) {
        SystemClock.sleep(EXECUTION_MS)
        Process.killProcess(Process.myPid())
      }
      if (!signal(sink, START, null)) return
      val result = evaluateOnceLoaded(source, input)
      signal(sink, COMPLETE, result)
    } finally {
      Process.killProcess(Process.myPid())
    }
  }

  // Synchronous reply lets the receiver pin both the kernel UID and PID. No JS
  // value is logged, parsed as a command, exposed as an object, or sent to other apps.
  private fun signal(sink: IBinder, code: Int, result: ByteArray?): Boolean {
    val send = Parcel.obtain()
    val answer = Parcel.obtain()
    try {
      if (code == COMPLETE) send.writeByteArray(result)
      return sink.transact(code, send, answer, 0) && answer.readInt() == 1
    } catch (_: Exception) {
      return false
    } finally {
      answer.recycle()
      send.recycle()
    }
  }
}
