// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge

import android.content.ContentResolver
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Home and the main conversation must survive loss of the Assistant provider. A stable
 * provider reference, including the reference hidden inside openInputStream, would make
 * Android terminate the client when the provider dies. Retain an unstable lease for exactly
 * the lifetime of one call or pipe. Propagate failure to the normal cursor/resubscribe path.
 * Never replay a submission or any other potentially mutating call.
 */
object GatewayTransport {
  private const val AUTHORITY = "org.agentos.assistant.agent-gateway"

  private fun acquire(resolver: ContentResolver, uri: Uri) =
    if (uri.scheme == "content" && uri.authority == AUTHORITY)
      resolver.acquireUnstableContentProviderClient(uri) else null

  fun call(resolver: ContentResolver, uri: Uri, action: String, arg: String?, extras: Bundle?): Bundle? =
    try {
      acquire(resolver, uri)?.use { it.call(action, arg, extras) }
    } catch (e: RemoteException) {
      throw IOException("GATEWAY_UNAVAILABLE", e)
    }

  fun open(resolver: ContentResolver, uri: Uri): InputStream? {
    val client = acquire(resolver, uri) ?: return null
    var transferred = false
    try {
      val handle = client.openFile(uri, "r") ?: return null
      try {
        val pipe = GatewayPipe(ParcelFileDescriptor.AutoCloseInputStream(handle), client)
        transferred = true
        return pipe
      } finally {
        if (!transferred) handle.close()
      }
    } catch (e: RemoteException) {
      throw IOException("GATEWAY_UNAVAILABLE", e)
    } finally {
      if (!transferred) client.close()
    }
  }
}

/** A blocked reader and a cancellation worker can race to close the same lease. */
internal class GatewayPipe(stream: InputStream, private val client: AutoCloseable) : FilterInputStream(stream) {
  private val released = AtomicBoolean()
  override fun close() {
    if (!released.compareAndSet(false, true)) return
    try { super.close() } finally { client.close() }
  }
}
