package org.agentos.agent.bridge

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MiniAppBridgeTest {
  private fun refused(code: String, slug: String = "focus-timer", message: String) {
    try {
      MiniAppBridge.request(slug, message)
      fail("Expected $code for $message")
    } catch (refused: MiniAppBridge.Refused) {
      assertEquals(message, code, refused.code)
    }
  }

  @Test fun everyCallIsBoundToTheOpenedSlug() {
    val set = MiniAppBridge.request("focus-timer", """{"id":1,"method":"set","key":"log","value":"[]"}""")
    assertEquals("storage/set", set.getString("operation"))
    val args = set.getJSONObject("args")
    assertEquals("focus-timer", args.getString("slug"))
    assertEquals("log", args.getString("key"))
    assertEquals("[]", args.getString("value"))
    assertEquals("storage/list", MiniAppBridge.request("focus-timer", """{"id":2,"method":"list","prefix":"pref:"}""").getString("operation"))
    assertFalse(MiniAppBridge.request("focus-timer", """{"id":3,"method":"list"}""").getJSONObject("args").has("prefix"))
  }

  @Test fun aPageCanNeverNameAnotherAppOrAction() {
    refused("UNSUPPORTED_PARAMETER", message = """{"id":1,"method":"get","key":"k","slug":"other-app"}""")
    refused("UNSUPPORTED_PARAMETER", message = """{"id":1,"method":"get","key":"k","operation":"publish"}""")
    refused("UNSUPPORTED_PARAMETER", message = """{"id":1,"method":"get","key":"k","action":"miniapps/publish"}""")
    refused("BRIDGE_METHOD_UNSUPPORTED", message = """{"id":1,"method":"publish","html":"x"}""")
    refused("BRIDGE_METHOD_UNSUPPORTED", message = """{"id":1,"method":"read"}""")
    refused("BRIDGE_METHOD_UNSUPPORTED", message = """{"id":1}""")
  }

  @Test fun malformedMessagesAreRefused() {
    refused("BRIDGE_REQUEST_INVALID", message = "not json")
    refused("BRIDGE_REQUEST_INVALID", message = """{"method":"get","key":"k"}""")
    refused("BRIDGE_REQUEST_INVALID", message = """{"id":0,"method":"get","key":"k"}""")
    refused("BRIDGE_REQUEST_INVALID", message = """{"id":1.5,"method":"get","key":"k"}""")
    refused("MINIAPP_STORAGE_KEY_INVALID", message = """{"id":1,"method":"get","key":"a b"}""")
    refused("MINIAPP_STORAGE_KEY_INVALID", message = """{"id":1,"method":"delete"}""")
    refused("MINIAPP_STORAGE_VALUE_INVALID", message = """{"id":1,"method":"set","key":"k","value":5}""")
    refused("MINIAPP_STORAGE_KEY_INVALID", message = """{"id":1,"method":"list","prefix":"a/b"}""")
    refused("MINIAPP_SLUG_INVALID", slug = "Bad", message = """{"id":1,"method":"list"}""")
    refused("BRIDGE_REQUEST_TOO_LARGE", message = "x".repeat(MiniAppBridge.MAX_MESSAGE + 1))
  }

  @Test fun repliesCarryOnlyTheResultOrACode() {
    val ok = JSONObject(MiniAppBridge.reply(7, """{"ok":true,"result":{"found":true,"value":"v"}}"""))
    assertTrue(ok.getBoolean("ok"))
    assertEquals(7, ok.getLong("id"))
    assertEquals("v", ok.getJSONObject("result").getString("value"))
    val error = JSONObject(MiniAppBridge.reply(8, """{"ok":false,"code":"MINIAPP_STORAGE_FULL","message":"MINIAPP_STORAGE_FULL"}"""))
    assertEquals("MINIAPP_STORAGE_FULL", error.getString("code"))
    assertFalse(error.has("message"))
    assertEquals("GATEWAY_UNAVAILABLE", JSONObject(MiniAppBridge.reply(9, "garbage")).getString("code"))
    assertEquals("GATEWAY_UNAVAILABLE", JSONObject(MiniAppBridge.reply(9, """{"ok":false,"code":"lower case"}""")).getString("code"))
  }

  @Test fun slugsFollowTheLibraryRule() {
    for (slug in listOf("focus-timer", "ab", "x".repeat(28))) assertTrue(slug, MiniAppBridge.isSlug(slug))
    for (slug in listOf("a", "A-b", "1ab", "ab-", "a--b", "../x", "x".repeat(29))) assertFalse(slug, MiniAppBridge.isSlug(slug))
    assertEquals(0, MiniAppBridge.id("{}"))
    assertEquals(5, MiniAppBridge.id("""{"id":5}"""))
  }
}
