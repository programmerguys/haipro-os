package org.agentos.agent.bridge.regions

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RegionScheduleTest {
  private val now = 1_800_000_000_000L
  private fun config(minutes: Any) = JSONObject().put("minutes", minutes)
  private fun notice(title: String) = JSONObject().put("title", title)
  private fun output(obj: Any) = JSONObject().put("notice", obj)
  private fun rejected(code: String, block: () -> Unit) {
    assertEquals(code, assertThrows(IllegalArgumentException::class.java) { block() }.message)
  }

  @Test fun noDeliveryWithoutExplicitOptIn() {
    assertEquals(0, RegionSchedule.normalize(JSONObject()).length())
    assertEquals("none", RegionSchedule.normalize(config(15)).getString("delivery"))
    assertNull(RegionSchedule.notice(output(notice("private").put("delivery", "island")), "none", now))
  }

  @Test fun signedConfigStrictlyBoundsAndroidJobs() {
    for (v in listOf(15, 60, 1440)) for (mode in listOf("none", "notification", "island")) {
      val parsed = RegionSchedule.normalize(config(v).put("delivery", mode))
      assertEquals(v, parsed.getInt("minutes"))
      assertEquals(mode, parsed.getString("delivery"))
      assertEquals(parsed.toString(), RegionSchedule.normalize(parsed).toString())
    }
    for (v in listOf(14, 1441, -1, "16", 22.5, true, JSONObject.NULL))
      rejected("INVALID_BACKGROUND") { RegionSchedule.normalize(config(v)) }
    for (option in listOf(config(20).put("repeat", true), config(32).put("delivery", "loud"),
        JSONObject().put("delivery", "none"), config(30).put("delivery", JSONObject.NULL)))
      rejected("INVALID_BACKGROUND") { RegionSchedule.normalize(option) }
  }

  @Test fun emptyOrPastProjectionWithdrawsOnlyItsOwnNotice() {
    assertNull(RegionSchedule.notice(JSONObject(), "notification", now))
    assertNull(RegionSchedule.notice(output(JSONObject.NULL), "island", now))
    for (end in listOf(now, now - 1))
      assertNull(RegionSchedule.notice(output(notice("end").put("expiresAt", end)), "island", now))
  }

  @Test fun programCannotEscalateToSoundActionsOrIntent() {
    for (key in listOf("alert", "vibrate", "intent", "actions", "url", "target", "channelId", "timeoutS", "delivery")) {
      val input = output(notice("status").put(key, "unsafe"))
      rejected("INVALID_NOTICE") { RegionSchedule.notice(input, "notification", now) }
    }
  }

  @Test fun labelsAreBoundedByCodePointAndMayNotBidiSpoof() {
    val short = "🌄".repeat(16)
    val message = RegionSchedule.notice(output(notice(short + "日落")), "notification", now)!!
    assertEquals(short, message.compact)
    for (invalid in listOf(notice(" "), notice("A\u202Eevil"), notice("N\u0000N"), notice("🙂".repeat(81)),
        notice("x").put("text", "x".repeat(241)), notice("x").put("compact", short + "超"),
        notice("x").put("title", 2), notice("x").put("text", JSONObject.NULL)))
      rejected("INVALID_NOTICE") { RegionSchedule.notice(output(invalid), "notification", now) }
  }

  @Test fun islandRequiresActualBoundedActivityAndExplicitEnd() {
    rejected("INVALID_NOTICE") { RegionSchedule.notice(output(notice("test")), "island", now) }
    for (expiry in listOf(now + 43_200_001L, "tomorrow", -10, true, 4.25)) {
      val input = output(notice("test").put("expiresAt", expiry))
      rejected("INVALID_NOTICE") { RegionSchedule.notice(input, "island", now) }
    }
    val message = RegionSchedule.notice(output(notice("a").put("expiresAt", now + 12000)), "island", now)!!
    val payload = message.payload(now, now + 12000)
    assertEquals(2, payload.getInt("version"))
    assertFalse(payload.getBoolean("alert"))
    assertEquals("open", payload.getString("tap"))
    assertEquals(12L, payload.getLong("timeoutS"))
    assertEquals("a", payload.getJSONObject("compact").getJSONObject("b").getString("text"))
    assertEquals("basic", payload.getJSONObject("expanded").getString("template"))
    assertFalse(payload.getJSONObject("expanded").has("actions"))
    assertEquals(1L, message.payload(now, now + 1).getLong("timeoutS"))
    assertEquals(43200L, message.payload(now, now + 43_200_000).getLong("timeoutS"))
  }

  @Test fun recomputeDoesNotCreateAFreshActivityOrExtendADeadline() {
    val orig = RegionNotice("Hello", "same", "A", now + 240_000)
    val longer = orig.copy(expiresAt = now + 900_000)
    val shorter = orig.copy(expiresAt = now + 10_000)
    assertEquals(orig.digest(true), longer.digest(true))
    assertEquals(now + 240_000, longer.deadline(now, orig.expiresAt!!))
    assertEquals(now + 10_000, shorter.deadline(now, orig.expiresAt!!))
    assertEquals(now + 3_600_000, orig.copy(expiresAt = null).deadline(now, 0))
    assertEquals(orig.digest(false), orig.copy(compact = "b").digest(false))
    assertNotEquals(orig.digest(true), orig.copy(compact = "b").digest(true))
    assertNotEquals(orig.digest(true), orig.copy(text = "changed").digest(true))
    assertNotEquals(orig.digest(false), orig.copy(title = "changed").digest(false))
  }

  @Test fun onlyADurablyIssuedUnexpiredTapCanOpenTheCurrentRevision() {
    val record = JSONObject().put("revision", "r").put("token", "random")
      .put("postedAt", now).put("deadline", now + 200)
    assertTrue(RegionSchedule.validTap(record, "r", "random", now))
    assertFalse(RegionSchedule.validTap(record, "r", null, now))
    assertFalse(RegionSchedule.validTap(record, "r", "forged", now))
    assertFalse(RegionSchedule.validTap(record, "old", "random", now))
    assertFalse(RegionSchedule.validTap(record, "r", "random", now - 1))
    assertFalse(RegionSchedule.validTap(record, "r", "random", now + 200))
    record.remove("token")
    assertFalse(RegionSchedule.validTap(record, "r", "random", now))
  }

  @Test fun staleJobsDoNotSurviveAnUndoAndRepublishOfTheSameRevision() {
    val record = JSONObject().put("revision", "same").put("generation", "new")
    assertTrue(RegionSchedule.validRun(record, "same", "new"))
    assertFalse(RegionSchedule.validRun(record, "same", "old"))
    assertFalse(RegionSchedule.validRun(record, "other", "new"))
    assertFalse(RegionSchedule.validRun(JSONObject(), "", ""))
    assertFalse(RegionSchedule.validRun(JSONObject(), "same", "new"))
  }

  @Test fun anOldOrEditedReceiptCanNeverGrantBackgroundDelivery() {
    val signed = config(60).put("delivery", "notification")
    val receipt = JSONObject().put("config", signed)
    assertTrue(RegionSchedule.matches(receipt, signed))
    assertFalse(RegionSchedule.matches(receipt, null))
    assertFalse(RegionSchedule.matches(receipt, JSONObject()))
    assertFalse(RegionSchedule.matches(receipt, config(60)))
    assertFalse(RegionSchedule.matches(receipt, config(15).put("delivery", "notification")))
    assertFalse(RegionSchedule.matches(receipt, config(60).put("delivery", "island")))
    assertFalse(RegionSchedule.matches(JSONObject().put("config", config(1)), signed))
    assertFalse(RegionSchedule.matches(JSONObject(), signed))
  }

  @Test fun jobIdsAreStableAndIndependentOfJavaStringHashCollisions() {
    val a = "cap.c1o"
    val b = "cap.c31"
    assertEquals(a.hashCode(), b.hashCode())
    assertNotEquals(RegionSchedule.jobId(a), RegionSchedule.jobId(b))
    assertEquals(RegionSchedule.jobId(a), RegionSchedule.jobId(a))
    val ids = (1..12).map { RegionSchedule.jobId("cap.program-$it") }
    assertEquals(12, ids.toSet().size)
  }

  private fun window(period: Any = 30, until: Long = now + 120_000) = JSONObject()
    .put("intervalSeconds", period).put("until", until).put("delivery", "none")

  private fun begin(until: Long = now + 120_000) =
    JSONObject().put("config", window(until = until)).also { RegionSchedule.begin(it, now) }

  @Test fun finiteCountIsFrozenAndNeverBackfillsAnElapsedSlot() {
    fun spec(count: Int) = JSONObject().put("samples", count)
      .put("intervalSeconds", 11).put("delivery", "none")
    val signed = RegionSchedule.normalize(spec(3), now)
    assertEquals(now + 44000L, signed.getLong("until"))
    assertFalse(signed.has("samples"))
    val record = JSONObject().put("config", signed)
    RegionSchedule.begin(record, now + 150L)
    assertEquals(now + 11000L, record.getLong("nextAt"))
    assertTrue(RegionSchedule.claim(record, now + 22000L))
    RegionSchedule.complete(record, now + 22003L, true)
    assertEquals(1, record.getInt("missed"))
    assertEquals(1, record.getInt("samples"))
    assertEquals(now + 33000L, record.getLong("nextAt"))
    assertEquals(signed.toString(), RegionSchedule.restored(signed).toString())
    rejected("INVALID_BACKGROUND") { RegionSchedule.normalize(spec(0), now) }
    rejected("INVALID_BACKGROUND") { RegionSchedule.normalize(spec(65), now) }
    rejected("INVALID_BACKGROUND") { RegionSchedule.normalize(spec(2).put("until", now + 1), now) }
    rejected("INVALID_BACKGROUND_WINDOW") { RegionSchedule.normalize(window(5, now + 700_000L), now) }
  }

  @Test fun boundedWindowIsExplicitSilentAndNeverExtendsOnRestore() {
    val spec = window(900, now + 1_800_000)
    val signed = RegionSchedule.normalize(spec, now)
    assertEquals(900, signed.getInt("intervalSeconds"))
    assertEquals(now + 1_800_000, signed.getLong("until"))
    for (value in listOf(4, 901, 30.5, "30", JSONObject.NULL))
      rejected("INVALID_BACKGROUND") { RegionSchedule.normalize(window(value), now) }
    for (value in listOf("notification", "island", JSONObject.NULL))
      rejected("INVALID_BACKGROUND") { RegionSchedule.normalize(window().put("delivery", value), now) }
    for (key in listOf("delivery", "until", "intervalSeconds"))
      rejected("INVALID_BACKGROUND") { RegionSchedule.normalize(window().apply { remove(key) }, now) }
    rejected("INVALID_BACKGROUND") { RegionSchedule.normalize(window().put("minutes", 15), now) }
    for (stop in listOf(now, now - 10, now + 1_800_001))
      rejected("INVALID_BACKGROUND_WINDOW") { RegionSchedule.normalize(window(until = stop), now) }
    assertEquals(now + 1_800_000, RegionSchedule.restored(signed).getLong("until"))
  }

  @Test fun persistentAndLocalTimersShareTheSameClaimAfterRestart() {
    val receipt = begin()
    assertEquals(now + 30_000L, receipt.getLong("nextAt"))
    assertFalse(RegionSchedule.claim(receipt, now + 29_999L))
    assertTrue(RegionSchedule.claim(receipt, now + 30_000L))
    val cold = JSONObject(receipt.toString())
    RegionSchedule.begin(cold, now + 30_150L)
    assertFalse(RegionSchedule.claim(cold, now + 30_150L))
    RegionSchedule.complete(cold, now + 30_420L, true)
    assertEquals(now + 30_420L, cold.getLong("lastSampleAt"))
    assertEquals(420L, cold.getLong("lateByMs"))
    assertEquals(0, cold.getInt("missed"))
    assertEquals(1, cold.getInt("samples"))
    assertEquals(now + 60_000L, cold.getLong("nextAt"))
  }

  @Test fun oversleepCreditsOnlyRealSamplesAndKeepsWallClockPhase() {
    val receipt = begin()
    assertTrue(RegionSchedule.claim(receipt, now + 91_000L))
    assertEquals(now + 120_000L, receipt.getLong("nextAt"))
    RegionSchedule.complete(receipt, now + 91_040L, true)
    assertEquals(2, receipt.getInt("missed"))
    assertEquals(1, receipt.getInt("samples"))
    assertEquals(1, receipt.getJSONArray("sampleTimes").length())
    assertEquals(now + 91_040L, receipt.getJSONArray("sampleTimes").getLong(0))
    assertEquals(1040L, receipt.getLong("lateByMs"))
    assertFalse(RegionSchedule.claim(receipt, now + 120_000L))
    assertTrue(RegionSchedule.expired(receipt, now + 120_000L))
  }

  @Test fun expiredShortAndCancelledWindowsNeverInventReadings() {
    val expired = begin()
    assertTrue(RegionSchedule.expired(expired, now - 1))
    assertTrue(RegionSchedule.expired(expired, now + 130_000))
    assertTrue(RegionSchedule.claim(expired, now + 130_000))
    assertEquals(3, expired.getInt("missed"))
    assertEquals(0, expired.getInt("samples"))
    assertFalse(expired.has("sampleTimes"))
    val brief = begin(now + 5_000)
    assertFalse(RegionSchedule.claim(brief, now + 5_000))
    assertTrue(RegionSchedule.expired(brief, now + 5_000))
    val interrupted = begin()
    assertTrue(RegionSchedule.claim(interrupted, now + 30_000))
    assertTrue(RegionSchedule.claim(interrupted, now + 60_000))
    RegionSchedule.complete(interrupted, now + 60_050, true)
    assertEquals(1, interrupted.getInt("missed"))
    assertEquals(1, interrupted.getInt("samples"))
  }

  @Test fun signedWindowCannotBeReplacedByDifferentDeadlinePeriodOrDelivery() {
    val receipt = begin()
    assertTrue(RegionSchedule.matches(receipt, window()))
    assertFalse(RegionSchedule.matches(receipt, window(31)))
    assertFalse(RegionSchedule.matches(receipt, window(until = now + 120_001)))
    assertFalse(RegionSchedule.matches(receipt, window().put("delivery", "island")))
    assertFalse(RegionSchedule.matches(receipt, config(15)))
    assertFalse(RegionSchedule.matches(JSONObject().put("config", config(15)), window()))
  }

  @Test fun manualReadIsRealButDoesNotRescheduleTheNextSlot() {
    val receipt = begin(now + 122_000)
    assertEquals(now + 2_000, receipt.getLong("nextAt"))
    repeat(70) { RegionSchedule.complete(receipt, now + it, false) }
    assertEquals(70, receipt.getInt("samples"))
    assertEquals(0, receipt.getInt("missed"))
    assertEquals(64, receipt.getJSONArray("sampleTimes").length())
    assertEquals(now + 6, receipt.getJSONArray("sampleTimes").getLong(0))
    assertEquals(now + 2_000L, receipt.getLong("nextAt"))
    assertFalse(RegionSchedule.expired(JSONObject().put("config", config(15)), now))
  }
}
