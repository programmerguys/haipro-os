package org.agentos.agent.bridge.regions

import org.junit.Assert.*
import org.junit.Test

class RegionDragFenceTest {
  private val key = RegionDragKey("cap.example","abc",1L,2L,"move",3L)

  @Test fun onlyTheSameProgramAndStrokeCanReuseAnIsolate() {
    val f = RegionDragFence()
    assertTrue(f.begin(key, "code", 1))
    assertThrows(IllegalStateException::class.java) { f.begin(key, "code", 2) }
    f.finish()
    assertFalse(f.begin(key, "code", 3))
    f.finish()
    for (other in listOf(key.copy(target="cap.b"), key.copy(version="def"), key.copy(view=2),
      key.copy(epoch=3), key.copy(hit="other"), key.copy(generation=4))) {
      assertThrows(IllegalStateException::class.java) { f.begin(other, "code", 5) }
    }
    assertThrows(IllegalStateException::class.java) { f.begin(key, "other program", 5) }
  }

  @Test fun cancellationBlocksDelayedResponseAndFutureSamples() {
    val f = RegionDragFence()
    f.begin(key,"a",0)
    f.close()
    assertThrows(IllegalStateException::class.java) { f.finish() }
    assertThrows(IllegalStateException::class.java) { f.begin(key,"a",1) }
  }

  @Test fun rotateBeforeHardAgeIdleAndCountLimits() {
    val f = RegionDragFence()
    fun next(now: Long) = f.begin(key,"a",now).also { f.finish() }
    assertTrue(next(0))
    assertTrue(next(2200))
    repeat(9) { assertFalse(next(3200L + it*1000L)) }
    assertTrue(next(12201))
    repeat(RegionDragFence.MAX_SAMPLES - 1) { assertFalse(next(12202L + it)) }
    assertTrue(next(14100))
  }

  @Test fun recurringRepliesMustUseTheSameIsolatedPeer() {
    val p = RegionPeer()
    assertFalse(p.accepts(false, 7, 12))
    assertFalse(p.accepts(true,7,0))
    assertTrue(p.accepts(true,8,14))
    assertFalse(p.accepts(true,7,14))
    assertFalse(p.accepts(true,8,12))
    assertFalse(p.accepts(false,8,14))
    assertTrue(p.accepts(true,8,14))
  }

  @Test fun priorWatchdogCannotKillNextSampleAndTimeoutCannotBeExtended() {
    val d = RegionDeadline(100)
    assertTrue(d.admit(101))
    val a=d.arm(102,1500)
    val idle=d.arm(115,2500)
    assertFalse(d.expire(a))
    assertTrue(d.admit(120))
    val b=d.arm(120,1500)
    assertFalse(d.expire(idle))
    assertThrows(IllegalStateException::class.java) { d.arm(1620,2500) }
    assertTrue(d.expire(b))
    assertFalse(d.expire(b))
    assertFalse(d.admit(1621))
  }

  @Test fun absoluteLimitWinsEvenOnBusyStroke() {
    val d = RegionDeadline(0)
    val ticket=d.arm(RegionDragFence.MAX_AGE_MS - 3, 1500)
    assertEquals(3L, ticket.delay)
    assertFalse(d.admit(RegionDragFence.MAX_AGE_MS))
    assertTrue(d.expire(ticket))
  }

  @Test fun serviceLimitsSamplesEvenIfHostForgetsToRotate() {
    val d = RegionDeadline(0)
    repeat(RegionDragFence.MAX_SAMPLES) { assertTrue(d.admit(it.toLong())) }
    assertFalse(d.admit(1000))
  }
}
