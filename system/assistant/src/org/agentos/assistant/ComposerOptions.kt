package org.agentos.assistant

import android.content.Context
import android.content.SharedPreferences
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

internal object ComposerOptions {
    private val threadId = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
    private val monitor = ComposerPreferences::class.java
    private val connectionLock = Any()
    private val modelOptionKey = Regex("(?:composer\\.(?:${threadId.pattern})?\\.)?(?:model|effort|serviceTier)")

    private enum class Field(val key: String, val fallback: String? = null, val choices: Set<String>? = null) {
        MODEL("model"),
        EFFORT("effort"),
        SERVICE_TIER("serviceTier"),
        MULTI_AGENT("multiAgentMode", "explicitRequestOnly", setOf("explicitRequestOnly", "proactive")),
        PERMISSION("permissionMode", "full", setOf("full", "ask", "readOnly")),
        RESPONSE_STYLE("responseStyle", "concise", setOf("concise", "detailed"));

        fun storageKey(thread: String?): String = if (thread == null) key else ComposerPreferences.key(thread, key)
    }

    private val fields = Field.entries.associateBy(Field::key)

    internal class Model(val json: JSONObject) {
        val id = json.string("model") ?: throw IOException("MODEL_CATALOG_INVALID")
        val efforts = json.ids("supportedReasoningEfforts", "reasoningEffort")
        val defaultEffort = json.string("defaultReasoningEffort")?.takeIf(efforts::contains) ?: efforts.firstOrNull()
        val defaultTier = json.string("defaultServiceTier")
        val tiers = json.ids("serviceTiers", "id").ifEmpty { json.ids("additionalSpeedTiers") }
        fun supportsTier(value: String): Boolean = value == defaultTier || value in tiers
    }

    internal class Catalog(val models: JSONArray) {
        private val byId = (0 until models.length()).associate { index ->
            val model = Model(models.optJSONObject(index) ?: throw IOException("MODEL_CATALOG_INVALID"))
            model.id to model
        }
        val default = byId.values.firstOrNull { it.json.optBoolean("isDefault") } ?: byId.values.firstOrNull()
        fun resolve(id: String?): Model? = if (id == null) default else byId[id]
        fun has(id: String): Boolean = id in byId

        /** The runtime can keep deleted groups in model/list until it restarts. */
        fun withCurrentGroups(groups: JSONArray): Catalog {
            val ids = (0 until groups.length()).map { "group/" + groups.getJSONObject(it).getString("id") }.toSet()
            val current = JSONArray()
            for (model in byId.values) if (!model.id.startsWith("group/") || model.id in ids) current.put(model.json)
            return Catalog(current)
        }

        /**
         * The model a send uses for [id]. An id the catalog no longer lists (a routing group that
         * was renamed or deleted, a removed model) is never sent: it falls back to the assistant's
         * current Magpie binding ([route]), else to the catalog default (BUG-0053).
         */
        fun sendable(id: String?, route: String?): String? =
            if (id == null || has(id)) id else route ?: default?.id
    }

    /** The connection changed after these options were prepared; prepare them again. */
    class ConnectionChanged : IOException("MODEL_CONNECTION_CHANGED")

