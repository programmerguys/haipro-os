// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.regions

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class RegionEvaluatorTest {
  @Test fun utf8BoundaryIsBytesAtBothEndsAndDropsMalformedData() {
    val exact = "界".repeat(21845) + "!"
    val encoded = RegionWire.encode(exact)
    assertEquals(65536, encoded.size)
    assertEquals(exact, RegionWire.decode(encoded))
    assertNull(RegionWire.decode(encoded + 0))
    assertNull(RegionWire.decode(null))
    assertNull(RegionWire.decode(byteArrayOf()))
    assertNull(RegionWire.decode(byteArrayOf(0xc3.toByte(), 0x28)))
    for (text in listOf("", exact + "x", "personal text\uD800", "a".repeat(65537))) {
      val error = assertThrows(IllegalStateException::class.java) { RegionWire.encode(text) }
      assertEquals("REGION_INPUT", error.message)
    }
  }

  @Test fun inputsKeepCodeAndDataSeparateIncludingUnicodeAndLiteralPunctuation() {
    val program = "(input) => ({text: input.label + ';'})"
    assertArrayEquals(program.toByteArray(), RegionWire.program("  $program;\n"))
    val data = """{"label":"🌞');throw 1;//"}"""
    assertEquals(data, RegionWire.decode(RegionWire.encode(data)))
    for (text in listOf(";", "\n\t ", " ".repeat(65537) + program)) {
      assertThrows(IllegalStateException::class.java) { RegionWire.program(text) }
    }
  }
}
