// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import android.net.LocalServerSocket
import android.net.LocalSocket
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONObject

/**
 * One request per connection. Peer credentials precede all parsing. No user content is logged,
 * retained, or passed on a process command line. A saturated receiver drops the *hint*, not a turn.
 * Removing a route doesn't terminate sockets already evaluating its immutable generation.
 */
internal object BrokerInvocations {
  private const val ENDPOINT = "org.agentos.agent.systemcode.v1"
  private class Route(val lost: () -> Unit, val handler: (JSONObject) -> JSONObject)
  private val routes = mutableMapOf<String, Route>()
  private var listener: LocalServerSocket? = null
  private val workers = ThreadPoolExecutor(0, 4, 10, TimeUnit.SECONDS, SynchronousQueue(),
    { task -> Thread(task, "BrokerProgram").apply { isDaemon = true } })

  fun listening(name: String) = synchronized(routes) { listener != null && name in routes }

  fun register(name: String, lost: () -> Unit, handler: (JSONObject) -> JSONObject): () -> Unit {
    val route = Route(lost, handler)
    synchronized(routes) {
      check(name !in routes) { "ROUTE_BUSY" }
      if (listener == null) {
        val socket = try { LocalServerSocket(ENDPOINT) } catch (_: Exception) { error("BROKER_BIND_FAILED") }
        listener = socket
        thread(isDaemon = true, name = "BrokerProgramListener") {
          try { accept(socket) } finally { disconnected(socket) }
        }
      }
      routes[name] = route
    }
    return {
      synchronized(routes) {
        if (routes[name] === route) routes.remove(name)
        if (routes.isEmpty()) {
          runCatching { listener?.close() }
          listener = null
        }
      }
    }
  }

  private fun disconnected(server: LocalServerSocket) {
    val lost = synchronized(routes) {
      if (listener !== server) return
      listener = null
      runCatching { server.close() }
      routes.values.toList().also { routes.clear() }
    }
    lost.forEach { it.lost() }
  }

  private fun accept(server: LocalServerSocket) {
    while (true) {
      val peer = try { server.accept() } catch (_: Exception) { return }
      try {
        val uid = peer.peerCredentials.uid
        if (uid != 0 && uid != 1000) { peer.close(); continue }
        workers.execute { runCatching { peer.use { serve(it) } } }
      } catch (_: Exception) { runCatching { peer.close() } }
    }
  }

  private fun serve(peer: LocalSocket) {
    peer.soTimeout = 600
    val input = DataInputStream(peer.inputStream)
    val size = input.readInt()
    if (size !in 1..16384) return
    val bytes = ByteArray(size)
    input.readFully(bytes)
    val request = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
    val name = request.opt("target") as? String ?: return
    val invoke = synchronized(routes) { routes[name]?.handler } ?: return
    val reply = try { invoke(request.getJSONObject("facts")) }
    catch (_: Exception) { JSONObject().put("error", "NO_DECISION") }
    val payload = reply.toString().toByteArray()
    if (payload.size !in 1..4096) return
    DataOutputStream(peer.outputStream).apply { writeInt(payload.size); write(payload); flush() }
  }
}
