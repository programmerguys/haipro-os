/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island

import android.app.ActivityOptions
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.settings.UserTracker
import com.android.systemui.statusbar.NotificationLockscreenUserManager
import com.android.systemui.statusbar.notification.collection.NotifPipeline
import com.android.systemui.statusbar.notification.collection.NotificationEntry
import com.android.systemui.statusbar.notification.collection.notifcollection.NotifCollectionListener
import com.android.systemui.statusbar.policy.KeyguardStateController
import java.util.concurrent.Executor
import javax.inject.Inject
import org.json.JSONArray
import org.json.JSONObject

interface IslandPresentation {
    fun render(activities: List<IslandStore.Entry<IslandActivity>>, orderOnly: Boolean)
    fun touching(): Boolean
    fun expand(key: String): Boolean
    fun select(key: String): Boolean
    fun next(): Boolean
    fun collapse(reason: String)
    /** Key of the activity whose expanded card is open, or null. */
    fun expandedKey(): String?
    fun state(): JSONObject
}

/** All source, GUI and Agent mutations are serialized on SystemUI's main thread. */
@SysUISingleton
class IslandEngine @Inject constructor(
    private val context: Context,
    private val pipeline: NotifPipeline,
    private val extractor: IslandExtractor,
    val policy: IslandPolicy,
    private val users: UserTracker,
    private val lockscreenUsers: NotificationLockscreenUserManager,
    private val keyguard: KeyguardStateController,
    private val activityStarter: dagger.Lazy<ActivityStarter>,
    @Main private val handler: Handler,
    @Main private val mainExecutor: Executor,
    @Background private val worker: Executor,
) {
    private val store = IslandStore<IslandActivity>()
    private val diagnostics = ArrayDeque<String>()
    private val prefs = context.getSharedPreferences("taku_island_lifetimes", Context.MODE_PRIVATE)
    private var presentation: IslandPresentation? = null
    private var nativeHead: String? = null
    private val ordering = IslandOrderClient(context, handler, { changed() }, { presentation?.touching() == true })
    private val notifying = java.util.concurrent.atomic.AtomicBoolean()
    @Volatile var snapshot = "{}"
        private set
    /** Every key the store has extracted (including hidden and rejected); safe to read off-main. */
    @Volatile private var trackedKeys: Set<String> = emptySet()
    /**
     * Activities the user hid ([IslandStore.Entry.dismissed]), mirrored from the live state cells
     * `island/hidden/<key>` ([IslandLiveState]) so a SystemUI restart keeps them hidden. Main thread.
     */
    private val hiddenKeys = mutableSetOf<String>()
    private var savedAlertsVersion = 0L

    private val tick = Runnable { changed() }
    private val publishPresentation = Runnable { publishSnapshot() }

    /** GUI-only transitions (swipe, rotation, IME and animation) also notify Agent observers. */
    fun presentationChanged() {
        handler.removeCallbacks(publishPresentation)
        handler.post(publishPresentation)
    }

    fun start() {
        IslandRuntime.engine = this
        IslandLiveState.whenLoaded { snapshot -> handler.post { restore(snapshot) } }
        policy.start { refresh() }
        keyguard.addCallback(object : KeyguardStateController.Callback {
            override fun onKeyguardShowingChanged() = changed()
            override fun onUnlockedChanged() = changed()
        })
        users.addCallback(object : UserTracker.Callback {
            override fun onUserChanged(newUser: Int, userContext: Context) {
                presentation?.collapse("user_changed")
                store.clear()
                refresh()
            }
            override fun onProfilesChanged(profiles: List<android.content.pm.UserInfo>) {
                presentation?.collapse("profiles_changed")
                store.clear()
                refresh()
            }
        }, mainExecutor)
        pipeline.addCollectionListener(object : NotifCollectionListener {
            override fun onEntryAdded(entry: NotificationEntry) = update(entry)
            override fun onEntryUpdated(entry: NotificationEntry) = update(entry)
            override fun onEntryRemoved(entry: NotificationEntry, reason: Int) {
                store.remove(entry.key)
                forgetLifetime(entry.key)
                changed()
            }
        })
        // What the lock screen may show follows the lock-screen notification settings, public mode
        // and per-notification sensitivity, none of which is an island event of its own.
        lockscreenUsers.addNotificationStateChangedListener(
            NotificationLockscreenUserManager.NotificationStateChangedListener { changed() })
        // Coalesced: no recompute without notification-backed activities, never a second one while one
        // waits, and no render unless their exposure changed ([IslandLockScreenRefresh]).
        pipeline.addOnAfterRenderListListener {
            if (lockScreenGate.request(keyguard.isShowing, hasNotificationActivities())) handler.post(lockScreenRefresh)
        }
        refresh()
    }

    private val lockScreenGate = IslandLockScreenRefresh()
    private val lockScreenRefresh = Runnable {
        val signature = lockScreenSignature()
        if (lockScreenGate.run(signature)) {
            changed()
            lockScreenGate.rendered(signature)
        }
    }

    /** Visible activities that come from a posted notification (SystemUI's own sources have none). */
    private fun notificationActivities() = visible().filter { pipeline.getEntry(it.key) != null }

    private fun hasNotificationActivities() = visible().any { pipeline.getEntry(it.key) != null }

    /** The lock-screen exposure of every notification-backed activity: what a pipeline render can change. */
    private fun lockScreenSignature(): String = buildString {
        if (!keyguard.isShowing) return@buildString
        append(keyguard.canDismissLockScreen()).append('|')
        for (item in notificationActivities()) append(item.key).append('=').append(lockScreenExposure(item.data)).append(';')
    }

    /**
     * The previous SystemUI process's hidden items and alert cooldowns (Live-OS §3.5). Hidden keys whose
     * notification does not come back within the restore window are forgotten then.
     */
    private fun restore(snapshot: IslandLiveState.Snapshot) {
        hiddenKeys.addAll(snapshot.hidden)
        store.restoreAlerts(snapshot.alerts, SystemClock.elapsedRealtime())
        savedAlertsVersion = store.alertsVersion()
        for (key in store.keys()) if (hidden(key)) store.dismiss(key)
        handler.postDelayed({
            hiddenKeys.retainAll(store.keys())
            IslandLiveState.retainHidden(store.keys())
        }, IslandStateCells.RESTORE_WINDOW_MS)
        changed()
    }

    /** The user hid [key]: in the live state cells, or (written before C1) in the lifetime preferences. */
    private fun hidden(key: String) = key in hiddenKeys || prefs.getBoolean("dismissed|$key", false)

    fun attachPresentation(value: IslandPresentation) {
        presentation = value
        changed()
    }

    fun refresh() {
        pipeline.getAllNotifs().forEach(::update)
        changed()
    }

    private fun update(entry: NotificationEntry) {
        val sbn = entry.sbn
        if (!lockscreenUsers.isCurrentProfile(sbn.userId) || !lockscreenUsers.isProfileAvailable(sbn.userId)) {
            store.remove(entry.key)
            changed()
            return
        }
        val extras = sbn.notification.extras
        val candidate = sbn.notification.isPromotedOngoing || extras.containsKey(IslandExtractor.EXTRA_V2) ||
            IslandSystemNotifications.candidate(sbn.notification) || IslandSystemNotifications.media(sbn.notification)
        if (!candidate) {
            store.remove(entry.key)
            changed()
            return
        }
        val revision = store.begin(entry.key)
        if (revision < 0) { diagnose("capacity_limit:${sbn.packageName}"); return }
        val allowed = policy.canPost(sbn.packageName, sbn.userId)
        worker.execute {
            val result = extractor.extract(sbn, allowed)
            handler.post {
                if (!store.isCurrent(sbn.key, revision)) return@post
                if (result.error != null) diagnose("${sbn.key}:${result.error}")
                val activity = result.activity
                if (activity == null) store.reject(sbn.key, revision)
                else {
                    val payload = activity.payload
                    val now = SystemClock.elapsedRealtime()
                    // Without a declared end the island leaves 1 h after the first post (owner decision).
                    val lifetime = minOf(payload.optInt("timeoutS", IslandStore.DEFAULT_LIFETIME_S),
                        prefs.getInt("lifetime|${sbn.key}", IslandStore.MAX_LIFETIME_S))
                    if (store.put(sbn.key, revision, now, firstSeen(sbn.key, now),
                            lifetime, payload.optInt("staleAfterS", 0),
                            activity.tier, payload.optBoolean("alert"), activity)) {
                        prefs.edit().putInt("lifetime|${sbn.key}", lifetime).apply()
                        if (hidden(sbn.key)) store.dismiss(sbn.key)
                    }
                }
                changed()
            }
        }
    }

    fun putSystem(activity: IslandActivity, now: Long) {
        store.put(activity.key, store.begin(activity.key), now, firstSeen(activity.key, now),
            IslandStore.MAX_LIFETIME_S, 0, activity.tier, false, activity)
        if (hidden(activity.key)) store.dismiss(activity.key)
        changed()
    }

    fun removeSystem(key: String) { store.remove(key); forgetLifetime(key); changed() }

    fun reconcileSystemKeys(current: Set<String>) {
        prefs.all.keys.filter { it.startsWith("elapsed|taku:system:") }
            .map { it.removePrefix("elapsed|") }.filter { it !in current }.forEach(::removeSystem)
    }

    private fun forgetLifetime(key: String) {
        if (hiddenKeys.remove(key)) IslandLiveState.unhide(key)
        prefs.edit().remove("elapsed|$key").remove("wall|$key").remove("boot|$key")
            .remove("dismissed|$key").remove("lifetime|$key").apply()
    }

    fun bootCount() = Settings.Global.getInt(context.contentResolver, "boot_count", -1)

    private fun firstSeen(key: String, now: Long): Long {
        val boot = bootCount()
        val wallNow = System.currentTimeMillis()
        if (prefs.getInt("boot|$key", -2) == boot) return prefs.getLong("elapsed|$key", now).coerceAtMost(now)
        val age = (wallNow - prefs.getLong("wall|$key", wallNow)).coerceIn(0, IslandStore.MAX_LIFETIME_MS)
        val first = now - age
        prefs.edit().putInt("boot|$key", boot).putLong("elapsed|$key", first)
            .putLong("wall|$key", wallNow - age).apply()
        return first
    }

    private fun diagnose(message: String) {
        if (diagnostics.size >= 64) diagnostics.removeFirst()
        diagnostics.addLast(message.take(512))
    }

    /** The phone shows the keyguard and it cannot be dismissed without a credential. */
    private fun locked() = keyguard.isShowing && !keyguard.canDismissLockScreen()

    /**
     * What the lock screen may show of [activity] right now ([IslandLockScreenPolicy]). SystemUI's
     * own sources have no notification and no privacy setting; everything else follows the
     * notification's visibility and the user's lock-screen notification settings.
     */
    fun lockScreenExposure(activity: IslandActivity): Int {
        val entry = pipeline.getEntry(activity.key)
        val authenticated = keyguard.canDismissLockScreen()
        val redaction = entry != null &&
            lockscreenUsers.getRedactionType(entry) != NotificationLockscreenUserManager.REDACTION_TYPE_NONE
        // Only asked when it matters: a separate work challenge outlives the device's authentication.
        val profileLocked = redaction && authenticated && activity.userId != lockscreenUsers.currentUserId &&
            lockscreenUsers.needsSeparateWorkChallenge(activity.userId) &&
            context.getSystemService(android.app.KeyguardManager::class.java)?.isDeviceLocked(activity.userId) != false
        return IslandLockScreenPolicy.exposure(policy.lockScreen, activity.tier, activity.nativeAssistant, authenticated,
            entry?.sbn?.notification?.visibility == android.app.Notification.VISIBILITY_SECRET,
            entry == null || lockscreenUsers.userAllowsNotificationsInPublic(activity.userId),
            redaction, profileLocked)
    }

    fun gestureFinished() = ordering.gestureFinished()

    /** Only public, non-alerting activities belonging to the owner enter the reorderable set.
     * This uses local state from the live notification pipeline. Keys only guard the local
     * generation and do not appear in the remote arguments. */
    private fun orderFrame(active: List<IslandStore.Entry<IslandActivity>>, now: Long): List<IslandOrder.Row> {
        val unlockedOwner = policy.enabled && !keyguard.isShowing && users.userId == 0 && lockscreenUsers.currentUserId == 0
        if (!unlockedOwner || active.size < 2) return emptyList()
        val rows = ArrayList<IslandOrder.Row>()
        active.forEachIndexed { position, entry ->
            val activity = entry.data
            if (activity.userId != 0 || activity.nativeAssistant ||
                (activity.source != IslandActivity.SOURCE_CUSTOM && activity.source != IslandActivity.SOURCE_LIVE_UPDATE))
                return@forEachIndexed
            val current = pipeline.getEntry(entry.key) ?: return@forEachIndexed
            val notification = current.sbn.notification
            val canShare = current.sbn.userId == 0 && current.sbn.uid == activity.uid &&
                notification.visibility == android.app.Notification.VISIBILITY_PUBLIC &&
                lockscreenUsers.getRedactionType(current) == NotificationLockscreenUserManager.REDACTION_TYPE_NONE
            if (IslandOrder.eligible(unlockedOwner, entry.tier, canShare,
                    entry.alertUntil > now || activity.payload.optBoolean("alert"),
                    store.isCurrent(entry.key, entry.revision), entry.stale(now))) {
                rows += IslandOrder.Row(position, entry.key, entry.revision, entry.triggeredAt,
                    notification.flags and android.app.Notification.FLAG_ONGOING_EVENT != 0,
                    activity.expanded.has("progress"))
            }
        }
        return if (rows.size >= 2) rows else emptyList()
    }

    private fun visible() = if (policy.enabled) store.active(SystemClock.elapsedRealtime()) else emptyList()

    /** Not extracted yet: a brand-new post whose heads-up decision precedes asynchronous extraction. */
    fun isUnknown(key: String) = key !in trackedKeys

    /**
     * Synchronous pre-check for a brand-new post: would it become an ordinary Taku-format island
     * activity, whose `alert` replaces the heads-up? It runs the real extraction (same user, publisher,
     * payload, icon, action and content-service checks), so a notification the island will reject
     * always keeps Android's heads-up. Calls, alarms and plain Live Updates are excluded.
     *
     * The store must also admit it: with every slot taken the island turns the post away
     * (`capacity_limit`), so its heads-up stays. The slot is reserved here, last, so nothing posted
     * between this decision and the post's own [update] can take it.
     */
    fun headsUpCandidate(sbn: android.service.notification.StatusBarNotification): Boolean = try {
        val n = sbn.notification
        lockscreenUsers.isCurrentProfile(sbn.userId) && lockscreenUsers.isProfileAvailable(sbn.userId) &&
            !IslandSystemNotifications.candidate(n) && n.extras.containsKey(IslandExtractor.EXTRA_V2) &&
            extractor.extract(sbn, policy.canPost(sbn.packageName, sbn.userId)).activity?.source == IslandActivity.SOURCE_CUSTOM &&
            admitted(sbn.key)
    } catch (unreadable: Exception) { false }

    /** The store is main-thread state; any other thread gets no reservation and keeps the heads-up. */
    private fun admitted(key: String) = Looper.myLooper() == handler.looper && store.admit(key)

    private fun changed() {
        lockScreenGate.invalidate()
        trackedKeys = store.keys()
        val now = SystemClock.elapsedRealtime()
        val active = if (policy.enabled) store.active(now) else emptyList()
        val frame = orderFrame(active, now)
        ordering.update(frame)
        val ordered = IslandOrder.project(active, frame, ordering.decision(frame), now)
        val head = active.firstOrNull()?.key
        val orderOnly = head == nativeHead
        nativeHead = head
        presentation?.render(ordered, orderOnly)
        publishSnapshot()
        handler.removeCallbacks(tick)
        if (store.alertsVersion() != savedAlertsVersion) {
            savedAlertsVersion = store.alertsVersion()
            IslandLiveState.saveAlerts(bootCount(), store.recentAlerts(now))
        }
        val deadlines = active.flatMap { listOf(it.expiresAt, it.staleAt, it.alertUntil) }.filter { it > now }
        var next = deadlines.minOrNull()
        if (active.any { it.data.timed }) next = minOf(next ?: Long.MAX_VALUE, now + 1000)
        next?.let { handler.postDelayed(tick, (it - now).coerceAtLeast(1)) }
    }

    private fun publishSnapshot() {
        val nextSnapshot = state(IslandAccessPolicy.ALL_ACTIVITIES)
            .put("diagnostics", JSONArray(diagnostics.toList())).toString()
        if (nextSnapshot != snapshot) {
            snapshot = nextSnapshot
            if (notifying.compareAndSet(false, true)) worker.execute {
                notifying.set(false)
                runCatching { context.contentResolver.notifyChange(Uri.parse("content://com.android.systemui.island"), null) }
            }
        }
    }

    private fun item(entry: IslandStore.Entry<IslandActivity>): JSONObject = JSONObject()
        .put("key", entry.key).put("package", entry.data.packageName).put("userId", entry.data.userId)
        .put("revision", entry.revision).put("firstSeenElapsedMs", entry.firstSeen)
        .put("expiresElapsedMs", entry.expiresAt).put("stale", entry.stale(SystemClock.elapsedRealtime()))
        .put("dismissed", entry.dismissed).put("active", entry.active(SystemClock.elapsedRealtime()))
        .put("triggeredAtElapsedMs", entry.triggeredAt).put("source", entry.data.source).put("tier", entry.data.tier)
        .put("category", entry.data.category ?: JSONObject.NULL)
        .put("timeoutKind", timeoutKind(entry))
        .put("availableActions", JSONArray((entry.data.actions.map { (id, action) -> JSONObject().put("id", id).put("title", action.title) } +
            entry.data.nativeActions.map { (id, action) -> JSONObject().put("id", id).put("title", action.title) })))
        .put("payload", entry.data.payload).put("fallback", entry.data.fallback ?: JSONObject.NULL)

    /** Which rule ends this island: the publisher's own timeout, the 1 h default, or the 12 h cap. */
    private fun timeoutKind(entry: IslandStore.Entry<IslandActivity>): String {
        val requested = entry.data.payload.optInt("timeoutS", 0)
        return when {
            // SystemUI's own sources (putSystem) last as long as their source, up to the cap.
            entry.key.startsWith("taku:system:") || entry.key == IslandTakuAi.KEY || requested >= IslandStore.MAX_LIFETIME_S -> "cap"
            requested > 0 -> "explicit"
            else -> "default"
        }
    }

    /** Active activities within [scope]: all of them, or only those the calling UID published. */
    private fun list(scope: Int, receipt: JSONObject? = null): JSONArray = JSONArray().apply {
        val now = SystemClock.elapsedRealtime()
        val native = store.active(now)
        val frame = if (scope == IslandAccessPolicy.ALL_ACTIVITIES) orderFrame(native, now) else emptyList()
        val decision = ordering.decision(frame)
        val actual = IslandOrder.project(native, frame, decision, now)
        if (decision != null && actual !== native) receipt?.put("liveOrder",
            JSONObject().put("revision", decision.revision()).put("activation", decision.activation())
                .put("order", JSONArray(decision.order())).put("positions", JSONArray(frame.map { it.position() })))
        actual.filter { IslandAccessPolicy.owns(scope, it.data.uid) }.forEach { put(item(it)) }
    }

    /**
     * What a scoped (third-party) caller may read: whether the island is on, the protocol, and its
     * own activities. The publisher allow-list, other apps' activities, the presentation (which
     * names whichever activity is selected or in front) and diagnostics are left out.
     */
    private fun scopedSettings() = JSONObject().put("enabled", policy.enabled).put("protocol", IslandPolicy.PROTOCOL_VERSION)

    private fun state(scope: Int): JSONObject =
        if (scope == IslandAccessPolicy.ALL_ACTIVITIES) JSONObject().put("settings", policy.snapshot()).apply {
            put("activities", list(scope, this))
            put("presentation", presentation?.state() ?: JSONObject.NULL)
        }
        else JSONObject().put("settings", scopedSettings()).put("activities", list(scope))

    /** The entry [key] names when it is within [scope]; another app's activity is absent, like a missing one. */
    private fun owned(key: String?, scope: Int): IslandStore.Entry<IslandActivity>? =
        store.get(key)?.takeIf { IslandAccessPolicy.target(scope, it.data.uid) == null }

    /**
     * [scope] is [IslandAccessPolicy.ALL_ACTIVITIES] for SystemUI's own gestures, `cmd` and trusted
     * provider callers, else the calling UID: such a caller reads and operates only the activities
     * that UID published, folds the open card only when it is one of them, and never moves between
     * other apps' activities.
     */
    fun command(method: String, arg: String?, extra: String?, scope: Int = IslandAccessPolicy.ALL_ACTIVITIES): JSONObject {
        val scoped = scope != IslandAccessPolicy.ALL_ACTIVITIES
        if (scoped && IslandAccessPolicy.tier(method).let { it == IslandAccessPolicy.Tier.GLOBAL || it == IslandAccessPolicy.Tier.ADMIN })
            return IslandRuntime.error(IslandAccessPolicy.DENIED)
        if (scoped && IslandAccessPolicy.targeted(method) && owned(arg, scope) == null)
            return IslandRuntime.error(IslandAccessPolicy.NOT_FOUND)
        if (scoped && method == "collapse") {
            val cardOwner = presentation?.expandedKey()?.let { store.get(it)?.data?.uid }
            IslandAccessPolicy.collapse(scope, cardOwner)?.let { return IslandRuntime.error(it) }
        }
        return when (method) {
            "capabilities" -> JSONObject().put("ok", true).put("protocol", IslandPolicy.PROTOCOL_VERSION)
                .put("enabled", policy.enabled).put("presentationAttached", presentation != null)
                .put("takuProducer", IslandRuntime.producerStatus)
                .put("compiledAndDeviceVerified", false)
                // FM-C1: SystemUI draws `fusion.line` / `fusion.hint`; Taku Agent sends `fusion` only when listed here
                // (an older ROM rejects the whole payload). Absent while systemui.island.fusion.params.nativeLine is off.
                .put("features", IslandFusion.features())
                .put("operations", JSONArray(listOf("list", "get", "select", "next", "tap", "expand", "collapse", "dismiss", "hide", "action", "open", "settings", "setEnabled", "setAllowed", "setLockScreen")))
            "canShowIsland" -> JSONObject().put("ok", true).put("enabled", policy.enabled)
                .put("package", arg ?: JSONObject.NULL).put("customAllowed", arg != null && policy.canPost(arg))
                .put("platformSigned", arg != null && policy.platformSigned(arg))
                .put("liveUpdates", true)
            "list" -> JSONObject().put("ok", true).put("activities", list(scope))
            "state" -> state(scope).put("ok", true)
            "get" -> owned(arg, scope)?.let { JSONObject().put("ok", true).put("activity", item(it)) }
                ?: IslandRuntime.error("not_found")
            "settings" -> JSONObject().put("ok", true).put("settings", if (scoped) scopedSettings() else policy.snapshot())
            "setEnabled" -> mutate { policy.setEnabled(requireNotNull(arg) { "missing_value" }) }
            "setAllowed" -> mutate { policy.setAllowed(arg.orEmpty()) }
            "setLockScreen" -> mutate { policy.setLockScreen(requireNotNull(arg) { "missing_value" }) }
            "setProtocol" -> IslandRuntime.error("read_only_protocol")
            "expand" -> mutate(scope) {
                require(policy.enabled) { "island_disabled" }
                require(store.get(arg)?.active(SystemClock.elapsedRealtime()) == true) { "not_found" }
                require(store.get(arg)?.data?.capsuleOnly != true) { NO_CARD }
                require(presentation?.expand(requireNotNull(arg)) == true) { unavailable() }
            }
            "collapse" -> mutate(scope) { presentation?.collapse("agent") }
            "select" -> mutate(scope) { require(presentation?.select(requireNotNull(arg) { "missing_key" }) == true) { "not_found" } }
            "next" -> mutate { require(presentation?.next() == true) { "no_other_activity" } }
            // The capsule's own tap: open the app when the publisher chose `open`, else expand.
            "tap" -> mutate(scope) {
                // A capsule tap exists only while the island is on, whichever way the tap resolves.
                require(policy.enabled) { "island_disabled" }
                val activity = requireActivity(arg)
                // Taku AI work has no card or app: its capsule's tap does nothing.
                require(!activity.capsuleOnly) { NO_CARD }
                val intent = activity.openIntent
                if (activity.tap == "open" && intent != null) {
                    require(!locked() || IslandLockScreenPolicy.openWhileLocked(activity.tier)) { LOCKED }
                    opened(activity.key, intent)
                } else require(presentation?.expand(activity.key) == true) { unavailable() }
            }
            "dismiss", "hide" -> mutate(scope) {
                require(arg != null && store.dismiss(arg)) { "not_found" }
                hiddenKeys.add(arg)
                // Kept until the activity's lifetime ends at the latest (its 12 h ceiling).
                val left = ((store.get(arg)?.expiresAt ?: Long.MAX_VALUE) - SystemClock.elapsedRealtime())
                    .coerceIn(0, IslandStore.MAX_LIFETIME_MS)
                IslandLiveState.hide(arg, System.currentTimeMillis() + left)
            }
            "open" -> mutate(scope) {
                val activity = requireActivity(arg)
                val intent = activity.openIntent ?: throw IllegalArgumentException("action_unavailable")
                // Opening the app needs the user (the GUI asks for the credential, an Agent cannot),
                // except call and alarm screens, which show over the keyguard.
                require(!locked() || IslandLockScreenPolicy.openWhileLocked(activity.tier)) { LOCKED }
                opened(activity.key, intent)
            }
            "action" -> mutate(scope) {
                val activity = requireActivity(arg)
                val request = JSONObject(extra ?: throw IllegalArgumentException("missing_action"))
                val id = request.getString("id")
                val native = activity.nativeActions[id]
                val app = if (native == null) activity.actions[id] else null
                // The button's own isAuthenticationRequired holds on every card, media, call and alarm ones too.
                require(!locked() || IslandLockScreenPolicy.actionWhileLocked(activity.tier, native != null, activity.category,
                    app?.isAuthenticationRequired == true)) { LOCKED }
                // The lock screen's card takes no keyboard focus; a reply waits for the unlocked card.
                require(!request.has("reply") || !keyguard.isShowing) { "reply_unavailable_on_lock_screen" }
                if (native != null) {
                    require(!request.has("reply")) { "reply_unavailable" }
                    native.run()
                    return@mutate
                }
                val action = app ?: throw IllegalArgumentException("action_unavailable")
                val fill = Intent()
                if (request.has("reply")) {
                    val reply = request.getString("reply")
                    require(reply.length <= 4000) { "reply_too_long" }
                    val inputs = action.remoteInputs ?: throw IllegalArgumentException("reply_unavailable")
                    val values = Bundle()
                    inputs.filter { it.allowFreeFormInput }.forEach { values.putCharSequence(it.resultKey, reply) }
                    require(!values.isEmpty) { "reply_unavailable" }
                    RemoteInput.addResultsToIntent(inputs, fill, values)
                }
                if (action.actionIntent.isActivity) opened(activity.key, action.actionIntent, fill) else send(action.actionIntent, fill)
            }
            else -> IslandRuntime.error("unknown_operation")
        }
    }

    private fun requireActivity(key: String?): IslandActivity {
        val entry = store.get(key) ?: throw IllegalArgumentException("not_found")
        require(entry.active(SystemClock.elapsedRealtime())) { "not_found" }
        return entry.data
    }

    /**
     * Launches the publisher's screen and folds the card: the app now shows that content, so the
     * card neither covers it nor lingers when the user comes back to the home screen.
     */
    private fun opened(key: String, intent: android.app.PendingIntent, fill: Intent = Intent()) {
        send(intent, fill)
        presentation?.collapse("opened:$key")
    }

    /** An operation the lock screen cannot present: locked content needs the user, anything else is the surface. */
    private fun unavailable() = if (locked()) LOCKED else "presentation_unavailable"

    private fun send(intent: android.app.PendingIntent, fill: Intent = Intent()) {
        // Authenticated but still on the lock screen: an activity only shows once the keyguard has
        // gone. While locked, only call and alarm screens get here, and they show over the keyguard.
        if (intent.isActivity && keyguard.isShowing && keyguard.canDismissLockScreen()) {
            activityStarter.get().startPendingIntentDismissingKeyguard(intent)
            return
        }
        val options = ActivityOptions.makeBasic()
            .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
        intent.send(context, 0, fill, null, handler, null, options.toBundle())
    }

    /** The returned state is cut to [scope] like every read. */
    private fun mutate(scope: Int = IslandAccessPolicy.ALL_ACTIVITIES, action: () -> Unit): JSONObject = try {
        action()
        changed()
        JSONObject().put("ok", true).put("state",
            if (scope == IslandAccessPolicy.ALL_ACTIVITIES) JSONObject(snapshot) else state(scope))
    } catch (failure: Exception) { IslandRuntime.error(failure.message ?: "operation_failed") }

    companion object {
        /** The operation needs the user to authenticate; an Agent can never do that for them. */
        const val LOCKED = "locked"
        /** `expand` or `tap` on an activity that has a capsule only ([IslandActivity.capsuleOnly]). */
        const val NO_CARD = "no_card"
    }
}
