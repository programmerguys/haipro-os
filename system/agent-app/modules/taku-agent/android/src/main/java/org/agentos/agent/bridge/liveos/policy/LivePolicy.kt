// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.liveos.policy

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.FileObserver
import android.os.Process
import android.util.Log
import com.haipro.live.policy.Builtins
import com.haipro.live.policy.DecisionTable
import com.haipro.live.policy.MiniJson
import com.haipro.live.policy.PolicyReplay
import com.haipro.live.policy.PolicyHost
import com.haipro.live.policy.PolicyRejected
import com.haipro.live.policy.PolicySlot
import com.haipro.live.policy.PolicyTrace
import com.haipro.live.policy.PortSpec
import java.io.File

/**
 * The policy tables of this process (TakuAgent, host id `agent`): one [PolicyHost] over
 * `<files>/live_policy/`, fed by a [FileObserver]. Spec §1.5; the bus that writes into the directory is PR A3.
 *
 * Before [install] (JVM unit tests, or a process where the installer failed) there is no host: [slot] returns a
 * new fixed slot holding the port's built-in table on every call, so nothing is shared between callers and no
 * state can leak from one test into the next. [reportFault] and [trace] are no-ops for such slots.
 *
 * After [install], [slot] registers the port with the host (idempotent: every caller of the same port gets the
 * same slot) and the slot follows the directory: inbox table → `.last_good` → built in, hot swapped on rename.
 */
object LivePolicy {
  const val HOST_ID = "agent"
  const val DIRECTORY = "live_policy"
  private const val TAG = "LivePolicy"

  @Volatile private var host: PolicyHost? = null
  @Volatile private var directory: AndroidPolicyDirectory? = null
  /** Kept referenced: a collected FileObserver stops watching. */
  private var observer: FileObserver? = null

  /**
   * Creates the directory, starts watching it and registers every built-in port on the policy thread. Idempotent.
   * Runs on the main thread at process start (LiveOsHost); the only I/O here is creating the directories.
   * A failure leaves the process on built-in tables.
   */
  @Synchronized
  fun install(context: Context) {
    if (host != null) return
    try {
      // One host per directory: only the app's main process watches and writes it.
      if (Build.VERSION.SDK_INT >= 28 && Application.getProcessName() != context.packageName) return
      val dir = AndroidPolicyDirectory(File(context.filesDir, DIRECTORY))
      dir.prepare()
      val h = PolicyHost(HOST_ID, dir, Process.myPid().toLong())
      // Watch first, then register: a table renamed in while a port registers is either read by register()
      // or delivered by the observer after it (onFileEvent waits for the host lock), never missed.
      observer = dir.watch { h.onFileEvent(it) }
      directory = dir
      host = h
      dir.execute { registerBuiltins(h) }
    } catch (t: Throwable) {
      if (t is VirtualMachineError) throw t
      Log.w(TAG, "live policy unavailable; built-in tables only", t)
    }
  }

  /** The slot for [port]; [builtin] is the table compiled into the caller (it must parse). */
  fun slot(port: PortSpec, builtin: ByteArray): PolicySlot {
    val h = host
    if (h != null) return h.register(port, builtin)
    return try {
      PolicySlot.fixed(port, builtin)
    } catch (r: PolicyRejected) {
      throw IllegalArgumentException("built-in table for ${port.id} is invalid: ${r.message}", r)
    }
  }

  /** The process's host, or null before [install]. */
  fun host(): PolicyHost? = host

  /** Reports a host-invariant fault for the table in [slot]; ignored unless the slot belongs to the host. */
  fun reportFault(slot: PolicySlot, code: String) {
    val h = host ?: return
    val id = slot.port().id
    if (h.slot(id) === slot) h.reportFault(id, code)
  }

  /** The trace ring of [slot]'s port, or null (no host, or the slot is not the host's). */
  fun trace(slot: PolicySlot): PolicyTrace? {
    val h = host ?: return null
    val id = slot.port().id
    return if (h.slot(id) === slot) h.trace(id) else null
  }

  private val decisions = ArrayDeque<Map<String, Any>>()
  private val session by lazy { java.util.UUID.randomUUID().toString().replace("-", "").take(16) }
  private var nextDecision = 0L
  private var flushScheduled = false

  /**
   * Capture a scalar-only admission record. Encoding, schema validation and I/O run off the dispatch thread.
   * No task or conversation identifiers cross this boundary. The broker independently validates the file.
   */
  fun recordDecision(match: DecisionTable.Match, inputs: Map<String, Any>, origin: String,
                     elapsed: Long, deferred: Boolean): String? {
    val dir = directory ?: return null
    if (match.table.id != PolicyReplay.Decisions.NOTCH) return null
    synchronized(decisions) {
      val traceId = "$session-${++nextDecision}"
      val event = PolicyReplay.Decisions.record(match, inputs, origin, traceId, elapsed, deferred)
      if (decisions.size == PolicyReplay.Decisions.CAPACITY) decisions.removeFirst()
      decisions.addLast(event)
      if (!flushScheduled) {
        flushScheduled = true
        dir.schedule(500) {
          val batch = synchronized(decisions) { flushScheduled = false; decisions.toList() }
          val port = match.table.port()
          val bytes = MiniJson.canonical(PolicyReplay.Decisions.document(port, batch))
          PolicyReplay.Decisions.read(bytes, port)
          dir.writeAtomic(".trace/${port.id}.decisions.json", bytes)
        }
      }
      return traceId
    }
  }

  private fun registerBuiltins(h: PolicyHost) {
    for (id in Builtins.IDS) {
      try {
        val port = PortSpec.parse(Builtins.port(id))
        // Builtins also carries other hosts' ports (systemui, launcher: C1); only this process's are hosted here.
        if (port.host != HOST_ID) continue
        h.register(port, Builtins.table(id))
      } catch (t: Throwable) {
        if (t is VirtualMachineError) throw t
        Log.w(TAG, "built-in policy $id not registered", t)
      }
    }
  }
}
