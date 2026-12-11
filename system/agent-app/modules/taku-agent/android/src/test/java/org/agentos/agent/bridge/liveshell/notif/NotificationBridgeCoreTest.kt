package org.agentos.agent.bridge.liveshell.notif

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationBridgeCoreTest {
  private var granted = true
  private val core = NotificationBridgeCore(object : NotificationAccess {
    override fun permissionGranted() = granted
  }, maxRecords = 3)

  private class FakePort : ListenerPort {
    val calls = mutableListOf<String>()
    var openAnswer = true
    var throwOnOpen: RuntimeException? = null
    override fun open(key: String): Boolean { throwOnOpen?.let { throw it }; calls += "open:$key"; return openAnswer }
    override fun dismiss(key: String) { calls += "dismiss:$key" }
    override fun reply(key: String, text: String): Boolean { calls += "reply:$key:$text"; return true }
  }

  private fun record(key: String, postTime: Long = 0, ongoing: Boolean = false, clearable: Boolean = true,
                     openable: Boolean = true, replyable: Boolean = false) = NotifRecord(
    key = key, packageName = "com.tencent.mm", appLabel = "WeChat", title = "t-$key", text = "body", subText = null,
    postTime = postTime, category = null, channelId = null, groupKey = null, groupSummary = false,
    ongoing = ongoing, clearable = clearable, openable = openable, replyable = replyable,
  )

  @Suppress("UNCHECKED_CAST")
  private fun keys(): List<String> = (core.listActive()["notifications"] as List<Map<String, Any?>>).map { it["key"] as String }

  @Test fun `without access the list is empty, flagged, and nothing is acted on`() {
    val port = FakePort()
    core.attach(port, listOf(record("a")))
    granted = false
    val answer = core.listActive()
    assertEquals(false, answer["permissionGranted"])
    assertEquals(emptyList<Any>(), answer["notifications"])
    assertEquals(NotificationBridgeCore.NOTIF_PERMISSION, core.open("a").code)
    assertEquals(NotificationBridgeCore.NOTIF_PERMISSION, core.dismiss("a").code)
    assertEquals(NotificationBridgeCore.NOTIF_PERMISSION, core.reply("a", "hi").code)
    assertTrue(port.calls.isEmpty())
    // A revoked grant drops the content it held: granting again shows nothing until the listener re-attaches.
    granted = true
    assertEquals(emptyList<String>(), keys())
  }

  @Test fun `a grant check that throws counts as no access`() {
    val broken = NotificationBridgeCore(object : NotificationAccess {
      override fun permissionGranted(): Boolean = throw SecurityException("settings")
    })
    assertEquals(false, broken.listActive()["permissionGranted"])
  }

  @Test fun `granted but not yet connected answers an empty connected-false snapshot and DISCONNECTED actions`() {
    val answer = core.listActive()
    assertEquals(true, answer["permissionGranted"])
    assertEquals(false, answer["connected"])
    assertEquals(NotificationBridgeCore.NOTIF_DISCONNECTED, core.open("a").code)
  }

  @Test fun `ongoing first, then newest first, and the cap drops the oldest`() {
    core.attach(FakePort(), listOf(record("old", 1), record("music", 2, ongoing = true), record("new", 5)))
    assertEquals(listOf("music", "new", "old"), keys())
    core.posted(record("newer", 9))
    assertEquals(listOf("music", "newer", "new"), keys())
    core.removed("music")
    assertEquals(listOf("newer", "new"), keys())
  }

  @Test fun `a re-posted notification replaces its record`() {
    core.attach(FakePort(), listOf(record("a", 1)))
    core.posted(record("a", 7).copy(title = "updated"))
    @Suppress("UNCHECKED_CAST")
    val only = (core.listActive()["notifications"] as List<Map<String, Any?>>).single()
    assertEquals("updated", only["title"])
    assertEquals(7.0, only["postTime"])
  }

  @Test fun `actions respect what the record allows`() {
    val port = FakePort()
    core.attach(port, listOf(record("a", replyable = true), record("pinned", clearable = false, openable = false)))
    assertTrue(core.open("a").ok)
    assertTrue(core.dismiss("a").ok)
    assertTrue(core.reply("a", "  on my way  ").ok)
    assertEquals(listOf("open:a", "dismiss:a", "reply:a:on my way"), port.calls)
    assertEquals(NotificationBridgeCore.NOTIF_NOT_CLEARABLE, core.dismiss("pinned").code)
    assertEquals(NotificationBridgeCore.NOTIF_NOT_OPENABLE, core.open("pinned").code)
    assertEquals(NotificationBridgeCore.NOTIF_NO_REPLY, core.reply("pinned", "x").code)
    assertEquals(NotificationBridgeCore.NOTIF_NOT_FOUND, core.open("gone").code)
    assertEquals(NotificationBridgeCore.NOTIF_NOT_FOUND, core.open(null).code)
  }

  @Test fun `reply text must be non-blank and bounded`() {
    core.attach(FakePort(), listOf(record("a", replyable = true)))
    assertEquals(NotificationBridgeCore.NOTIF_BAD_TEXT, core.reply("a", "   ").code)
    assertEquals(NotificationBridgeCore.NOTIF_BAD_TEXT, core.reply("a", null).code)
    assertEquals(NotificationBridgeCore.NOTIF_BAD_TEXT, core.reply("a", "x".repeat(NotificationBridgeCore.MAX_REPLY_CHARS + 1)).code)
  }

  @Test fun `a port that throws or refuses answers a code, never an exception`() {
    val port = FakePort()
    core.attach(port, listOf(record("a")))
    port.openAnswer = false
    assertEquals(NotificationBridgeCore.NOTIF_NOT_OPENABLE, core.open("a").code)
    port.throwOnOpen = IllegalStateException("dead intent")
    assertEquals(NotificationBridgeCore.NOTIF_FAILED, core.open("a").code)
  }

  @Test fun `listeners hear every visible change and a stale detach is ignored`() {
    var heard = 0
    core.addListener { heard++ }
    val first = FakePort()
    val second = FakePort()
    core.attach(first, emptyList())
    core.posted(record("a"))
    core.removed("a")
    core.removed("a")
    assertEquals(3, heard)
    core.attach(second, emptyList())
    core.detach(first)
    assertTrue(core.connected)
    core.detach(second)
    assertFalse(core.connected)
    assertEquals(5, heard)
  }

  @Test fun `a listener that throws does not stop the others`() {
    var heard = 0
    core.addListener { throw IllegalStateException("bad js") }
    core.addListener { heard++ }
    core.posted(record("a"))
    assertEquals(1, heard)
  }
}
