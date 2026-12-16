package io.github.colonelpanic8.freefall.skydive

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Opens the HTTPS connection to the signaling host before a session needs it: through a VPN the handshake alone takes one
 * to three seconds. The request carries neither the account nor any content, and its answer is not read. [client] shares
 * its connection pool with the one that sends the offer.
 */
internal class EarlyConnection(
    client: OkHttpClient,
    private val url: String,
) {
    private class Opening(
        val usable: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    private val http =
        client
            .newBuilder()
            .followRedirects(false)
            .callTimeout(10, TimeUnit.SECONDS)
            .eventListener(
                object : EventListener() {
                    override fun connectionAcquired(
                        call: Call,
                        connection: Connection,
                    ) {
                        // HTTP/2 carries the offer next to this request. HTTP/1.1 is free only after the answer.
                        if (connection.protocol() == Protocol.HTTP_2) call.opening()?.complete(Unit)
                    }
                },
            ).build()

    private var latest: Opening? = null

    @Synchronized
    fun open() {
        if (latest?.usable?.isActive == true) return
        val opening = Opening().also { latest = it }
        http.newCall(Request.Builder().url(url).head().tag(Opening::class.java, opening).build()).enqueue(
            object : Callback {
                override fun onFailure(
                    call: Call,
                    e: IOException,
                ) {
                    opening.usable.complete(Unit)
                }

                override fun onResponse(
                    call: Call,
                    response: Response,
                ) {
                    response.close()
                    opening.usable.complete(Unit)
                }
            },
        )
    }

    /** A second handshake would finish later than the one under way, unless that one hangs. */
    suspend fun await() {
        val opening = synchronized(this) { latest } ?: return
        withTimeoutOrNull(WAIT_MS) { opening.usable.await() }
    }

    private fun Call.opening() = request().tag(Opening::class.java)?.usable

    private companion object {
        const val WAIT_MS = 2_500L
    }
}
