// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.hotbundle

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Live-OS B3 (spec §5.8, DoD ②): the manifests in flavors/haipro/tests/fixtures/liveos-hotpatch are byte for byte
 * what the broker's HotPatchSigner writes (test-liveos-hotpatch-host.sh checks that) and what hot-bundle-publish.py
 * writes (generate.py --check). Here the phone's own verifier and slot manager take them: the base, the device-signed
 * overlay on it, and the back-to-base build whose only delivered file is the app layer.
 */
class HotPatchGoldenVerifyTest {
  @get:Rule val tmp = TemporaryFolder()
  private var now = 3_000_000L

  private val fixtures: File by lazy {
    var dir: File? = File("").absoluteFile
    while (dir != null && !File(dir, "flavors/haipro/tests/fixtures/liveos-hotpatch").isDirectory) dir = dir.parentFile
    File(requireNotNull(dir) { "repository root not found" }, "flavors/haipro/tests/fixtures/liveos-hotpatch")
  }

  private fun fx(rel: String) = File(fixtures, rel)

  private fun source(vararg files: Pair<String, File>): File = tmp.newFolder().apply {
    files.forEach { (name, from) -> from.copyTo(File(this, name)) }
  }

  @Test fun deviceSignedManifestsVerifyAndStage() {
    val trust = TrustAnchors.parse(fx("trust.json").readText())
    val verifier = HotBundleVerifier(trust)
    val overlay = verifier.verifyEnvelope(fx("signed/overlay/manifest.json").readBytes())
    assertEquals("hp-2-fixture", overlay.buildId)
    assertEquals(HotBundleManifest.LAYOUT_OVERLAY, overlay.layout)
    assertEquals("hp-fixture-base", overlay.baseBuildId)
    assertEquals(listOf("vendor.hbc", "overlay.hbc", "app.hbc"), overlay.files.map { it.name })
    val reset = verifier.verifyEnvelope(fx("signed/reset/manifest.json").readBytes())
    assertEquals(HotBundleManifest.LAYOUT_SPLIT, reset.layout)
    assertEquals(listOf("reuse", "reuse"), reset.patches.map { it.codec })

    val m = HotBundleSlotManager(File(tmp.root, "hot_slots"), verifier, { now }, splitSupported = { true })
    val base = m.stageSplit(fx("signed/base/manifest.json").readBytes(), fx("signed/base"))
    assertTrue("$base", base is StageResult.Staged)
    now += 10
    m.resolveForLaunch()
    assertTrue(m.commitReady("hp-fixture-base") is CommitResult.Committed)

    // The overlay ships alone; vendor and app are reused from the base slot (lineage hp-fixture-base).
    val staged = m.stageSplit(fx("signed/overlay/manifest.json").readBytes(), source("overlay.hbc" to fx("signed/overlay/overlay.hbc")))
    assertTrue("$staged", staged is StageResult.Staged)
    now += 10
    assertEquals(listOf("vendor.hbc", "overlay.hbc", "app.hbc"), m.resolveForLaunch().layers.map { File(it).name })
    assertTrue(m.commitReady("hp-2-fixture") is CommitResult.Committed)

    // Back to base: v2, both layers reuse; the delivered app.hbc (a hard link on the phone) is what triggers staging.
    val back = m.stageSplit(fx("signed/reset/manifest.json").readBytes(), source("app.hbc" to fx("base/app.hbc")))
    assertTrue("$back", back is StageResult.Staged)
    now += 10
    assertEquals(listOf("vendor.hbc", "app.hbc"), m.resolveForLaunch().layers.map { File(it).name })
    assertTrue(m.commitReady("hp-3-base") is CommitResult.Committed)
  }
}
