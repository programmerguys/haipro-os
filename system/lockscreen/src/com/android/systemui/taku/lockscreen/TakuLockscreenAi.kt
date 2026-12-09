package com.android.systemui.taku.lockscreen

import android.content.Context
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.taku.island.IslandLiveState
import com.android.systemui.taku.island.IslandStateCells
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * The lock screen's AI shortcuts: the AI actions apps put on their notification buttons
 * ([TakuAgentAction], docs/notification-agent-actions.md), and their runs.
 *
 * - The menu (the Taku button) lists them under the app's exact titles, in list order (newest first),
 *   one per card, at most [MAX_MENU]. Nothing is generated or ranked, and Taku adds no shortcut of its
 *   own. An app's actions appear while it holds `taku.agent.invoke` in the App Permission Center
 *   (default deny), and also while the user has not decided for it yet: picking one then asks first.
 *   An app the user turned off there, or declined on a card since the screen came on, is left out.
 * - Running one asks the assistant (`content://org.agentos.assistant.agent-actions`) to run the app's
 *   prompt and data with the notification as data; the card shows the run ([TakuAiRun]). A "reply"
 *   becomes a draft the user can rewrite (Shorter, Warmer, Cooler), edit and send through the app's own
 *   reply action, only on "Send reply"; "show" and "task" become a result the user reads.
 * - When the assistant answers `CONSENT_REQUIRED` the run waits for the user ([TakuAiRun.State.CONSENT]):
 *   a centred alert ([TakuAiConsentDialog]) asks "Allow APP to use AI actions with Taku AI?". Allow ([consent]) grants exactly the
 *   missing `needs` through the assistant's `consent` and runs the same action again at once; Don't
 *   allow ends the run, grants nothing and does not ask again for it.
 * - Runs live in memory while the lock screen shows; the screen turning off drops them ([clear]).
 *
 * Main thread, except the provider calls, which run on [worker].
 */
