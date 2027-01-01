package org.agentos.agent.live.local

import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/** A model server with the OpenAI chat interface, such as `llama-server`, on a computer in the user's own network. */
internal object LocalEndpoint {
    const val MODEL = "qwen3-vl-2b"
    const val DEFAULT = "http://192.168.1.4:18082/v1"

    /**
     * The base URL in what the user typed, or null when it does not lead into a network of their own. The connection has
     * no password and usually no encryption, and it carries pictures of the screen.
     */
    fun url(text: String): String? {
        val typed = text.trim().let { if ("://" in it) it else "http://$it" }
        val url = typed.toHttpUrlOrNull()?.takeIf { it.username.isEmpty() && it.password.isEmpty() && near(it.host) } ?: return null
        val path = url.encodedPath.trimEnd('/').removeSuffix("/chat/completions").trimEnd('/')
        return url
            .newBuilder()
            .encodedPath(path.ifEmpty { "/v1" })
            .query(null)
            .fragment(null)
            .build()
            .toString()
    }

    /** Names are only a first check, [near] looks at the address again when it is known. */
    private fun near(host: String): Boolean =
        if (host.all { it.isDigit() || it == '.' } || ':' in host) near(InetAddress.getByName(host)) else '.' !in host || NEAR.any(host::endsWith)

    fun near(address: InetAddress): Boolean {
        val bytes = address.address.map { it.toInt() and 255 }
        return address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress ||
            // Tailscale and other networks of that kind.
            (if (address is Inet6Address) bytes[0] and 0xfe == 0xfc else bytes[0] == 100 && bytes[1] in 64..127)
    }

    /**
     * A client for [base] and nothing else, with the URL to ask under.
     *
     * Release builds forbid unencrypted HTTP except to `localhost`, for everyone in the app, and a rule cannot name an
     * address that the user types later. So only this client goes there by another way: it asks for `localhost`, which
     * [Near] then leads to the user's computer, after checking that it is a near one. The server still sees its own name.
     */
    fun client(
        base: String,
        lookup: (String) -> List<InetAddress> = Dns.SYSTEM::lookup,
    ): Pair<OkHttpClient, HttpUrl> {
        val url = checkNotNull(base.toHttpUrlOrNull())
        val client =
            OkHttpClient
                .Builder()
                .dns(Near(url.host, lookup))
                .proxy(Proxy.NO_PROXY)
                .followRedirects(false)
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
        if (url.isHttps) return client.build() to url
        val name = url.host.let { if (':' in it) "[$it]" else it } + if (url.port == 80) "" else ":${url.port}"
        return client
            .addNetworkInterceptor(Interceptor { it.proceed(it.request().newBuilder().header("Host", name).build()) })
            .build() to url.newBuilder().host("localhost").build()
    }

    /** Always leads to [host], and only if that is a near one. */
    private class Near(
        private val host: String,
        private val ask: (String) -> List<InetAddress>,
    ) : Dns {
        override fun lookup(hostname: String) = ask(host).filter(::near).ifEmpty { throw UnknownHostException("$host is not in a private network") }
    }

    private val NEAR = listOf(".local", ".lan", ".home", ".home.arpa", ".internal", ".ts.net")
}
