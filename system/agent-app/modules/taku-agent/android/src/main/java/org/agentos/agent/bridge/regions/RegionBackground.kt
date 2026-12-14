package org.agentos.agent.bridge.regions

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import org.agentos.agent.bridge.R
import org.agentos.agent.bridge.hotbundle.HotBundleRuntime
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Periodic, best-effort evaluation of an installed, signed program. JobScheduler persists only
 * identity and schedule. Runtime, permission, inputs, state and code are reacquired for every tick.
 * Never call into RegionRuntime under gate. It may itself reconfigure or retire this schedule.
 */
object RegionBackground {
  const val OPEN_CAPABILITY = "org.agentos.agent.home.OPEN_CAPABILITY"
  private const val CHANNEL = "liveos.capability.silent.v1"
  private const val NOTICE_ID = 3913
  private const val TARGET = "target"
  private const val REVISION = "revision"
  private const val GENERATION = "generation"
  private const val TOKEN = "token"
  private const val DEADLINE = "deadline"
  private val gate = Any()
  private val running = mutableSetOf<String>()
  // Opportunistic only. No wake lock, exact alarm, foreground service or screen-on request.
  private val timers = mutableMapOf<String, ScheduledFuture<*>>()
  private val clock by lazy {
    ScheduledThreadPoolExecutor(2) { task -> Thread(task, "RegionWindow").apply { isDaemon = true } }
      .apply { removeOnCancelPolicy = true }
  }
  private fun prefs(c: Context) = c.getSharedPreferences("liveos.schedules.v1", Context.MODE_PRIVATE)
  private fun load(c: Context, target: String) = runCatching {
    JSONObject(prefs(c).getString(target, null) ?: "{}")
  }.getOrDefault(JSONObject())
  private fun save(c: Context, target: String, record: JSONObject) {
    prefs(c).edit().putString(target, record.toString()).apply()
  }
  private fun tag(target: String) = "liveos.capability.$target"
  private fun jobs(c: Context): JobScheduler {
    val scheduler = c.getSystemService(JobScheduler::class.java)
    return if (Build.VERSION.SDK_INT >= 34) scheduler.forNamespace("liveos.regions") else scheduler
  }
  private fun notices(c: Context) = c.getSystemService(NotificationManager::class.java)
  private fun owned(c: Context, pending: JobInfo, target: String): Boolean =
    pending.service == ComponentName(c, RegionJobService::class.java) && pending.extras.getString(TARGET) == target
  private fun pending(c: Context, target: String): JobInfo? =
    jobs(c).getPendingJob(RegionSchedule.jobId(target))?.also {
      check(owned(c, it, target)) { "JOB_ID_CONFLICT" }
    }

  fun normalize(config: JSONObject): JSONObject = RegionSchedule.normalize(config)

  /** Reconcile on commit or cold restore. No rescheduling on ordinary input or status reads. */
  fun sync(context: Context, target: String, revision: String, config: JSONObject) = synchronized(gate) {
    val c = context.applicationContext
    val spec = RegionSchedule.restored(config)
    if (spec.length() == 0) {
      if (prefs(c).contains(target)) clear(c, target)
      return@synchronized
    }
    val old = load(c, target)
    val matching = old.optString(REVISION) == revision && RegionSchedule.matches(old, spec)
    if (matching && old.optBoolean("expired")) return@synchronized
    val same = matching && old.optString(GENERATION).isNotEmpty()
    val record = if (same) old else {
      if (old.length() > 0) clear(c, target)
      JSONObject().put(REVISION, revision).put(GENERATION, UUID.randomUUID().toString()).put("config", spec)
    }
    val now = System.currentTimeMillis()
    RegionSchedule.begin(record, now)
    if (expire(c, target, record, now)) return@synchronized
    if (!same) save(c, target, record)
    armTimer(c, target, record)
    scheduleJob(c, target, record, replace = false)
  }

