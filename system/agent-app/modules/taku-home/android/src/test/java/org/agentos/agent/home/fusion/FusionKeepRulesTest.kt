// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.fusion

import android.app.Application
import java.io.File
import java.lang.reflect.Modifier
import org.agentos.agent.bridge.fusion.FusionInstaller
import org.agentos.agent.home.fusion.core.FusionHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The R8 keep rules Fusion's by-name loading depends on (the Pixel 9 release round: without them `fusion/state` said
 * "not installed" and no part ran, while every debug build and JVM test passed). Pins the rule text in
 * modules/taku-agent/android/consumer-rules.pro against the real class names, so renaming a class, moving a package or
 * adding a part kept by another mechanism fails here instead of on a device.
 */
class FusionKeepRulesTest {
  private val rules: String = generateSequence(File("").absoluteFile) { it.parentFile }
    .map { File(it, "modules/taku-agent/android/consumer-rules.pro") }.first { it.isFile }
    .readLines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")

  /** The body of the `-keep class <selector> { … }` rule, or null when there is none. */
  private fun keepBody(selector: String): String? =
    Regex("""-keep class ${Regex.escape(selector)}\s*\{([^}]*)\}""").find(rules)?.groupValues?.get(1)

  @Test fun theInstallerStartsTheRealHostClass() {
    assertEquals(FusionHost::class.java.name, FusionInstaller.HOST_CLASS)
  }

  @Test fun theHostIsKeptWithWhatTheInstallerCalls() {
    val body = keepBody(FusionHost::class.java.name)
    assertNotNull("consumer-rules.pro keeps ${FusionHost::class.java.name}", body)
    assertTrue(body!!, body.contains("public static ** INSTANCE;"))
    assertTrue(body, body.contains("public void install(android.app.Application);"))
    // What FusionInstaller.startHost reflects on is really there.
    assertTrue(Modifier.isStatic(FusionHost::class.java.getField("INSTANCE").modifiers))
    FusionHost::class.java.getMethod("install", Application::class.java)
  }

  @Test fun everyPartIsKeptWithWhatTheHostCalls() {
    val part = FusionHost.Part::class.java
    val body = keepBody("* implements ${part.name}")
    assertNotNull("consumer-rules.pro keeps every ${part.name}", body)
    assertTrue(body!!, body.contains("<init>();"))
    assertTrue(body, body.contains("public static ** INSTANCE;"))
  }

  @Test fun everyListedPartIsARealPartTheRuleCovers() {
    for (name in FusionHost.PARTS) {
      val type = Class.forName("org.agentos.agent.home.fusion.$name", false, javaClass.classLoader)
      assertTrue("$name implements FusionHost.Part (so the implements-rule keeps it)", FusionHost.Part::class.java.isAssignableFrom(type))
      val loadable = runCatching { type.getField("INSTANCE") }.isSuccess || runCatching { type.getDeclaredConstructor() }.isSuccess
      assertTrue("$name has INSTANCE or a no-argument constructor", loadable)
    }
  }
}