@SysUISingleton
class TakuLockscreenAi
@Inject
constructor(
    private val context: Context,
    private val notifications: TakuLockscreenNotifications,
) {
    data class MenuItem(val key: String, val index: Int, val label: CharSequence, val appIcon: Drawable?,
                        val packageName: String)

    private val main = Handler(Looper.getMainLooper())
    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "TakuLockscreenAi").apply { isDaemon = true }
    }
    private val granted = ConcurrentHashMap<Int, Pair<Boolean, Long>>()
    /** Apps whose prompt the user answered "Don't allow" while the lock screen showed; cleared with it. */
    private val declined: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    private val _runs = MutableStateFlow<Map<String, TakuAiRun>>(emptyMap())

    /** The run of each card that has one, by notification key. */
    val runs: StateFlow<Map<String, TakuAiRun>> = _runs.asStateFlow()

    /**
     * Runs the previous SystemUI process left (Live-OS state cells `lockscreen/ai-runs/<h>`, spec §3.5), waiting
     * for their card: a run comes back only when a card with the same notification and action
     * ([TakuAiRun.source]) is on the lock screen within [IslandStateCells.RESTORE_WINDOW_MS]. Main thread.
     */
    private var pendingRuns: Map<String, TakuAiRun> = emptyMap()

    init {
        IslandLiveState.whenLoaded { snapshot -> main.post { restore(snapshot) } }
    }

    // region Menu

    /** The menu's shortcuts for the cards on screen now. Calls the App Permission Center: not on main. */
    fun menuItems(): List<MenuItem> = notifications.cards.value.asSequence()
        .mapNotNull { card ->
            val action = card.actions.firstOrNull { it.agent != null } ?: return@mapNotNull null
            if (!mayOffer(card.sbn.uid)) return@mapNotNull null
            MenuItem(card.key, action.index, action.title, card.appIcon, card.packageName)
        }
        .take(MAX_MENU)
        .toList()

    /** Loads [menuItems] off the main thread and hands them back on it. */
    fun loadMenu(onLoaded: (List<MenuItem>) -> Unit) {
        worker.execute {
            val items = try { menuItems() } catch (error: RuntimeException) { emptyList() }
            main.post { onLoaded(items) }
        }
    }

    /**
     * Whether the menu offers this app's AI action: granted, or not decided by the user yet (the
     * lock screen asks before anything runs; nothing is granted by showing it), as tapping the card's AI
     * button asks too. Not offered when the user turned the switch off for the app (`manual:deny`; an
     * undecided `manual:unset` is offered), declined it on a card since the screen came
     * on, or the answer is unavailable, malformed or names a UID the center cannot manage. Cached
     * briefly per app.
     */
    private fun mayOffer(uid: Int): Boolean {
        if (uid in declined) return false
        val now = android.os.SystemClock.elapsedRealtime()
        granted[uid]?.let { (offer, at) -> if (now - at < GRANT_TTL_MS) return offer }
        val offer = try {
            // An availability peek: not an access decision, so the App Permission Center records nothing.
            val request = JSONObject().put("uid", uid).put("scope", SCOPE).put("audit", false)
            val reply = context.contentResolver.call(PERMISSIONS, "check", request.toString(), null)
            val verdict = JSONObject(reply?.getString("result") ?: "{}")
            verdict.optBoolean("ok") && (verdict.optBoolean("allowed") || verdict.optString("by") in UNDECIDED)
        } catch (unavailable: Exception) {
            false
        }
        granted[uid] = offer to now
        return offer
    }

    // endregion

    // region Runs

    /**
     * Starts the AI action [index] of card [key] (a menu chip, the card's AI button, or the Agent's
     * `ai run`). The card shows it working, then the draft or result.
     */
    fun run(key: String, index: Int): TakuLockscreenNotifications.Result {
        val card = notifications.cards.value.firstOrNull { it.key == key }
            ?: return TakuLockscreenNotifications.Result.error("NOT_FOUND")
        val action = card.actions.firstOrNull { it.index == index }
        val agent = action?.agent ?: return TakuLockscreenNotifications.Result.error("NOT_AI_ACTION")
        val previous = _runs.value[key]
        previous?.id?.let { cancelRemote(it) }
        val request = runRequest(card, action, agent)
        val run = TakuAiRun(key, index, action.title.toString(), agent.result, TakuAiRun.State.WORKING,
            generation = (previous?.generation ?: 0) + 1, source = fingerprint(request))
        put(run)
        start(run, "run", request)
        return TakuLockscreenNotifications.Result.OK
    }

    /**
     * The user's answer to a run waiting for consent: the consent alert's "Allow" / "Don't allow", or the Agent's
     * `ai consent KEY allow|deny` ([fromUser] false: the assistant then applies the App Permission
     * Center's Agent locks). Allow shows the working glow at once, grants the run's `needs` and runs the
     * same action again; Don't allow ends the run without granting anything.
     */
    fun consent(key: String, allow: Boolean, fromUser: Boolean): TakuLockscreenNotifications.Result {
        val run = _runs.value[key] ?: return TakuLockscreenNotifications.Result.error("NOT_FOUND")
        if (run.state != TakuAiRun.State.CONSENT) return TakuLockscreenNotifications.Result.error("NO_CONSENT_PENDING")
        val card = notifications.cards.value.firstOrNull { it.key == key }
        if (!allow || card == null) {
            if (card != null) declined += card.sbn.uid
            remove(key)
            return if (card == null) TakuLockscreenNotifications.Result.error("NOT_FOUND") else TakuLockscreenNotifications.Result.OK
        }
        val action = card.actions.firstOrNull { it.index == run.actionIndex }
        val agent = action?.agent ?: return TakuLockscreenNotifications.Result.error("NOT_AI_ACTION")
        if (fingerprint(runRequest(card, action, agent)) != run.source) return changed(key)
        val next = run.copy(state = TakuAiRun.State.WORKING, error = null, consented = true, generation = run.generation + 1)
        put(next)
        val grant = JSONObject().put("uid", card.sbn.uid).put("package", card.packageName)
            .put("grant", JSONArray(run.needs)).put("from", if (fromUser) "user" else "agent")
        val request = runRequest(card, action, agent)
        worker.execute {
            val reply = call("consent", grant)
            granted.remove(card.sbn.uid)
            main.post {
                val current = _runs.value[key] ?: return@post
                if (current.generation != next.generation) return@post
                when {
                    reply.optBoolean("ok") -> start(current, "run", request)
                    // An Agent may not grant here (for example USER_ONLY): the question stays for the user.
                    !fromUser -> put(current.copy(state = TakuAiRun.State.CONSENT, consented = false,
                        error = reply.optString("error", "CONSENT_FAILED")))
                    else -> put(current.copy(state = TakuAiRun.State.FAILED, error = reply.optString("error", "CONSENT_FAILED")))
                }
            }
        }
        return TakuLockscreenNotifications.Result.OK
    }

    private fun runRequest(card: TakuNotificationCard, action: TakuCardAction, agent: TakuAgentAction): JSONObject =
        JSONObject()
            .put("uid", card.sbn.uid)
            .put("package", card.packageName)
            .put("notificationKey", card.key)
            .put("label", action.title.toString())
            .put("prompt", agent.prompt)
            .put("data", agent.data ?: JSONObject.NULL)
            .put("result", agent.result)
            .put("notification", JSONObject()
                .put("app", card.appLabel.toString())
                .put("title", card.title.toString())
                .put("text", card.text?.toString() ?: JSONObject.NULL)
                .put("conversation", card.context?.toString() ?: JSONObject.NULL)
                .put("messages", JSONArray().apply {
                    card.details?.messages?.forEach { message ->
                        put(JSONObject().put("sender", message.sender?.toString() ?: JSONObject.NULL)
                            .put("text", message.text?.toString() ?: JSONObject.NULL))
                    }
                }))

    /** Rewrites a ready reply draft in [tone] ("shorter", "warmer", "cooler"); [draft] is the text as edited. */
    fun rewrite(key: String, tone: String, draft: String): TakuLockscreenNotifications.Result {
        val run = _runs.value[key] ?: return TakuLockscreenNotifications.Result.error("NOT_FOUND")
        if (run.mode != TakuAgentAction.RESULT_REPLY || run.state != TakuAiRun.State.READY) {
            return TakuLockscreenNotifications.Result.error("NOT_READY")
        }
        if (tone !in TONES) return TakuLockscreenNotifications.Result.error("INVALID_TONE")
        if (!current(run)) return changed(key)
        val next = run.copy(state = TakuAiRun.State.WORKING, text = draft, error = null, generation = run.generation + 1)
        put(next)
        start(next, "rewrite", JSONObject().put("id", run.id).put("tone", tone).put("draft", draft))
        return TakuLockscreenNotifications.Result.OK
    }

    /** "Send reply": the draft (as edited) through the app's own reply action; the run ends. */
    fun send(key: String, text: String?): TakuLockscreenNotifications.Result {
        val run = _runs.value[key] ?: return TakuLockscreenNotifications.Result.error("NOT_FOUND")
        if (run.mode != TakuAgentAction.RESULT_REPLY || run.state != TakuAiRun.State.READY) {
            return TakuLockscreenNotifications.Result.error("NOT_READY")
        }
        // The draft answers the notification it was written for: when the app has since reused the key
        // for other content (another chat, new messages), it is not sent there.
        if (!current(run)) return changed(key)
        val result = notifications.reply(key, run.actionIndex, text ?: run.text.orEmpty())
        if (result.ok) remove(key)
        return result
    }

    /** Whether [run]'s card still shows what the run was made from (its notification and action). */
    private fun current(run: TakuAiRun): Boolean = sourceOf(run.key, run.actionIndex) == run.source

    private fun sourceOf(key: String, index: Int): String? {
        val card = notifications.cards.value.firstOrNull { it.key == key } ?: return null
        val action = card.actions.firstOrNull { it.index == index } ?: return null
        val agent = action.agent ?: return null
        return fingerprint(runRequest(card, action, agent))
    }

    /** The run's notification changed under it: the run and its draft end, as when the card goes. */
    private fun changed(key: String): TakuLockscreenNotifications.Result {
        cancel(key)
        return TakuLockscreenNotifications.Result.error(NOTIFICATION_CHANGED)
    }

    /** Cancel, Close, or the card leaving: stops the run and drops its text. */
    fun cancel(key: String): TakuLockscreenNotifications.Result {
        val run = _runs.value[key] ?: return TakuLockscreenNotifications.Result.error("NOT_FOUND")
        run.id?.let(::cancelRemote)
        remove(key)
        return TakuLockscreenNotifications.Result.OK
    }

    /** The lock screen went away or the screen turned off: every run and its text is dropped. */
    fun clear() {
        _runs.value.values.mapNotNull { it.id }.forEach(::cancelRemote)
        _runs.value = emptyMap()
        pendingRuns = emptyMap()
        persist()
        declined.clear()
        granted.clear()
    }

    /**
     * Runs whose card is gone end with it, and so do runs whose card now shows other content: an app
     * that reuses a notification key for another message or conversation must not get the old draft.
     */
    fun retain(cards: List<TakuNotificationCard>) {
        adopt(cards)
        val byKey = cards.associateBy { it.key }
        _runs.value.values.filter { run ->
            val card = byKey[run.key] ?: return@filter true
            val action = card.actions.firstOrNull { it.index == run.actionIndex }
            val agent = action?.agent ?: return@filter true
            fingerprint(runRequest(card, action, agent)) != run.source
        }.forEach { cancel(it.key) }
    }

    private fun start(run: TakuAiRun, method: String, request: JSONObject) {
        worker.execute {
            val reply = call(method, request)
            main.post {
                val current = _runs.value[run.key] ?: return@post
                if (current.generation != run.generation) return@post
                val error = reply.optString("error", "AGENT_UNAVAILABLE")
                val needs = reply.optJSONArray("needs")?.let { list -> List(list.length()) { list.optString(it) } }
                    .orEmpty().filter { it in NEEDS }
                when {
                    reply.optBoolean("ok") -> {
                        val id = reply.optString("id")
                        put(current.copy(id = id))
                        poll(run.key, run.generation, id, 0)
                    }
                    // Only the user's consent is missing: the lock screen asks, once per run (not again after Allow).
                    error == CONSENT_REQUIRED && method == "run" && !current.consented && needs.isNotEmpty() ->
                        put(current.copy(state = TakuAiRun.State.CONSENT, needs = needs,
                            permissionMode = reply.optString("permissionMode").ifEmpty { null }))
                    else -> put(current.copy(state = TakuAiRun.State.FAILED, error = error,
                        reason = reply.optString("reason").ifEmpty { null }))
                }
            }
        }
    }

    private fun poll(key: String, generation: Int, id: String, attempt: Int) {
        worker.schedule({
            val status = call("status", JSONObject().put("id", id))
            main.post {
                val current = _runs.value[key] ?: return@post
                if (current.generation != generation) return@post
                when (status.optString("state")) {
                    "done" -> put(current.copy(state = TakuAiRun.State.READY,
                        text = status.optString("result").trim().take(TakuLockscreenNotifications.MAX_REPLY), error = null))
                    "running" -> if (attempt < MAX_POLLS) poll(key, generation, id, attempt + 1)
                    else put(current.copy(state = TakuAiRun.State.FAILED, error = "TIMEOUT"))
                    else -> put(current.copy(state = TakuAiRun.State.FAILED,
                        error = status.optString("error").ifEmpty { "FAILED" }))
                }
            }
        }, POLL_MS, TimeUnit.MILLISECONDS)
    }

    private fun cancelRemote(id: String) {
        worker.execute { call("cancel", JSONObject().put("id", id)) }
    }

    private fun call(method: String, request: JSONObject): JSONObject = try {
        val reply = context.contentResolver.call(AGENT_ACTIONS, method, request.toString(), null)
        JSONObject(reply?.getString("result") ?: "{\"ok\":false,\"error\":\"AGENT_UNAVAILABLE\"}")
    } catch (error: Exception) {
        Log.w(TAG, "Agent actions unavailable for $method", error)
        JSONObject().put("ok", false).put("error", "AGENT_UNAVAILABLE")
    }

    private fun put(run: TakuAiRun) {
        _runs.value = _runs.value + (run.key to run)
        persist()
    }

    private fun remove(key: String) {
        _runs.value = _runs.value - key
        persist()
    }

    private fun persist() {
        IslandLiveState.saveAiRuns(_runs.value.values.map(::encode))
    }

    private fun restore(snapshot: IslandLiveState.Snapshot) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!snapshot.restoring(now)) return persist()
        pendingRuns = snapshot.aiRuns.mapNotNull(::decode).filter { it.key !in _runs.value }.associateBy { it.key }
        adopt(notifications.cards.value)
        main.postDelayed({
            pendingRuns = emptyMap()
            persist()
        }, (snapshot.openedAtElapsed + IslandStateCells.RESTORE_WINDOW_MS - now).coerceAtLeast(0))
    }

    /** Takes back the pending runs whose card is here with the same notification and action. */
    private fun adopt(cards: List<TakuNotificationCard>) {
        if (pendingRuns.isEmpty()) return
        for (card in cards) {
            val run = pendingRuns[card.key] ?: continue
            val action = card.actions.firstOrNull { it.index == run.actionIndex } ?: continue
            val agent = action.agent ?: continue
            if (fingerprint(runRequest(card, action, agent)) != run.source) continue
            pendingRuns = pendingRuns - card.key
            if (card.key in _runs.value) continue
            when {
                // Still running in the assistant: follow it again.
                run.state == TakuAiRun.State.WORKING && run.id != null -> {
                    put(run)
                    poll(run.key, run.generation, run.id, 0)
                }
                // The request was in flight without an id: sending it again could act twice.
                run.state == TakuAiRun.State.WORKING -> put(run.copy(state = TakuAiRun.State.FAILED, error = INTERRUPTED))
                else -> put(run)
            }
        }
    }

    // endregion

    /** For the live state cells: a run as JSON values ([IslandStateCells] bounds it to 4 KB). */
    private fun encode(run: TakuAiRun): Map<String, Any?> = linkedMapOf(
        "key" to run.key, "actionIndex" to run.actionIndex.toLong(), "label" to run.label, "mode" to run.mode,
        "state" to run.state.name, "text" to run.text, "error" to run.error, "id" to run.id,
        "generation" to run.generation.toLong(), "needs" to run.needs, "permissionMode" to run.permissionMode,
        "reason" to run.reason, "consented" to run.consented, "source" to run.source,
    )

    private fun decode(m: Map<String, Any?>): TakuAiRun? = try {
        TakuAiRun(
            key = m["key"] as String, actionIndex = (m["actionIndex"] as Long).toInt(), label = m["label"] as String,
            mode = m["mode"] as String, state = TakuAiRun.State.valueOf(m["state"] as String),
            text = m["text"] as String?, error = m["error"] as String?, id = m["id"] as String?,
            generation = (m["generation"] as Long).toInt(),
            needs = (m["needs"] as List<*>? ?: emptyList<Any>()).filterIsInstance<String>().filter { it in NEEDS },
            permissionMode = m["permissionMode"] as String?, reason = m["reason"] as String?,
            consented = m["consented"] == true, source = m["source"] as String,
        )
    } catch (e: RuntimeException) {
        Log.w(TAG, "saved AI run dropped", e)
        null
    }

    /** For `cmd statusbar lockscreen ai`. */
    fun runsJson(): JSONArray = JSONArray().apply {
        _runs.value.values.forEach { run ->
            put(JSONObject().put("key", run.key).put("index", run.actionIndex).put("label", run.label)
                .put("result", run.mode).put("state", run.state.name.lowercase())
                .put("text", run.text ?: JSONObject.NULL).put("error", run.error ?: JSONObject.NULL)
                .put("reason", run.reason ?: JSONObject.NULL)
                // While state is "consent": what Allow grants ("scope", "ai") and the App Permission Center mode.
                .put("needs", JSONArray(run.needs))
                .put("permissionMode", run.permissionMode ?: JSONObject.NULL))
        }
    }

    companion object {
        private const val TAG = "TakuLockscreenAi"
        const val SCOPE = "taku.agent.invoke"
        const val CONSENT_REQUIRED = "CONSENT_REQUIRED"
        /** The card's notification or AI action changed since the run started; the run has ended. */
        const val NOTIFICATION_CHANGED = "NOTIFICATION_CHANGED"
        /** A run whose request was in flight when SystemUI restarted; it is not sent again. */
        const val INTERRUPTED = "INTERRUPTED"

        /** What a run was made from: its full request (notification content, action, prompt), hashed. */
        fun fingerprint(request: JSONObject): String =
            java.security.MessageDigest.getInstance("SHA-256").digest(request.toString().toByteArray())
                .joinToString("") { "%02x".format(it) }
        /** The consents the assistant names: the app's scope, and the assistant's Taku AI switch. */
        const val NEED_SCOPE = "scope"
        const val NEED_AI = "ai"
        val NEEDS = setOf(NEED_SCOPE, NEED_AI)
        /**
         * App Permission Center verdicts that are no decision of the user's for this app yet: the mode's
         * default, or a manual grant that has no value for the scope (`manual:unset`, for example one
         * saved before the scope existed). Only `manual:deny`, the user's explicit off, hides the app.
         */
        private val UNDECIDED = setOf("mode:deny", "mode:manual", "auto:manual_only", "manual:unset")
        const val MAX_MENU = 4
        val TONES = setOf("shorter", "warmer", "cooler")
        private const val GRANT_TTL_MS = 30_000L
        private const val POLL_MS = 700L
        /** About two minutes. */
        private const val MAX_POLLS = 170
        val PERMISSIONS: Uri = Uri.parse("content://org.agentos.assistant.permissions")
        val AGENT_ACTIONS: Uri = Uri.parse("content://org.agentos.assistant.agent-actions")
    }
}

/**
 * One AI action running or finished on one card. [generation] tells a newer run (or rewrite) from an
 * older answer arriving late. [text] is the draft or result; [error] a code from the assistant and
 * [reason] its `AGENT_UNAVAILABLE` reason. In [State.CONSENT], [needs] is what Allow grants.
 */
data class TakuAiRun(
    val key: String,
    val actionIndex: Int,
    val label: String,
    /** The app's result mode: "reply", "show" or "task". */
    val mode: String,
    val state: State,
    val text: String? = null,
    val error: String? = null,
    val id: String? = null,
    val generation: Int = 0,
    val needs: List<String> = emptyList(),
    /** App Permission Center mode when [needs] has "scope" (informational: Allow never changes the mode). */
    val permissionMode: String? = null,
    val reason: String? = null,
    /** The user (or an Agent) already allowed this run: it is not asked again. */
    val consented: Boolean = false,
    /** [TakuLockscreenAi.fingerprint] of the notification and action the run was made from. */
    val source: String = "",
) {
    /** CONSENT: waiting for the user's Allow or Don't allow. */
    enum class State { WORKING, READY, FAILED, CONSENT }
}
