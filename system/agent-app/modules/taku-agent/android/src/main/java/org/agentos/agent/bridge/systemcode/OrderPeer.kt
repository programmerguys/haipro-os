// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import android.os.IBinder
import org.json.JSONObject

/** Only the authenticated system provider can offer a peer. Never wait on Binder while
 * holding a projection lock. The old death notification cannot detach its replacement. */
internal class OrderPeer(private val owner: RemoteOrderBinding) {
  private class Peer(val binder: IBinder) {
    val ordering = OwnerSequence()
  }
  private var current: Peer? = null
  private var death: IBinder.DeathRecipient? = null

  @Synchronized fun receive(token: IBinder, sequence: Long, facts: JSONObject?): Long {
    val previous = current
    fun update(peer: Peer): Long {
      peer.ordering.accept(sequence, facts == null)
      if (facts == null) {
        owner.disconnect(peer)
        return -1L
      }
      return owner.receive(peer, facts)
    }
    if (previous != null && token === previous.binder) {
      check(token.isBinderAlive) { "OWNER_DISCONNECTED" }
      return update(previous)
    }
    check(previous == null || !previous.binder.isBinderAlive) { "OWNER_IN_USE" }
    if (previous != null) owner.disconnect(previous)
    val next = Peer(token)
    val died = IBinder.DeathRecipient { disconnect(next) }
    token.linkToDeath(died, 0)
    val generation = try {
      check(token.isBinderAlive) { "OWNER_DISCONNECTED" }
      update(next)
    } catch (failure: Exception) {
      runCatching { token.unlinkToDeath(died, 0) }
      throw failure
    }
    val old = death
    current = next
    death = died
    if (previous != null && old != null) runCatching { previous.binder.unlinkToDeath(old, 0) }
    return generation
  }

  @Synchronized private fun disconnect(ended: Peer) {
    if (current !== ended) return
    current = null
    death = null
    owner.disconnect(ended)
  }
}

/** Allocated before the remote read, not upon delivery. A same-ticket withdrawal wins
 * over its invocation, in either arrival order, even if the caller already timed out. */
internal class OwnerSequence {
  private var last = 0L
  private var withdrawn = false

  fun accept(sequence: Long, withdraw: Boolean) {
    require(sequence > 0L && (sequence > last || sequence == last && withdraw && !withdrawn)) { "STALE_INPUT" }
    last = sequence
    withdrawn = withdraw
  }
}
