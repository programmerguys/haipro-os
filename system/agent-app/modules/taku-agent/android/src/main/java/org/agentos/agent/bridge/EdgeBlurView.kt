package org.agentos.agent.bridge

import android.content.Context
import android.graphics.BlendMode
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.views.ExpoView

/**
 * Progressive edge blur over its own children (the chat list, Figma 2-1): content scrolling up
 * under the title row blurs and fades into the status bar, and content passing under the
 * composer does the same toward the bottom. A separable Gaussian with a per-row σ, plus the fade.
 *
 * One pass of 25 taps over ±3σ samples every σ/4: at σ 12 dp (≈ 31 px) the taps sit ≈ 8 px apart,
 * so black text turns into a lattice of offset copies. The blur therefore runs in [ROUNDS] of
 * growing σ whose squares sum to the target: the first round samples densely (≈ 1.5 px) and
 * each later round samples content already smooth at its own step, so the result stays smooth.
 *
 * Zones are in dp from the view's top: the top zone is sharp at [topSharp] and fully blurred
 * at [topFull] (above it); the bottom zone is sharp at [bottomSharp] and full at [bottomFull]
 * (below it). A negative sharp edge turns that zone off. Android 13+ (RuntimeShader); older
 * versions draw the children unchanged.
 *
 * [glass] is the backdrop of a floating glass card (the composer's "+" menu, Figma GLASS frost):
 * inside that rounded rect the children are replaced by their Gaussian blur, sampled from beyond
 * the card's edge as a real backdrop would be; outside it nothing changes.
 *
 * [refraction] bends the children at the left and right edges, the Home feed's pinned-row lens
 * (taku-home `Shaders.edgeRefraction`, Figma "Taku · Edge Refraction": flare 0.25, dispersion 0.4,
 * a 12 dp lens and a 28 dp progressive blur): a row scrolling sideways magnifies vertically, splits
 * colour slightly and softens as it runs off the screen. [EDGE_REFRACTION] is that shader verbatim.
 */
/**
 * A zone's sharp edge in px for the shader, or -1 (zone off) when the zone is off or has no length: the shader's ramp
 * divides by `full − sharp`, and a zero length counts every row past the sharp edge as fully faded (the Fusion −1
 * page's bare chat once passed 6 → 6 dp and showed only its top 6 dp). Under half a pixel there is nothing to ramp.
 */
internal fun edgeZone(sharp: Float, full: Float, density: Float): Float =
  if (sharp < 0f || kotlin.math.abs(full - sharp) * density < 0.5f) -1f else sharp * density

