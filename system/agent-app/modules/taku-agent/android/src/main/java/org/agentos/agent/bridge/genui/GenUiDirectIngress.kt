package org.agentos.agent.bridge.genui

import java.io.File
import org.agentos.agent.bridge.hotbundle.TrustAnchors

/**
 * Native-origin entry to the L1 lane for producers that live in this process but outside the JS bundle
 * (broker push over the local socket, a remote node relay, a system service). It forwards raw
 * `haipro.genui-ast/1` bytes to [GenUiSurfaces.commitDirectBytes] on the caller's thread: no JS thread
 * hop, no base64, no React. Every frame must carry an Ed25519 signature by one of [trust]'s keys;
 * without anchors every frame is refused (`NO_TRUST_ANCHORS`).
 *
 * The anchors are read once, lazily, from read-only partitions only ([READ_ONLY_TRUST]), in the
 * M1.1 trust-file format (`haipro.hot-bundle-trust/1`). A dedicated GenUI file keeps the card key apart
 * from the hot-bundle key: whoever can sign a card cannot ship code.
 */
class GenUiDirectIngress(private val trust: () -> TrustAnchors) {
  private val anchors: TrustAnchors by lazy { try { trust() } catch (e: Exception) { TrustAnchors.EMPTY } }

  /** Applies one signed frame to [surfaceId]; UI threads of mounted views get the diff posted. Never throws. */
  fun commit(surfaceId: String, frameBytes: ByteArray): GenUiDirectResult =
    GenUiSurfaces.commitDirectBytes(surfaceId, frameBytes, anchors)

  val trustedKeyIds: Set<String> get() = anchors.ids

  companion object {
    val READ_ONLY_TRUST = listOf("/system_ext/etc/haipro/genui-trust.json", "/product/etc/haipro/genui-trust.json")

    /** Ingress over the image's read-only trust files; a missing or malformed file contributes no key. */
    fun system(paths: List<String> = READ_ONLY_TRUST): GenUiDirectIngress = GenUiDirectIngress {
      val loaded = paths.mapNotNull { path ->
        val file = File(path)
        if (!file.isFile) null else try { TrustAnchors.parse(file.readText()) } catch (e: Exception) { null }
      }
      TrustAnchors.merge(*loaded.toTypedArray())
    }
  }
}