  private fun expire(c: Context, target: String, record: JSONObject, now: Long): Boolean {
    if (record.optBoolean("expired")) return true
    if (!RegionSchedule.expired(record, now)) return false
    RegionSchedule.claim(record, record.getJSONObject("config").getLong(RegionSchedule.UNTIL))
    record.remove("nextAt")
    record.remove(GENERATION)
    record.put("expired", true).put("endedAt", now)
    timers.remove(target)?.cancel(false)
    runCatching { pending(c, target)?.let { jobs(c).cancel(it.id) } }
    save(c, target, record)
    return true
  }

  private fun armTimer(c: Context, target: String, record: JSONObject) {
    if (!record.has("nextAt")) return
    val revision = record.getString(REVISION)
    val generation = record.getString(GENERATION)
    if (generation in running) return
    timers.remove(target)?.cancel(false)
    val delay = maxOf(0L, record.getLong("nextAt") - System.currentTimeMillis())
    timers[target] = clock.schedule({
      try {
        execute(c, target, revision, generation) { true }
      } catch (_: Exception) {
        // Failure and missed quantities are recorded by execute. Never backfill.
      }
    }, delay, TimeUnit.MILLISECONDS)
  }

  // JobScheduler provides a persisted one-shot fallback for a killed process. The timer and job
  // race for the same persisted wall-clock slot. Reschedule the fallback only after jobFinished.
  internal fun afterJob(c: Context, target: String, revision: String, generation: String) {
    synchronized(gate) {
      val record = load(c, target)
      if (!RegionSchedule.validRun(record, revision, generation) || !record.has("nextAt")) return
      if (!expire(c, target, record, System.currentTimeMillis())) scheduleJob(c, target, record, replace = true)
    }
  }

  private fun scheduleJob(c: Context, target: String, record: JSONObject, replace: Boolean) {
    val revision = record.getString(REVISION)
    val generation = record.getString(GENERATION)
    val spec = record.getJSONObject("config")
    try {
      val pending = pending(c, target)
      if (!replace && pending?.extras?.getString(GENERATION) == generation) return
      val extras = PersistableBundle().apply {
        putString(TARGET, target)
        putString(REVISION, revision)
        putString(GENERATION, generation)
      }
      val job = JobInfo.Builder(RegionSchedule.jobId(target), ComponentName(c, RegionJobService::class.java))
        .setPersisted(true)
      if (spec.has(RegionSchedule.SECONDS)) {
        extras.putBoolean("bounded", true)
        job.setMinimumLatency(maxOf(1000L, record.getLong("nextAt") - System.currentTimeMillis()))
      } else job.setPeriodic(spec.getLong(RegionSchedule.MINUTES) * 60_000L)
      check(jobs(c).schedule(job.setExtras(extras).build()) == JobScheduler.RESULT_SUCCESS) { "JOB_REJECTED" }
      record.remove("scheduleError")
    } catch (e: RuntimeException) {
      record.put("scheduleError", if (e.message == "JOB_ID_CONFLICT") e.message else "JOB_REJECTED")
    }
    save(c, target, record)
  }

  fun clear(context: Context, target: String) {
    synchronized(gate) {
      timers.remove(target)?.cancel(false)
      prefs(context).edit().remove(target).apply()
      runCatching { pending(context, target)?.let { jobs(context).cancel(it.id) } }
      runCatching { notices(context).cancel(tag(target), NOTICE_ID) }
    }
  }

  /** Recovery must also remove jobs belonging to channels that have not yet been mounted. */
  fun clearAll(context: Context) {
    synchronized(gate) {
      val targets = (prefs(context).all.keys + timers.keys).toMutableSet()
      runCatching {
        jobs(context).allPendingJobs.filter { it.service == ComponentName(context, RegionJobService::class.java) }
          .mapNotNullTo(targets) { it.extras.getString(TARGET) }
      }
      targets.forEach { clear(context, it) }
    }
  }

