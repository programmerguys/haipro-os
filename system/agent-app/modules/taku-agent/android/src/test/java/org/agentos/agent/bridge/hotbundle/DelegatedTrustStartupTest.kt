// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.hotbundle

import com.facebook.react.bridge.JSBundleLoaderDelegate
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DelegatedTrustStartupTest {
  @get:Rule val tmp = TemporaryFolder()
  private val device = TestSigner()
  private val legacy = TestSigner()

  @Test fun processStartedBeforeBrokerCanAcquireTrustAtFirstRealLoad() {
    val startup = DelegatedTrustStartup()
    val installs = mutableListOf<Set<String>>()
    var calls = 0
    fun create() = startup.start(TrustAnchors.EMPTY, true, { false }, {
      if (++calls == 2) device.trust else null
    }) { installs += it.ids }
    create()
    assertTrue("early broker absence must not permanently freeze empty trust", installs.isEmpty())
    create() // No duplicated installation when Application callbacks are replayed.
    assertEquals(1, calls)
    startup.beforeLoad(true)
    startup.beforeLoad(true)
    startup.beforeLoad(false)
    create()
    assertEquals(listOf(setOf(device.keyId)), installs)
    assertEquals(2, calls)
  }

  @Test fun aFirstReadySignerAndNonDelegatingBuildsNeverRetry() {
    for ((fixed, delegated) in listOf(
      TrustAnchors.EMPTY to true, legacy.trust to true,
      legacy.trust to false, TrustAnchors.EMPTY to false,
    )) {
      val startup = DelegatedTrustStartup()
      var calls = 0
      val installs = mutableListOf<Set<String>>()
      startup.start(fixed, delegated, { false }, {
        calls++
        device.trust
      }) { installs += it.ids }
      startup.beforeLoad(true)
      assertEquals(if (delegated) 1 else 0, calls)
      assertEquals(listOf(fixed.ids + if (delegated) setOf(device.keyId) else emptySet()), installs)
    }
  }

  @Test fun disabledAndRescueAndAlreadyLoadingAlwaysSealTheFallback() {
    for (kind in listOf("disabledInitially", "disabledLater", "rescue", "alreadyLoading", "failedRetry")) {
      val startup = DelegatedTrustStartup()
      val installs = mutableListOf<Set<String>>()
      var disabled = kind == "disabledInitially"
      var calls = 0
      startup.start(legacy.trust, true, { disabled }, {
        if (++calls == 1 || kind == "failedRetry") null else device.trust
      }) { installs += it.ids }
      disabled = kind == "disabledLater"
      startup.beforeLoad(kind !in listOf("rescue", "alreadyLoading"))
      disabled = false
      repeat(3) { startup.beforeLoad(true) }
      assertEquals(listOf(emptySet<String>()), installs)
      assertEquals(kind, when (kind) { "disabledInitially" -> 0; "failedRetry" -> 2; else -> 1 }, calls)
    }
  }

  @Test fun missingDelegationNeverVerifiesHealthyDeviceSlotsWithOnlyTheLegacyKey() {
    val root = tmp.newFolder("hot_slots")
    val time = ManualScheduler()
    fun manager(anchors: TrustAnchors) = HotBundleSlotManager(root, HotBundleVerifier(anchors), { time.now })
    fun HotBundleSlotManager.stageSignedBy(signer: TestSigner, id: String, index: Long) {
      val bytes = bundleBytes(id)
      assertTrue(stage(signer.envelope(id, bytes, index), bytes.stream()) is StageResult.Staged)
    }
    val initial = manager(device.trust)
    initial.stageSignedBy(device, "v1", 1)
    val v1 = initial.resolveForLaunch()
    assertTrue(initial.commitReady("v1", v1) is CommitResult.Committed)
    initial.stageSignedBy(device, "v2", 2)
    val pending = initial.state().pending
    assertNotNull(pending)
    val state = File(root, HotBundleSlotManager.STATE_FILE)
    val before = state.readBytes()

    // A provider created the process while the enrollment service was unavailable.
    val unavailable = DelegatedTrustStartup()
    var misses = 0
    lateinit var fallback: HotBundleSlotManager
    unavailable.start(legacy.trust, true, { false }, { misses++; null }) { fallback = manager(it) }
    assertTrue(unavailable.loaderEligible(debug = false) { false })
    unavailable.beforeLoad(true)
    assertFalse(unavailable.loaderEligible(debug = false) { fallback.enabled })
    time.advance(10)
    assertEquals(Slot.BUILTIN, fallback.resolveForLaunch().slot)
    assertArrayEquals("a missing signer must not drop pending or roll back active", before, state.readBytes())
    assertEquals(0, fallback.slotChecks.get())
    assertEquals(2, misses)

    // In a new process the device key arrives just before the first real host.
    val next = DelegatedTrustStartup()
    var reads = 0
    lateinit var restored: HotBundleSlotManager
    next.start(legacy.trust, true, { false }, { if (++reads == 2) device.trust else null }) {
      restored = manager(it)
    }
    next.beforeLoad(true)
    next.beforeLoad(true)
    assertEquals(2, reads)
    val v2 = restored.resolveForLaunch()
    assertEquals("v2", v2.buildId)
    assertEquals(pending, v2.slot)
    assertTrue(v2.trial)
    assertEquals(v1.slot, restored.state().lastGood)
    assertTrue(restored.commitReady("v2", v2) is CommitResult.Committed)
    restored.stageSignedBy(legacy, "v3", 3)
    assertEquals("v3", restored.resolveForLaunch().buildId)
  }

  @Test fun androidCanCreateAHostBeforeTheBrokerWithoutConsumingTheRetry() {
    val root = tmp.newFolder("cold-slots")
    val source = tmp.newFolder("source")
    val vendor = bundleBytes("v")
    val app = bundleBytes("a")
    File(source, "vendor.hbc").writeBytes(vendor)
    File(source, "app.hbc").writeBytes(app)
    val existing = HotBundleSlotManager(root, HotBundleVerifier(device.trust))
    assertTrue(existing.stageSplit(device.sign(device.splitPayload("split", vendor, app)), source) is StageResult.Staged)
    val state = File(root, HotBundleSlotManager.STATE_FILE)
    val before = state.readBytes()
    val startup = DelegatedTrustStartup()
    var broker = false
    var reads = 0
    var manager: HotBundleSlotManager? = null
    startup.start(legacy.trust, true, { false }, { reads++; device.trust.takeIf { broker } }) {
      manager = HotBundleSlotManager(root, HotBundleVerifier(it))
    }
    assertFalse(startup.loaderEligible(debug = true) { true })
    assertTrue("a host created without a key still needs a lazy loader",
      startup.loaderEligible(debug = false) { manager?.enabled == true })
    val loads = mutableListOf<String>()
    var plan: LaunchPlan? = null
    var delivered: LaunchPlan? = null
    val loader = HotBundleSplitLoader(null, {
      startup.beforeLoad(plan == null && delivered == null)
      plan ?: manager?.resolveForLaunch()?.also { plan = it }
    }, { delivered = it })
    assertEquals(1, reads)
    assertNull(manager)
    assertArrayEquals(before, state.readBytes())

    broker = true
    val recorder = object : JSBundleLoaderDelegate {
      override fun loadScriptFromAssets(assetManager: android.content.res.AssetManager, assetURL: String, loadSynchronously: Boolean) = fail()
      override fun loadScriptFromFile(fileName: String, sourceURL: String, loadSynchronously: Boolean) { loads += File(fileName).name }
      override fun loadSplitBundleFromFile(fileName: String, sourceURL: String) = fail()
      override fun setSourceURLs(deviceURL: String, remoteURL: String) {}
    }
    loader.loadScript(recorder)
    assertEquals(2, reads)
    assertEquals(listOf("vendor.hbc", "app.hbc"), loads)
    val launch = requireNotNull(delivered)
    assertEquals("split", launch.buildId)
    assertTrue(launch.trial)
    assertTrue(requireNotNull(manager).commitReady("split", launch) is CommitResult.Committed)
    loader.loadScript(recorder)
    assertEquals(2, reads)
    assertSame(launch, delivered)
  }

  @Test fun onlyOneConsumerCanRetryAndPublish() {
    val startup = DelegatedTrustStartup()
    val calls = AtomicInteger()
    val installs = AtomicInteger()
    startup.start(TrustAnchors.EMPTY, true, { false }, {
      if (calls.incrementAndGet() == 1) null else device.trust
    }) { installs.incrementAndGet() }
    val go = CountDownLatch(1)
    val workers = List(8) { thread { go.await(); startup.beforeLoad(true) } }
    go.countDown()
    workers.forEach { it.join() }
    assertEquals(2, calls.get())
    assertEquals(1, installs.get())
  }
}
