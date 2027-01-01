package org.agentos.agent.home.island

import org.agentos.agent.home.assistant.TakuLiveTask.State
import org.agentos.agent.home.island.TakuLiveTaskMotion.Act
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TakuLiveTaskMotionTest {
  private val motion = TakuLiveTaskMotion()

  @Test fun theCommandOpensTheCardAndTheGoodNewsIsReadBeforeItCloses() {
    motion.state(State.SENDING, 0)
    assertTrue(motion.wantsCard(0))
    motion.opened(200, byUser = false)
    motion.state(State.RUNNING, 900)
    assertFalse(motion.settled)
    assertNull(motion.due(2_999))
    assertEquals(Act.CLOSE, motion.due(3_000))
    motion.closed(3_000)
    assertTrue(motion.settled)
    assertNull("a running task stays", motion.next())
  }

  @Test fun aSlowWorkerKeepsTheCardOpenUntilItHasTakenTheTask() {
    motion.state(State.SENDING, 0)
    motion.opened(200, byUser = false)
    assertNull(motion.due(5_000))
    motion.state(State.RUNNING, 5_000)
    assertNull(motion.due(5_000 + TakuLiveTaskMotion.READ_MS - 1))
    assertEquals(Act.CLOSE, motion.due(5_000 + TakuLiveTaskMotion.READ_MS))
  }

  @Test fun takenAfterTheCardHadClosedItOpensOnceMore() {
    motion.state(State.SENDING, 0)
    motion.opened(0, byUser = false)
    motion.closed(TakuLiveTaskMotion.SENDING_MS)
    assertFalse("nothing was sent yet", motion.settled)
    motion.state(State.RUNNING, 9_000)
    assertTrue(motion.wantsCard(9_000))
  }

  @Test fun notWhenTheUserHasPutItAway() {
    motion.state(State.SENDING, 0)
    motion.opened(0, byUser = false)
    motion.closed(700)
    motion.state(State.RUNNING, 900)
    assertFalse(motion.wantsCard(900))
    motion.state(State.DONE, 60_000)
    assertTrue("the answer is news again", motion.wantsCard(60_000))
  }

  @Test fun theAnswerOpensTheCardAndLeavesTheIslandLater() {
    motion.state(State.RUNNING, 0)
    motion.opened(0, byUser = false)
    motion.closed(2_800)
    motion.state(State.DONE, 60_000)
    motion.opened(60_200, byUser = false)
    assertNull(motion.due(64_699))
    assertEquals(Act.CLOSE, motion.due(64_700))
    motion.closed(64_700)
    assertNull(motion.due(84_699))
    assertEquals(Act.LEAVE, motion.due(84_700))
  }

  @Test fun onTheLockScreenTheCapsuleHasToDoAndStillLeaves() {
    motion.state(State.RUNNING, 0)
    motion.refused()
    assertFalse(motion.wantsCard(0))
    motion.state(State.FAILED, 1_000)
    motion.refused()
    assertEquals(Act.LEAVE, motion.due(61_000))
  }

  @Test fun newsThatWaitedTooLongIsNone() {
    motion.state(State.DONE, 0)
    assertTrue(motion.wantsCard(TakuLiveTaskMotion.STALE_MS))
    assertFalse(motion.wantsCard(TakuLiveTaskMotion.STALE_MS + 1))
  }

  @Test fun aCardThatTheUserOpenedStaysLongerAndSaysThatItIsAtWork() {
    motion.state(State.RUNNING, 0)
    motion.refused()
    motion.opened(10_000, byUser = true)
    assertTrue(motion.settled)
    assertNull(motion.due(15_999))
    assertEquals(Act.CLOSE, motion.due(16_000))
  }

  @Test fun theSameStateAgainIsNoNews() {
    motion.state(State.RUNNING, 0)
    motion.opened(0, byUser = false)
    motion.closed(2_800)
    motion.state(State.RUNNING, 5_000)
    assertFalse(motion.wantsCard(5_000))
  }

  @Test fun aFailureBeforeAnybodyTookItWasNeverAccepted() {
    motion.state(State.SENDING, 0)
    motion.state(State.FAILED, 900)
    assertFalse(motion.accepted)
  }
}
