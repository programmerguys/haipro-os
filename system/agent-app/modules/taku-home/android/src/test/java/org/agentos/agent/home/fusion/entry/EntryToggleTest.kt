// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion.entry

import com.haipro.live.policy.Builtins
import com.haipro.live.policy.PolicySlot
import com.haipro.live.policy.PortSpec
import org.agentos.agent.home.fusion.core.FusionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Red line R10 (contract §2.8): the two entry components follow `fusion.entry.params`; off means disabled. */
class EntryToggleTest {
  private class FakeComponents : EntryToggle.Components {
    val state = HashMap<String, Boolean>()
    val writes = ArrayList<Pair<String, Boolean>>()
    override fun enabled(component: String): Boolean? = state[component]
    override fun set(component: String, enabled: Boolean) { state[component] = enabled; writes += component to enabled }
  }

  /** The entry port with [processText] / [share] (a pushed table, as `policy/put` would deliver it). */
  private fun policy(processText: Boolean, share: Boolean): FusionPolicy {
    val table = String(Builtins.table(FusionPolicy.ENTRY_PARAMS), Charsets.UTF_8)
      .replace(Regex("\"processText\"\\s*:\\s*true"), "\"processText\": $processText")
      .replace(Regex("\"share\"\\s*:\\s*true"), "\"share\": $share")
    return FusionPolicy { id -> PolicySlot.fixed(PortSpec.parse(Builtins.port(id)), (if (id == FusionPolicy.ENTRY_PARAMS) table else String(Builtins.table(id), Charsets.UTF_8)).toByteArray()) }
  }

  @Test fun builtInTableEnablesBothEntries() {
    val components = FakeComponents()
    val toggle = EntryToggle(components, FusionPolicy.builtin())
    assertEquals(EntryToggle.Wanted(processText = true, share = true), toggle.wanted())
    assertEquals(2, toggle.apply().size)
    assertEquals(true, components.state[EntryToggle.PROCESS_TEXT])
    assertEquals(true, components.state[EntryToggle.SHARE])
  }

  @Test fun falseDisablesTheComponentAndTheManifestDefaultCountsAsDisabled() {
    val components = FakeComponents()
    // Nothing set yet = manifest default (disabled): turning both off writes nothing.
    assertTrue(EntryToggle(components, policy(processText = false, share = false)).apply().isEmpty())
    components.state[EntryToggle.PROCESS_TEXT] = true
    components.state[EntryToggle.SHARE] = true
    val changes = EntryToggle(components, policy(processText = false, share = true)).apply()
    assertEquals(listOf(EntryToggle.PROCESS_TEXT to false), changes)
    assertFalse(components.state.getValue(EntryToggle.PROCESS_TEXT))
    assertTrue(components.state.getValue(EntryToggle.SHARE))
    EntryToggle(components, policy(processText = true, share = false)).apply()
    assertEquals(EntryToggle.Wanted(processText = true, share = false), EntryToggle(components, FusionPolicy.builtin()).current())
  }

  @Test fun applyIsIdempotentAndBurstsConvergeOnTheLastTable() {
    val components = FakeComponents()
    var last = false
    repeat(20) { i ->
      last = i % 2 == 0
      EntryToggle(components, policy(processText = last, share = !last)).apply()
    }
    assertEquals(last, components.state[EntryToggle.PROCESS_TEXT] ?: false)
    assertEquals(!last, components.state[EntryToggle.SHARE] ?: false)
    val before = components.writes.size
    EntryToggle(components, policy(processText = last, share = !last)).apply()
    assertEquals("a second apply of the same table writes nothing", before, components.writes.size)
  }

  @Test fun theComponentNamesAreTheManifestOnes() {
    assertEquals("org.agentos.agent.home.fusion.entry.FusionProcessTextActivity", FusionProcessTextActivity::class.java.name)
    assertEquals(EntryToggle.PROCESS_TEXT, FusionProcessTextActivity::class.java.name)
    assertEquals(EntryToggle.SHARE, FusionShareActivity::class.java.name)
  }
}