  /** Same route available to touch and permission-checked callers. No exported intent is authority. */
  fun consumeOpen(context: Context, intent: Intent): String? {
    if (intent.action != OPEN_CAPABILITY) return null
    val target = intent.getStringExtra(TARGET)?.takeIf { it.length in 1..64 } ?: return null
    val revision = intent.getStringExtra(REVISION)
    val token = intent.getStringExtra(TOKEN)
    fun valid(record: JSONObject) = RegionSchedule.validTap(record, revision, token, System.currentTimeMillis())
    if (!valid(load(context, target)) || !HotBundleRuntime.regionsAllowed()) return null
    val current = runCatching { RegionRuntime.channel(context, target).summary() }.getOrNull()
    if (current == null || !current.installed || current.revision != revision) return null
    synchronized(gate) {
      val record = load(context, target)
      if (!valid(record)) return null
      record.remove(TOKEN)
      if (!prefs(context).edit().putString(target, record.toString()).commit()) return null
      runCatching { notices(context).cancel(tag(target), NOTICE_ID) }
    }
    return target
  }

  fun status(context: Context, target: String): JSONObject = synchronized(gate) {
    val record = load(context, target)
    expire(context, target, record, System.currentTimeMillis())
    val generation = record.optString(GENERATION)
    if (record.has("startedAt")) record.put("timerArmed", timers[target]?.isDone == false)
    val scheduled = generation.isNotEmpty() && runCatching {
      pending(context, target)?.extras?.getString(GENERATION) == generation
    }.getOrDefault(false)
    val active = if (record.isNull(TOKEN)) null else runCatching {
      notices(context).activeNotifications.firstOrNull { it.tag == tag(target) && it.id == NOTICE_ID }?.notification
    }.getOrNull()
    active?.extras?.let { extras ->
      val notice = JSONObject().put("title", extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        .put("text", extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
      extras.getString("taku.island.v2")?.let { payload ->
        runCatching { notice.put("compact", JSONObject(payload).getJSONObject("compact").getJSONObject("b").getString("text")) }
      }
      record.put("notice", notice)
    }
    record.remove(TOKEN)
    record.remove("digest")
    record.remove(GENERATION)
    record.put("enabled", generation.isNotEmpty()).put("scheduled", scheduled)
      .put("running", generation in running).put("posted", active != null)
  }

  fun runNow(context: Context, target: String, revision: String): JSONObject =
    execute(context, target, revision, null) { true }

  internal fun execute(
    context: Context, target: String, revision: String, expected: String?,
    admit: () -> Boolean = { true }, live: () -> Boolean,
  ): JSONObject {
    val c = context.applicationContext
    var reserved = false
    val generation = synchronized(gate) {
      val record = load(c, target)
      val now = System.currentTimeMillis()
      check(!expire(c, target, record, now)) { "BACKGROUND_EXPIRED" }
      val current = record.optString(GENERATION)
      if (current.isEmpty()) {
        // JobScheduler may have restored a stale job after interrupted app storage writes.
        // Cancel only that orphan. A concurrent publisher may already have replaced it.
        if (expected != null) runCatching {
          val orphan = pending(c, target)
          if (orphan?.extras?.getString(GENERATION) == expected) jobs(c).cancel(orphan.id)
        }
        error("NO_BACKGROUND")
      }
      check(RegionSchedule.validRun(record, revision, expected ?: current)) { "STALE_REVISION" }
      if (current in running) return status(c, target).put("coalesced", true)
      if (record.has("nextAt")) {
        reserved = RegionSchedule.claim(record, now)
        if (!reserved && expected != null) {
          armTimer(c, target, record)
          return status(c, target).put("coalesced", true)
        }
        if (reserved) check(prefs(c).edit().putString(target, record.toString()).commit()) { "SCHEDULE_STORAGE" }
      }
      running.add(current)
      current
    }
    // The callback lease belongs to this exact invocation even if the same generation runs
    // again after a timeout. A late response cannot commit against a later invocation.
    var mayCommit = true
    try {
      check(live()) { "JOB_STOPPED" }
      check(HotBundleRuntime.regionsAllowed()) { "RECOVERY_LOCKED" }
      val active = RegionRuntime.channel(c, target).summary()
      check(active.installed && active.revision == revision) { "STALE_REVISION" }
      val startedAt = System.currentTimeMillis()
      // Evaluate outside gate. The channel worker calls us synchronously once, before any
      // observation or attention change. Never wait for the channel or the UI inside gate.
      RegionRuntime.checkInBackground(c, target, revision) { output, commit ->
        synchronized(gate) {
          check(mayCommit) { "JOB_STOPPED" }
          mayCommit = false
          val current = load(c, target)
          check(output.optString(REVISION) == revision &&
            RegionSchedule.validRun(current, revision, generation)) { "STALE_REVISION" }
          check(RegionSchedule.matches(current, output.optJSONObject("background"))) { "NO_BACKGROUND" }
          val now = System.currentTimeMillis()
          check(!RegionSchedule.expired(current, now)) { "BACKGROUND_EXPIRED" }
          check(live() && admit()) { "JOB_STOPPED" }
          commit()
          if (current.has("nextAt")) {
            RegionSchedule.complete(current, output.optLong("sampledAt", startedAt), reserved)
          }
          deliver(c, target, current, output, now)
          current.put("checkedAt", now)
          current.remove("lastError")
          save(c, target, current)
        }
      }
    } catch (error: Exception) {
      synchronized(gate) {
        val record = load(c, target)
        mayCommit = false
        val reason = error.message?.takeIf { it.matches(Regex("[A-Z_]{2,60}")) } ?: "BACKGROUND_FAILED"
        if (RegionSchedule.validRun(record, revision, generation) && (live() || reason == "PERMISSION_DENIED")) {
          if (reason in setOf("NO_BACKGROUND", "NO_PROGRAM", "STALE_REVISION", "RECOVERY_LOCKED",
              "UNKNOWN_TARGET", "INACTIVE_SCHEDULE", "PERMISSION_DENIED")) {
            clear(c, target)
          } else {
            withdraw(c, target, record)
            record.put("checkedAt", System.currentTimeMillis()).put("lastError", reason)
            save(c, target, record)
          }
        }
      }
      throw error
    } finally {
      synchronized(gate) {
        mayCommit = false
        running.remove(generation)
        val record = load(c, target)
        if (RegionSchedule.validRun(record, revision, generation) && !expire(c, target, record, System.currentTimeMillis()))
          armTimer(c, target, record)
      }
    }
    return status(c, target)
  }

  private fun withdraw(c: Context, target: String, record: JSONObject) {
    if (record.has(TOKEN)) runCatching { notices(c).cancel(tag(target), NOTICE_ID) }
    for (field in listOf(TOKEN, "digest", DEADLINE, "postedAt")) record.remove(field)
  }

  private fun deliver(c: Context, target: String, record: JSONObject, output: JSONObject, now: Long) {
    val mode = record.getJSONObject("config").getString(RegionSchedule.DELIVERY)
    val island = mode == RegionSchedule.ISLAND
    val message = RegionSchedule.notice(output, mode, now) ?: return withdraw(c, target, record)
    val previous = record.optLong(DEADLINE)
    val deadline = message.deadline(now, previous)
    val digest = message.digest(island)
    // A dismissed/consumed notice stays away until a real content change. Never extend its deadline.
    if (digest == record.optString("digest") && deadline >= previous) return
    val manager = notices(c)
    check(manager.areNotificationsEnabled()) { "NOTIFICATIONS_DISABLED" }
    if (Build.VERSION.SDK_INT < 26) error("CHANNEL_UNAVAILABLE")
    manager.createNotificationChannel(NotificationChannel(CHANNEL, "LiveOS", NotificationManager.IMPORTANCE_LOW).apply {
      setSound(null, null)
      enableVibration(false)
      setShowBadge(false)
    })
    val channel = manager.getNotificationChannel(CHANNEL) ?: error("CHANNEL_UNAVAILABLE")
    check(channel.importance != NotificationManager.IMPORTANCE_NONE) { "NOTIFICATIONS_DISABLED" }
    check(channel.importance <= NotificationManager.IMPORTANCE_LOW && !channel.shouldVibrate() && channel.sound == null) {
      "CHANNEL_NOT_SILENT"
    }
    val token = UUID.randomUUID().toString()
    val intent = Intent(OPEN_CAPABILITY)
      .setClassName(c.packageName, "org.agentos.agent.home.HomeActivity")
      .setData(Uri.Builder().scheme("taku").authority("live").appendPath(target).build())
      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
      .putExtra(TARGET, target).putExtra(REVISION, record.getString(REVISION)).putExtra(TOKEN, token)
    val open = PendingIntent.getActivity(c, 0, intent, PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    val start = if (previous > now) record.optLong("postedAt", now) else now
    val notification = Notification.Builder(c, CHANNEL).setSmallIcon(R.drawable.livelab_ic_task)
      .setLocalOnly(true).setOnlyAlertOnce(true).setVisibility(Notification.VISIBILITY_SECRET)
      .setContentTitle(message.title).setContentText(message.text).setContentIntent(open)
      .setOngoing(island).setAutoCancel(!island).setTimeoutAfter(deadline - now).setWhen(start)
      .setCategory(Notification.CATEGORY_STATUS)
    if (island) notification.addExtras(Bundle().apply {
      putString("taku.island.v2", message.payload(start, deadline).toString())
    })
    manager.notify(tag(target), NOTICE_ID, notification.build())
    record.put(TOKEN, token).put("digest", digest).put(DEADLINE, deadline).put("postedAt", start).put("changedAt", now)
  }
}

class RegionJobService : JobService() {
  private val main = Handler(Looper.getMainLooper())
  // The OS stop callback and final worker admission contend on one atomic transition.
  // A stopped job cannot commit. A commit already admitted never blocks the main thread.
  private enum class Phase { PENDING, COMMITTING, STOPPED }
  private val active = mutableMapOf<Int, AtomicReference<Phase>>()

  override fun onStartJob(params: JobParameters): Boolean {
    val target = params.extras.getString("target") ?: return false
    val revision = params.extras.getString("revision") ?: return false
    val generation = params.extras.getString("generation") ?: return false
    val lease = AtomicReference(Phase.PENDING)
    active.put(params.jobId, lease)?.compareAndSet(Phase.PENDING, Phase.STOPPED)
    workers.execute {
      try {
        RegionBackground.execute(applicationContext, target, revision, generation,
          admit = { lease.compareAndSet(Phase.PENDING, Phase.COMMITTING) },
          live = { lease.get() != Phase.STOPPED })
      } catch (_: Exception) {
        // The engine records the bounded failure code. Periodic work resumes at its next interval.
      } finally {
        main.post {
          if (active[params.jobId] === lease) {
            active.remove(params.jobId)
            jobFinished(params, false)
            if (params.extras.getBoolean("bounded")) workers.execute {
              RegionBackground.afterJob(applicationContext, target, revision, generation)
            }
          }
        }
      }
    }
    return true
  }

  override fun onStopJob(params: JobParameters): Boolean {
    active.remove(params.jobId)?.compareAndSet(Phase.PENDING, Phase.STOPPED)
    return params.extras.getBoolean("bounded")
  }

  override fun onDestroy() {
    active.values.forEach { it.compareAndSet(Phase.PENDING, Phase.STOPPED) }
    active.clear()
    super.onDestroy()
  }

  private companion object {
    val workers = Executors.newFixedThreadPool(2) { Thread(it, "RegionPeriodic").apply { isDaemon = true } }
  }
}
