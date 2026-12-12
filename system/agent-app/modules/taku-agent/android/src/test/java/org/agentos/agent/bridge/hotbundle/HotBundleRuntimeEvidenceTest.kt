package org.agentos.agent.bridge.hotbundle

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HotBundleRuntimeEvidenceTest {
  @get:Rule val tmp = TemporaryFolder()
  private val signer = TestSigner()
  private val clock = ManualScheduler()
  private fun manager(root: File = tmp.newFolder(), trust: TrustAnchors = signer.trust) =
    HotBundleSlotManager(root, HotBundleVerifier(trust), { clock.now })

  @Test fun noManagerIsDistinctFromAnInstalledHostWithoutTrust() {
    val uninitialized = readRuntimeEvidence(null, null, null) { true }
    assertEquals("uninitialized", uninitialized.getString("state"))
    assertTrue(uninitialized.isNull("enabled"))
    assertTrue(uninitialized.isNull("trustedKeys"))
    val host = manager(trust = TrustAnchors.EMPTY)
    File(host.root, "auto_cut").createNewFile()
    val loaded = readRuntimeEvidence(host, null, null) { true }
    assertEquals("loaded", loaded.getString("state"))
    assertFalse(loaded.getBoolean("enabled"))
    assertFalse(loaded.getBoolean("autoCut"))
    assertEquals(0, loaded.getJSONArray("trustedKeys").length())
    assertTrue(loaded.isNull("plan"))
    val builtin = host.resolveForLaunch()
    val fallback = host.runtimeEvidence(builtin, builtin).getJSONObject("plan")
    assertTrue(fallback.isNull("buildId"))
    assertTrue(fallback.isNull("committed"))
  }

  @Test fun optInRequiresARealDirectoryAndRegularFileAndRespectsDisabled() {
    val host = manager()
    val flag = File(host.root, "auto_cut")
    assertFalse(host.autoCutAllowed)
    assertTrue(flag.mkdir())
    assertFalse(host.autoCutAllowed)
    assertTrue(flag.delete())
    Files.createSymbolicLink(flag.toPath(), tmp.newFile().toPath())
    assertFalse(host.autoCutAllowed)
    assertTrue(flag.delete())
    assertTrue(flag.createNewFile())
    assertTrue(host.autoCutAllowed)
    val link = Files.createSymbolicLink(tmp.root.toPath().resolve("linked-root"), host.root.toPath())
    assertFalse(manager(link.toFile()).autoCutAllowed)
    assertTrue(File(host.root, "disabled").createNewFile())
    assertFalse(host.autoCutAllowed)
    val disabled = host.runtimeEvidence(null, null)
    assertFalse(disabled.getBoolean("enabled"))
    assertFalse(disabled.getBoolean("autoCut"))
  }

  @Test fun removingDisabledDoesNotInstallTheRuntimeThatWasSkippedAtStartup() {
    val host = manager()
    File(host.root, "auto_cut").createNewFile()
    val disabled = File(host.root, "disabled")
    disabled.createNewFile()
    fun status(coordinator: Boolean, trigger: Boolean, watcher: Boolean) =
      readRuntimeEvidence(host, null, null, coordinator, trigger, watcher) { true }
    assertFalse(status(true, true, true).getBoolean("autoCutReady"))
    assertTrue(disabled.delete())
    assertTrue(status(false, false, false).getBoolean("autoCut"))
    assertFalse(status(false, true, true).getBoolean("autoCutReady"))
    assertFalse(status(true, false, true).getBoolean("autoCutReady"))
    assertFalse(status(true, true, false).getBoolean("autoCutReady"))
    assertTrue(status(true, true, true).getBoolean("autoCutReady"))
  }

  @Test fun onlyMatchingDeliveryCanReportCommitAndNoPrivateFieldsEscape() {
    val host = manager()
    val bytes = bundleBytes("alpha")
    assertTrue(host.stage(signer.envelope("alpha", bytes), bytes.stream()) is StageResult.Staged)
    val selected = host.resolveForLaunch()
    val before = host.runtimeEvidence(selected, null)
    assertEquals(setOf("schema", "state", "enabled", "trustedKeys", "hostAbi", "autoCut", "plan"), before.keys().asSequence().toSet())
    assertEquals("haipro.live-runtime/1", before.getString("schema"))
    assertEquals(signer.keyId, before.getJSONArray("trustedKeys").getString(0))
    assertEquals(HotBundleAbi.HOST, before.getInt("hostAbi"))
    assertFalse(before.toString().contains(host.root.path))
    val p = before.getJSONObject("plan")
    assertEquals(setOf("buildId", "layout", "launchAt", "delivered", "committed"), p.keys().asSequence().toSet())
    assertEquals("alpha", p.getString("buildId"))
    assertFalse(p.getBoolean("delivered"))
    assertTrue(p.isNull("committed"))
    val trial = host.runtimeEvidence(selected, selected).getJSONObject("plan")
    assertTrue(trial.getBoolean("delivered"))
    assertFalse(trial.getBoolean("committed"))
    assertTrue(host.commitReady("alpha", selected) is CommitResult.Committed)
    assertTrue(host.runtimeEvidence(selected, selected).getJSONObject("plan").getBoolean("committed"))
    clock.advance(5)
    val restarted = host.resolveForLaunch()
    assertTrue(host.runtimeEvidence(restarted, selected).getJSONObject("plan").isNull("committed"))
    assertTrue(host.runtimeEvidence(selected, selected).getJSONObject("plan").isNull("committed"))
    assertTrue(host.runtimeEvidence(restarted, restarted).getJSONObject("plan").getBoolean("committed"))
  }

  @Test fun aTransitionOrDamagedFileCannotConfirmACommitOrTriggerRecoveryWrites() {
    val host = manager()
    val bytes = bundleBytes("test")
    host.stage(signer.envelope("test", bytes), bytes.stream())
    val plan = host.resolveForLaunch()
    assertEquals("unknown", readRuntimeEvidence(host, plan, plan) { false }.getString("state"))
    val file = File(host.root, HotBundleSlotManager.STATE_FILE)
    file.writeText("corrupt sentinel")
    val unknown = readRuntimeEvidence(host, plan, plan) { true }
    assertEquals("unknown", unknown.getString("state"))
    assertTrue(unknown.isNull("plan"))
    assertFalse(unknown.toString().contains("sentinel"))
    assertFalse(File(host.root, file.name + ".corrupt").exists())
  }
}
