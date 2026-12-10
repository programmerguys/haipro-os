// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.fusion

import android.os.FileObserver
import java.io.File
import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The R8 rules that keep the shared observer's FileObserver strongly reachable in a release build. The Pixel 9
 * release round had a watch that every JVM test and debug build kept, while R8 deleted the one field that held the
 * observer (write-only in production), so the first GC finalized it and the inotify watch was gone about 300 ms
 * after start. These tests pin the rule text in consumer-rules.pro against the real fields, so renaming one fails
 * here instead of on a device.
 */
class SharedDirectoryObserverKeepRulesTest {
  private val rules: String = generateSequence(File("").absoluteFile) { it.parentFile }
    .map { File(it, "modules/taku-agent/android/consumer-rules.pro") }
    .plus(generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "consumer-rules.pro") })
    .first { it.isFile }
    .readLines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")

  private fun keepMembers(selector: String): String? =
    Regex("""-keepclassmembers class ${Regex.escape(selector)}\s*\{([^}]*)\}""").find(rules)?.groupValues?.get(1)

  @Test fun everyFileObserverFieldIsKept() {
    val body = keepMembers("*")
    assertNotNull("consumer-rules.pro keeps FileObserver fields in every class", body)
    assertTrue(body!!, body.contains("android.os.FileObserver *;"))
    // The platform watch really holds its observer in a FileObserver field, so that rule covers it.
    val watch = Class.forName(SharedDirectoryObserver::class.java.name + "\$AndroidWatch")
    assertTrue(watch.declaredFields.any { it.type == FileObserver::class.java && !Modifier.isStatic(it.modifiers) })
  }

  @Test fun theChainFromTheObjectToTheWatchIsKept() {
    val owner = SharedDirectoryObserver::class.java
    val entries = owner.getDeclaredField("entries")
    val body = keepMembers(owner.name)
    assertNotNull("consumer-rules.pro keeps ${owner.name}.entries", body)
    assertTrue(body!!, body.contains("${entries.type.name} entries;"))

    val entry = SharedDirectoryObserver.Entry::class.java
    val watch = entry.getDeclaredField("watch")
    assertEquals(SharedDirectoryObserver.Watch::class.java, watch.type)
    val entryBody = keepMembers(entry.name)
    assertNotNull("consumer-rules.pro keeps ${entry.name}.watch", entryBody)
    assertTrue(entryBody!!, entryBody.contains("${watch.type.name} watch;"))
  }
}
