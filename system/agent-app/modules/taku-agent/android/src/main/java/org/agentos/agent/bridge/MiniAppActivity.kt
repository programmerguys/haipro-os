package org.agentos.agent.bridge

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentResolver
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * In-process hand-off of one mini app from the Mini Apps panel to [MiniAppActivity]. The HTML (up to
 * 256 KiB plus the shim) never goes through an Intent, which would hit the Binder transaction limit.
 */
object MiniAppSessions {
  data class Session(val slug: String, val title: String, val html: String)
  private val sessions = LinkedHashMap<String, Session>()

  @Synchronized fun put(session: Session): String {
    val token = UUID.randomUUID().toString()
    sessions[token] = session
    while (sessions.size > 4) sessions.remove(sessions.keys.first())
    return token
  }

  @Synchronized fun get(token: String?): Session? = token?.let { sessions[it] }
  @Synchronized fun remove(token: String?) { if (token != null) sessions.remove(token) }
}

/**
 * The HaiPro mini-app sandbox: one WebView per opened app, with every capability a page could use to
 * leave it switched off. No network (all loads blocked and intercepted), no cookies, no DOM storage,
 * no file or content access, no geolocation, camera or microphone grants, no new windows, no navigation.
 * The page's origin is opaque (`loadDataWithBaseURL(null, ...)`), so nothing is shared between apps.
 *
 * Its one capability is `window.haipro.storage`: the shim calls [Bridge.postMessage], [MiniAppBridge]
 * turns the message into a `miniapps` storage call bound to this activity's slug, and the reply goes back
 * through `window.__haiproBridgeReply`. The signed gateway sees the agent app as the caller; the page never
 * receives any credential, session, thread or account data. Not exported: only the Mini Apps panel starts it.
 */
class MiniAppActivity : Activity() {
  private var web: WebView? = null
  private var token: String? = null
  private var slug: String = ""
  private val worker: ExecutorService = Executors.newSingleThreadExecutor()

  @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    token = intent.getStringExtra(EXTRA_TOKEN)
    val session = MiniAppSessions.get(token)
    if (session == null || !MiniAppBridge.isSlug(session.slug)) {
      finish()
      return
    }
    slug = session.slug
    title = session.title
    val view = WebView(this)
    view.settings.apply {
      javaScriptEnabled = true
      javaScriptCanOpenWindowsAutomatically = false
      domStorageEnabled = false
      allowFileAccess = false
      allowContentAccess = false
      blockNetworkLoads = true
      blockNetworkImage = true
      cacheMode = WebSettings.LOAD_NO_CACHE
      mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
      setGeolocationEnabled(false)
      setSupportMultipleWindows(false)
      mediaPlaybackRequiresUserGesture = true
    }
    CookieManager.getInstance().setAcceptThirdPartyCookies(view, false)
    view.webViewClient = object : WebViewClient() {
      override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true
      override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        val scheme = request.url.scheme
        return if (scheme == "data" || scheme == "blob") null
        else WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
      }
    }
    view.webChromeClient = object : WebChromeClient() {
      override fun onPermissionRequest(request: PermissionRequest) = request.deny()
    }
    view.addJavascriptInterface(Bridge(), "__haiproNative")
    setContentView(view)
    web = view
    view.loadDataWithBaseURL(null, session.html, "text/html", "utf-8", null)
  }

  /** The page's only handle; every message is validated and bound to [slug] before it leaves. */
  private inner class Bridge {
    @JavascriptInterface
    fun postMessage(message: String) {
      val id = MiniAppBridge.id(message)
      if (id <= 0) return
      worker.execute {
        val reply = try {
          val params = MiniAppBridge.request(slug, message)
          MiniAppBridge.reply(id, gateway(contentResolver, params.toString()))
        } catch (refused: MiniAppBridge.Refused) {
          MiniAppBridge.failure(id, refused.code)
        } catch (_: Exception) {
          MiniAppBridge.failure(id, "GATEWAY_UNAVAILABLE")
        }
        web?.post { web?.evaluateJavascript("window.__haiproBridgeReply(${JSONObject.quote(reply)})", null) }
      }
    }
  }

  override fun onDestroy() {
    worker.shutdownNow()
    web?.apply {
      removeJavascriptInterface("__haiproNative")
      clearHistory()
      clearCache(true)
      destroy()
    }
    web = null
    if (isFinishing) MiniAppSessions.remove(token)
    super.onDestroy()
  }

  companion object {
    const val EXTRA_TOKEN = "org.agentos.agent.extra.MINI_APP_TOKEN"
    private const val AUTHORITY = "org.agentos.assistant.agent-gateway"

    /** One `miniapps` gateway call; a large reply arrives through a result URI on the same authority. */
    fun gateway(resolver: ContentResolver, params: String): String {
      val response = resolver.call(Uri.parse("content://$AUTHORITY"), "miniapps", params, null)
        ?: throw IOException("GATEWAY_UNAVAILABLE")
      val envelope = response.getString("result") ?: throw IOException("GATEWAY_UNAVAILABLE")
      val resultUri = JSONObject(envelope).optString("resultUri")
      if (resultUri.isEmpty()) return envelope
      val uri = Uri.parse(resultUri)
      if (uri.scheme != "content" || uri.authority != AUTHORITY || uri.path?.startsWith("/result/") != true) throw IOException("GATEWAY_UNAVAILABLE")
      return (resolver.openInputStream(uri) ?: throw IOException("GATEWAY_UNAVAILABLE")).use { input ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
          val count = input.read(buffer)
          if (count < 0) break
          if (output.size() + count > 2 * 1024 * 1024) throw IOException("RESPONSE_TOO_LARGE")
          output.write(buffer, 0, count)
        }
        output.toString("UTF-8")
      }
    }
  }
}