    /**
     * One send's view of the model connection: its route, catalog and [generation] were read
     * together under the connection lock. [deleted] asks the connection's authority whether a
     * model was really removed, as opposed to missing from a stale or older catalog.
     */
    class SubmissionOptions @JvmOverloads internal constructor(
        private val catalog: Catalog,
        private val route: String?,
        private val deleted: (String) -> Boolean = { false },
        private val generation: Long = connectionGeneration,
    ) {
        @Throws(Exception::class)
        fun apply(prefs: SharedPreferences, thread: String, request: JSONObject) {
            synchronized(monitor) {
                // Mode, route and the global model all move with the generation, so a request is
                // never built from one connection's preferences and another's catalog.
                if (connectionUncertain || generation != connectionGeneration) throw ConnectionChanged()
                captureSubmission(prefs, thread, request)
                // A conversation's model the catalog lacks is only replaced for this send
                // ([resolve]). It is dropped, so the conversation follows the current selection
                // again, only once the authority confirms it was deleted: a group chosen moments
                // ago in another entry may simply be missing from this send's catalog.
                val override = prefs.getString(Field.MODEL.storageKey(thread), null)?.takeUnless(String::isEmpty)
                if (override != null && catalog.sendable(override, route) != override && deleted(override)) {
                    val editor = prefs.edit()
                    for (field in MODEL_FIELDS) editor.remove(field.storageKey(thread))
                    if (editor.commit()) captureSubmission(prefs, thread, request)
                }
            }
            resolve(request)
        }

        @Throws(Exception::class)
        fun resolve(request: JSONObject) {
            val requested = request.string("model")
            val modelId = catalog.sendable(requested, route)
            if (modelId != requested) {
                // Effort and tier were chosen for the stale model; use the replacement's defaults.
                request.remove(Field.EFFORT.key)
                request.remove(Field.SERVICE_TIER.key)
                if (modelId == null) request.remove(Field.MODEL.key) else request.put(Field.MODEL.key, modelId)
            }
            val model = catalog.resolve(request.string("model"))
            for (field in Field.entries) {
                val value = effectiveValue(field, request.string(field.key), model)
                if (value != null) request.put(field.key, value)
                else if (field == Field.SERVICE_TIER) request.put(field.key, JSONObject.NULL)
                else request.remove(field.key)
            }
        }
    }

    private val MODEL_FIELDS = listOf(Field.MODEL, Field.EFFORT, Field.SERVICE_TIER)

