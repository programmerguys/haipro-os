package org.agentos.agent.home.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SingleHomePressTest {
  @Test fun closeAndReopenUseDifferentDistances() {
    assertEquals(400L, SingleHomePress.HOLD_MS)
    assertFalse(SingleHomePress.cancel(false, 63.99f))
    assertTrue(SingleHomePress.cancel(false, 64f))
    assertTrue(SingleHomePress.cancel(true, 58f))
    assertFalse(SingleHomePress.cancel(true, 48f))
    assertFalse(SingleHomePress.cancel(false, -30f))
  }

  @Test fun absentGeometryCancelsInsteadOfOpeningTheComposer() {
    assertTrue(SingleHomePress.cancel(false, Float.NaN))
    assertTrue(SingleHomePress.cancel(true, Float.POSITIVE_INFINITY))
  }
}