class EdgeBlurView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  var topSharp = -1f; var topFull = 0f
  var bottomSharp = -1f; var bottomFull = 0f
  /** Largest σ (dp), reached at the full edges. */
  var sigma = 12f
  /** Also fade the content out toward the full edges. */
  var fade = true
  /** A uniform blur (σ dp) everywhere on top of the edge zones, e.g. under a long-press menu. */
  var uniformSigma = 0f
  /** The glass card's backdrop: x, y, width, height, corner radius, σ, all dp; null for none. */
  var glass: List<Float>? = null
  /** The Home pinned row's edge lens on both sides. */
  var refraction = false

  private var applied: List<Float>? = null
  private var built: RenderEffect? = null

  init { setWillNotDraw(false) }

  /**
   * Builds the effect when its inputs change and sets it on every call. React Native's
   * BaseViewManager clears every view's RenderEffect after each props transaction (its CSS `filter`
   * support, `LayerEffectsHelper.apply`), just before Expo calls this; returning early on unchanged
   * inputs left the view with no effect at all after any re-render that kept them (the light chat's
   * title row showed the conversation sharp under it).
   */
  fun update() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || width <= 0 || height <= 0) return
    val d = resources.displayMetrics.density
    val key = listOf(width.toFloat(), height.toFloat(), topSharp, topFull, bottomSharp, bottomFull, sigma, if (fade) 1f else 0f, uniformSigma, d,
      if (refraction) 1f else 0f) + glass.orEmpty()
    if (key != applied) {
      applied = key
      built = effect(d)
    }
    setRenderEffect(built)
  }

  @RequiresApi(Build.VERSION_CODES.TIRAMISU)
  private fun effect(d: Float): RenderEffect? {
    val content = contentEffect(d)
    if (!refraction) return content
    val lens = RenderEffect.createRuntimeShaderEffect(RuntimeShader(EDGE_REFRACTION).apply {
      setFloatUniform("sides", 1f, 1f)
      setFloatUniform("size", width.toFloat(), height.toFloat())
      setFloatUniform("edge", 12f * d)
      setFloatUniform("blurZone", 28f * d)
      setFloatUniform("maxSigma", 6f * d)
      setFloatUniform("flare", 0.25f)
      setFloatUniform("dispersion", 0.4f)
      setFloatUniform("density", d)
    }, "content")
    // The lens bends what the other effects already drew.
    return content?.let { RenderEffect.createChainEffect(lens, it) } ?: lens
  }

  @RequiresApi(Build.VERSION_CODES.TIRAMISU)
  private fun contentEffect(d: Float): RenderEffect? {
    val edges = edgeEffect(d)
    val card = glass?.takeIf { it.size == 6 && it[2] > 0f && it[3] > 0f && it[5] > 0f } ?: return edges
    // RenderEffect's blur takes a radius, σ = 0.57735 r + 0.5 (as the window backdrop converts it).
    val radius = ((card[5] * d - 0.5f) / 0.57735f).coerceAtLeast(0f)
    val blurred = if (edges == null) RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP)
      else RenderEffect.createBlurEffect(radius, radius, edges, Shader.TileMode.CLAMP)
    fun mask(inside: Boolean, input: RenderEffect?): RenderEffect {
      val masked = RenderEffect.createRuntimeShaderEffect(RuntimeShader(GLASS_MASK).apply {
        setFloatUniform("rect", card[0] * d, card[1] * d, card[2] * d, card[3] * d)
        setFloatUniform("radius", minOf(card[4], card[2] / 2f, card[3] / 2f) * d)
        setFloatUniform("inside", if (inside) 1f else 0f)
      }, "content")
      return input?.let { RenderEffect.createChainEffect(masked, it) } ?: masked
    }
    // Premultiplied colours under complementary masks: their sum is the blur inside, the rest outside.
    return RenderEffect.createBlendModeEffect(mask(false, edges), mask(true, blurred), BlendMode.PLUS)
  }

  @RequiresApi(Build.VERSION_CODES.TIRAMISU)
  private fun edgeEffect(d: Float): RenderEffect? {
    if (topSharp < 0f && bottomSharp < 0f && uniformSigma <= 0f) return null
    fun pass(dx: Float, dy: Float, share: Float, withFade: Boolean) = RenderEffect.createRuntimeShaderEffect(RuntimeShader(SHADER).apply {
      setFloatUniform("size", width.toFloat(), height.toFloat())
      setFloatUniform("dir", dx, dy)
      setFloatUniform("zones", edgeZone(topSharp, topFull, d), topFull * d, edgeZone(bottomSharp, bottomFull, d), bottomFull * d)
      setFloatUniform("sigmaMax", sigma * d * share)
      setFloatUniform("sigmaMin", uniformSigma * d * share)
      setFloatUniform("fade", if (withFade && fade) 1f else 0f)
    }, "content")
    var chain: RenderEffect? = null
    ROUNDS.forEachIndexed { i, share ->
      val last = i == ROUNDS.lastIndex
      for (vertical in listOf(true, false)) {
        // The fade applies once, in the very last pass.
        val next = pass(if (vertical) 0f else 1f, if (vertical) 1f else 0f, share, last && !vertical)
        chain = chain?.let { RenderEffect.createChainEffect(next, it) } ?: next
      }
    }
    return chain
  }

  override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
    super.onSizeChanged(w, h, oldw, oldh)
    update()
  }

  private companion object {
    /** σ share per round (0.2² + 0.4² + 0.894² ≈ 1); each round's tap step ≤ the σ before it. */
    val ROUNDS = floatArrayOf(0.2f, 0.4f, 0.894f)

    /** taku-home `Shaders.EDGE_REFRACTION`, verbatim (a test keeps the two identical). */
    const val EDGE_REFRACTION = """
    uniform shader content;
    uniform float2 size;
    uniform float edge;
    uniform float blurZone;
    uniform float maxSigma;
    uniform float flare;
    uniform float dispersion;
    uniform float density;
    uniform float2 sides;
    half4 tap(float2 p) { return content.eval(clamp(p, float2(0.5), size - 0.5)); }
    half4 main(float2 p) {
      float d = min(sides.x > 0.5 ? p.x : 1e6, sides.y > 0.5 ? size.x - p.x : 1e6);
      if (d >= max(edge, blurZone)) return content.eval(p);
      float t = smoothstep(0.0, 1.0, clamp(1.0 - d / edge, 0.0, 1.0));
      float stretch = 1.0 + flare * t * t;
      float cy = size.y * 0.5;
      float qy = cy + (p.y - cy) / stretch;
      float shift = dispersion * t * t * density;
      float b = clamp(1.0 - d / blurZone, 0.0, 1.0);
      float sigma = maxSigma * b * b;
      if (sigma < 0.35) {
        half4 cr = tap(float2(p.x, qy + shift));
        half4 cg = tap(float2(p.x, qy));
        half4 cb = tap(float2(p.x, qy - shift));
        return half4(cr.r, cg.g, cb.b, max(cr.a, max(cg.a, cb.a)));
      }
      float stepLen = sigma * 0.4;
      half4 r = half4(0.0); half4 g = half4(0.0); half4 bl = half4(0.0);
      float wsum = 0.0;
      for (int i = -6; i <= 6; i++) {
        float x = float(i) * stepLen;
        float w = exp(-0.5 * x * x / (sigma * sigma));
        r += tap(float2(p.x + x, qy + shift)) * w;
        g += tap(float2(p.x + x, qy)) * w;
        bl += tap(float2(p.x + x, qy - shift)) * w;
        wsum += w;
      }
      r /= wsum; g /= wsum; bl /= wsum;
      return half4(r.r, g.g, bl.b, max(r.a, max(g.a, bl.a)));
    }
  """
    /** Keeps the content inside (or outside) a rounded rect, with a one-pixel anti-aliased edge. */
    const val GLASS_MASK = """
      uniform shader content;
      uniform float4 rect;
      uniform float radius;
      uniform float inside;
      half4 main(float2 p) {
        float2 half_size = rect.zw * 0.5;
        float2 q = abs(p - (rect.xy + half_size)) - half_size + radius;
        float dist = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
        float m = clamp(0.5 - dist, 0.0, 1.0);
        return content.eval(p) * half(inside > 0.5 ? m : 1.0 - m);
      }
    """
    /** σ follows a smoothstep from each sharp edge to its full edge; the fade (1 − t²) trails it. */
    const val SHADER = """
      uniform shader content;
      uniform float2 size;
      uniform float2 dir;
      uniform float4 zones;
      uniform float sigmaMax;
      uniform float sigmaMin;
      uniform float fade;
      float ramp(float y, float sharp, float full) {
        if (sharp < 0.0) return 0.0;
        float t = clamp((y - sharp) / (full - sharp), 0.0, 1.0);
        return t * t * (3.0 - 2.0 * t);
      }
      half4 main(float2 p) {
        // RenderEffect evaluates beyond the view's bounds; the clamped taps there would repeat the
        // edge column (a scrollbar, a bubble) across whatever lies beside the view.
        if (p.x < 0.0 || p.y < 0.0 || p.x > size.x || p.y > size.y) return half4(0.0);
        float t = max(ramp(p.y, zones.x, zones.y), ramp(p.y, zones.z, zones.w));
        float sigma = max(sigmaMax * t, sigmaMin);
        half4 c;
        if (sigma < 0.35) {
          c = content.eval(p);
        } else {
          float stepLen = sigma * 0.25;
          half4 acc = half4(0.0);
          float wsum = 0.0;
          for (int i = -12; i <= 12; i++) {
            float x = float(i) * stepLen;
            float w = exp(-0.5 * x * x / (sigma * sigma));
            acc += content.eval(clamp(p + dir * x, float2(0.5), size - 0.5)) * w;
            wsum += w;
          }
          c = acc / wsum;
        }
        if (fade > 0.5) c *= half(1.0 - t * t);
        return c;
      }
    """
  }
}