    /**
     * Options for a send. In Magpie mode the assistant's model is the `scenes.assistant` routing
     * group, which Taku AI settings and the Magpie console change without going through this
     * class, so every send first follows the current binding (BUG-0053).
     */
    @JvmStatic
    @Throws(Exception::class)
    fun prepareSubmission(context: Context): SubmissionOptions = synchronized(connectionLock) {
        // Route, catalog and generation are one snapshot: a switch waits for it, and a send
        // prepared before a switch is refused by [SubmissionOptions.apply].
        if (connectionUncertain) readConnection(context)
        val prefs = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE)
        val route = assistantRoute(context, prefs)?.also { followRoute(prefs, it) }
        var catalog = currentCatalog(context, prefs)
        if (route != null && !catalog.has(route)) catalog = currentCatalog(context, prefs, refreshedFor(catalog))
        val magpie = prefs.getString("modelConnectionMode", "openai") == "magpie"
        SubmissionOptions(catalog, route, { id -> magpie && groupDeleted(context, id) }, connectionGeneration)
    }

    /**
     * Runs [block] with freshly prepared options, preparing them again if the connection changed
     * in between. [block] must not have effects before [SubmissionOptions.apply] succeeds.
     */
    @JvmStatic
    @Throws(Exception::class)
    fun <T> withSubmission(context: Context, block: (SubmissionOptions) -> T): T {
        var attempts = 0
        while (true) {
            try { return block(prepareSubmission(context)) }
            catch (changed: ConnectionChanged) { if (++attempts >= 3) throw changed }
        }
    }

    /**
     * Whether Magpie routing group [id] is gone from the shared Settings configuration, read now:
     * the same authority as the routing GUI. Direct models have no such authority here (the
     * runtime catalog can lag), so they are never reported deleted.
     */
    private fun groupDeleted(context: Context, id: String): Boolean {
        if (!id.startsWith("group/")) return false
        return try {
            val groups = SceneRoutes.groups(context)
            (0 until groups.length()).none { "group/" + groups.getJSONObject(it).getString("id") == id }
        } catch (_: Exception) { false }
    }

    /**
     * The catalog read again for a bound group the cached copy lacks (created moments ago). At most
     * once every few seconds, so a binding that stays missing does not page `model/list` on every
     * send; a failed read keeps the cached copy for the next one.
     */
    private fun refreshedFor(current: Catalog): Catalog {
        val now = android.os.SystemClock.elapsedRealtime()
        val cached = cachedCatalog
        val generation = connectionGeneration
        if (cached != null && cached.generation == generation && now - cached.readAt < ROUTE_REFRESH_MS) return current
        return try { fetchCatalog().also { remember(it, now, generation) } } catch (_: Exception) { current }
    }

    /** The assistant's Magpie routing group, or null outside Magpie mode or when none is bound. */
    private fun assistantRoute(context: Context, prefs: SharedPreferences): String? {
        if (prefs.getString("modelConnectionMode", "openai") != "magpie") return null
        return try { SceneRoutes.get(context, "assistant").takeUnless(String::isEmpty) } catch (_: Exception) { null }
    }

    /** Points the global model at [route]; effort and tier belonged to the previous group. */
    private fun followRoute(prefs: SharedPreferences, route: String) = synchronized(monitor) {
        if (prefs.getString(Field.MODEL.key, null) == route) return@synchronized
        connectionGeneration++
        if (!prefs.edit().putString(Field.MODEL.key, route).remove(Field.EFFORT.key).remove(Field.SERVICE_TIER.key).commit())
            throw IOException("COMPOSER_OPTIONS_WRITE_FAILED")
    }

    /** The response style a send in [thread] uses: its own override, else the global setting. */
    @JvmStatic
    fun responseStyle(prefs: SharedPreferences, thread: String): String = synchronized(monitor) {
        resolved(prefs, thread, Field.RESPONSE_STYLE) ?: "concise"
    }

    @JvmStatic
    @Throws(Exception::class)
    fun captureSubmission(prefs: SharedPreferences, thread: String, request: JSONObject) {
        synchronized(monitor) {
            for (field in Field.entries) {
                val value = resolved(prefs, thread, field)
                if (value != null) request.put(field.key, value)
                else if (field == Field.SERVICE_TIER) request.put(field.key, JSONObject.NULL)
                else request.remove(field.key)
            }
        }
    }

    @JvmStatic
    @Throws(Exception::class)
    fun call(context: Context, method: String, input: JSONObject): JSONObject {
        val thread = input.opt("threadId") as? String ?: invalid()
        if (thread.isNotEmpty() && !threadId.matches(thread)) invalid()
        val patch = when (method) {
            AgentGatewayProtocol.COMPOSER_OPTIONS_READ -> {
                if (input.length() != 1) invalid()
                null
            }
            AgentGatewayProtocol.COMPOSER_OPTIONS_WRITE -> {
                if (input.length() != 2) invalid()
                input.optJSONObject("options") ?: invalid()
            }
            else -> throw IOException("UNSUPPORTED_ACTION")
        }
        return access(context, thread, patch)
    }

    @JvmStatic
    fun callAsync(context: Context, thread: String?, options: JSONObject?, callback: NativeClient.Callback) {
        NativeClient.io.execute {
            try {
                val result = access(context, thread, options)
                NativeClient.main.post { callback.ready(result) }
            } catch (error: Exception) {
                val message = error.message ?: "RUNTIME_UNAVAILABLE"
                NativeClient.main.post { callback.failed(message) }
            }
        }
    }

    @JvmStatic
    @Throws(Exception::class)
    fun switchConnection(context: Context, mode: String, model: String): JSONObject = synchronized(connectionLock) {
        if (mode !in setOf("openai", "magpie", "agy_acp") || (mode != "openai") != model.isNotBlank() || model.length > 256)
            invalid()
        synchronized(monitor) {
            // Broker changes mode before select returns. Exclude send reservation throughout
            // that RPC and preference commit, not just while changing the local generation.
            // Invalidate first: a lost reply may still mean that the remote switch took effect.
            connectionGeneration++
            cachedCatalog = null
            connectionUncertain = true
            val selected = NativeClient.exchange(JSONObject().put("op", "modelConnection").put("action", "select")
                .put("mode", mode).put("model", model))
            syncConnection(context, selected, resetModel = true)
            connectionUncertain = false
            selected
        }
    }

    @JvmStatic
    @Throws(Exception::class)
    fun readConnection(context: Context): JSONObject = synchronized(connectionLock) {
        synchronized(monitor) {
            val state = NativeClient.exchange(JSONObject().put("op", "modelConnection").put("action", "read"))
            syncConnection(context, state, resetModel = false)
            connectionUncertain = false
            state
        }
    }

    /** The connection's mode and model without the Magpie catalog: one cheap snapshot for overview screens. */
    @JvmStatic
    @Throws(Exception::class)
    fun readConnectionSettings(context: Context): JSONObject = synchronized(connectionLock) {
        val state = NativeClient.exchange(JSONObject().put("op", "modelConnection").put("action", "settings"))
        syncConnection(context, state, resetModel = false)
        state
    }

    private fun syncConnection(context: Context, state: JSONObject, resetModel: Boolean) = synchronized(monitor) {
        val mode = state.getString("mode")
        val prefs = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE)
        val previous = prefs.getString("modelConnectionMode", "openai") ?: "openai"
        val changed = mode != previous
        // The assistant binding can change without a mode switch (a routing group renamed,
        // deleted or rebound); the global model follows it.
        val follow = mode == "magpie" && prefs.getString(Field.MODEL.key, null) != state.getString("model").takeUnless(String::isEmpty)
        if (!changed && !resetModel && !follow) return@synchronized
        // Sends prepared before this point were built for the previous mode or binding.
        connectionGeneration++
        if (changed) cachedCatalog = null
        val editor = prefs.edit()
        if (changed) {
            val saved = JSONObject()
            for ((key, value) in prefs.all) if (modelOptionKey.matches(key)) {
                if (value is String) saved.put(key, value)
                editor.remove(key)
            }
            val stored = prefs.getString("modelSettings.$mode", "{}") ?: "{}"
            val restored = try { JSONObject(stored) } catch (_: org.json.JSONException) { JSONObject() }
            for (key in restored.keys()) if (modelOptionKey.matches(key)) {
                val value = restored.opt(key)
                if (value is String) editor.putString(key, value)
            }
            editor.putString("modelSettings.$previous", saved.toString())
        }
        if (mode == "magpie" || mode == "agy_acp") {
            editor.putString("model", state.getString("model").takeUnless(String::isEmpty))
                .remove("effort").remove("serviceTier")
        }
        if (!editor.putString("modelConnectionMode", mode).commit()) throw IOException("COMPOSER_OPTIONS_WRITE_FAILED")
    }

    private fun access(context: Context, thread: String?, options: JSONObject?): JSONObject = synchronized(connectionLock) {
        val patch = options?.let(::parsePatch)
        if (connectionUncertain) readConnection(context)
        val prefs = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE)
        val route = assistantRoute(context, prefs)
        if (route != null) followRoute(prefs, route)
        val catalog = currentCatalog(context, prefs)
        synchronized(monitor) {
            if (patch != null) write(prefs, thread, patch, catalog)
            snapshot(prefs, thread, catalog, route)
        }
    }

    private class CachedCatalog(val models: String, val readAt: Long, val generation: Long)
    @Volatile private var cachedCatalog: CachedCatalog? = null
    // Guarded by monitor for sends and connectionLock for preparation/settings access.
    @Volatile private var connectionUncertain = false

    /**
     * Advances, under [monitor], whenever the connection mode or the assistant's route changes.
     * A catalog read and a prepared send belong to the generation they started in.
     */
    @Volatile var connectionGeneration = 0L
        private set

    /** Caches [catalog] only if no connection change happened while it was being read. */
    private fun remember(catalog: Catalog, readAt: Long, generation: Long) = synchronized(monitor) {
        if (generation == connectionGeneration) cachedCatalog = CachedCatalog(catalog.models.toString(), readAt, generation)
    }
    private const val CATALOG_FRESH_MS = 30_000L
    private const val CATALOG_USABLE_MS = 10 * 60_000L
    private const val ROUTE_REFRESH_MS = 5_000L

    private fun currentCatalog(context: Context, prefs: SharedPreferences, catalog: Catalog = loadCatalog()): Catalog {
        if (prefs.getString("modelConnectionMode", "openai") != "magpie") return catalog
        // Settings is the same authority used by the routing GUI. Filtering also applies to
        // cached/fallback catalogs, so a stale runtime listing cannot resurrect a deleted group.
        return catalog.withCurrentGroups(SceneRoutes.groups(context))
    }

    /**
     * The runtime's model catalog. Options are read, written and resolved on every send, so the
     * catalog is reused for a short while instead of paging through `model/list` each time, and
     * a recent copy still serves when the runtime briefly cannot answer, so a transient failure
     * does not stop a message from being sent. Changing the connection drops the copy.
     */
    private fun loadCatalog(): Catalog {
        val now = android.os.SystemClock.elapsedRealtime()
        val generation = connectionGeneration
        val cached = cachedCatalog?.takeIf { it.generation == generation }
        if (cached != null && now - cached.readAt < CATALOG_FRESH_MS) return Catalog(JSONArray(cached.models))
        return try {
            fetchCatalog().also { remember(it, now, generation) }
        } catch (failure: Exception) {
            if (cached == null || now - cached.readAt > CATALOG_USABLE_MS) throw failure
            Catalog(JSONArray(cached.models))
        }
    }

    private fun fetchCatalog(): Catalog {
        val params = JSONObject().put("limit", 100)
        var result = NativeClient.rpcSync("model/list", params)
        val models = result.optJSONArray("data") ?: throw IOException("MODEL_CATALOG_INVALID")
        var cursor = result.string("nextCursor") ?: return Catalog(models)
        val seen = HashSet<String>()
        while (seen.add(cursor)) {
            result = NativeClient.rpcSync("model/list", params.put("cursor", cursor))
            val page = result.optJSONArray("data") ?: throw IOException("MODEL_CATALOG_INVALID")
            for (index in 0 until page.length()) models.put(page.get(index))
            cursor = result.string("nextCursor") ?: return Catalog(models)
        }
        throw IOException("MODEL_CATALOG_INVALID")
    }

    private fun parsePatch(options: JSONObject): MutableMap<Field, String?> {
        if (options.length() == 0) invalid()
        val patch = LinkedHashMap<Field, String?>(options.length())
        for (key in options.keys()) {
            val field = fields[key] ?: invalid()
            val raw = options.opt(key)
            val value = if (raw === JSONObject.NULL) null else raw as? String ?: invalid()
            if (value != null && (value.isBlank() || field.choices?.contains(value) == false)) invalid()
            patch[field] = value
        }
        return patch
    }

    private fun write(prefs: SharedPreferences, thread: String?, patch: MutableMap<Field, String?>, catalog: Catalog) {
        val modelId = next(prefs, thread, Field.MODEL, patch)
        val model = catalog.resolve(modelId)
        val selectsModel = Field.MODEL in patch && patch[Field.MODEL] != null
        if (selectsModel && model == null) throw IOException("MODEL_UNAVAILABLE")
        val modelChanged = Field.MODEL in patch && modelId != resolved(prefs, thread, Field.MODEL)
        val requestedEffort = patch[Field.EFFORT]
        if (requestedEffort != null && model?.efforts?.contains(requestedEffort) != true) {
            throw IOException(if (model == null) "MODEL_UNAVAILABLE" else "EFFORT_UNSUPPORTED")
        }
        if (modelChanged && Field.EFFORT !in patch) {
            val inherited = inherited(prefs, thread, Field.EFFORT)
            val effort = if (!selectsModel && inherited != null && model?.efforts?.contains(inherited) == true) {
                inherited
            } else model?.defaultEffort
            patch[Field.EFFORT] = effort.takeUnless { it == inherited }
        }
        val requestedTier = patch[Field.SERVICE_TIER]
        if (requestedTier != null && model?.supportsTier(requestedTier) != true) {
            throw IOException(if (model == null) "MODEL_UNAVAILABLE" else "SERVICE_TIER_UNSUPPORTED")
        }
        val currentTier = resolved(prefs, thread, Field.SERVICE_TIER)
        if (modelChanged && Field.SERVICE_TIER !in patch && currentTier != null && model?.supportsTier(currentTier) != true) {
            patch[Field.SERVICE_TIER] = null
        }
        val previous = patch.keys.associateWith { prefs.getString(it.storageKey(thread), null) }
        val editor = prefs.edit()
        for ((field, value) in patch) editor.putString(field.storageKey(thread), value)
        if (editor.commit()) return
        val rollback = prefs.edit()
        for ((field, value) in previous) rollback.putString(field.storageKey(thread), value)
        rollback.apply()
        throw IOException("COMPOSER_OPTIONS_WRITE_FAILED")
    }

    private fun snapshot(prefs: SharedPreferences, thread: String?, catalog: Catalog, route: String?): JSONObject {
        val overrides = JSONObject()
        val effective = JSONObject()
        val storedModel = resolved(prefs, thread, Field.MODEL)
        // Report what a send would use, including the fallback for a stale model.
        val modelId = catalog.sendable(storedModel, route)
        val stale = modelId != storedModel
        val model = catalog.resolve(modelId)
        for (field in Field.entries) {
            val override = prefs.getString(field.storageKey(thread), null)?.takeUnless(String::isEmpty)
            overrides.put(field.key, override ?: JSONObject.NULL)
            val value = when {
                field == Field.MODEL -> modelId
                stale && field in MODEL_FIELDS -> null
                else -> override ?: inherited(prefs, thread, field)
            }
            effective.put(field.key, effectiveValue(field, value, model) ?: JSONObject.NULL)
        }
        return JSONObject().put("threadId", thread ?: JSONObject.NULL).put("options", overrides)
            .put("effective", effective).put("models", catalog.models)
    }

    private fun effectiveValue(field: Field, value: String?, model: Model?): String? {
        if (model == null) return value
        return when (field) {
            Field.MODEL -> model.id
            Field.EFFORT -> value?.takeIf(model.efforts::contains) ?: model.defaultEffort
            Field.SERVICE_TIER -> value?.takeIf(model::supportsTier) ?: model.defaultTier
            else -> value
        }
    }

    private fun resolved(prefs: SharedPreferences, thread: String?, field: Field): String? =
        prefs.getString(field.storageKey(thread), null)?.takeUnless(String::isEmpty) ?: inherited(prefs, thread, field)

    private fun inherited(prefs: SharedPreferences, thread: String?, field: Field): String? =
        (if (thread == null) null else prefs.getString(field.key, null)?.takeUnless(String::isEmpty)) ?: field.fallback

    private fun next(prefs: SharedPreferences, thread: String?, field: Field, patch: Map<Field, String?>): String? =
        if (field in patch) patch[field] ?: inherited(prefs, thread, field) else resolved(prefs, thread, field)

    private fun JSONObject.string(key: String): String? = (opt(key) as? String)?.takeUnless(String::isEmpty)

    private fun JSONObject.ids(key: String, itemKey: String? = null): Set<String> {
        val array = optJSONArray(key) ?: return emptySet()
        return buildSet {
            for (index in 0 until array.length()) {
                val id = if (itemKey == null) array.opt(index) as? String else array.optJSONObject(index)?.string(itemKey)
                if (!id.isNullOrEmpty()) add(id)
            }
        }
    }

    private fun invalid(): Nothing = throw IOException("INVALID_ARGUMENT")
}
