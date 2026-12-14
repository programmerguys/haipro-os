package org.agentos.agent.home.onboarding

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import java.io.File
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.agentos.agent.home.assistant.AgentGateway
import org.agentos.agent.home.assistant.GatewayException
import org.json.JSONObject

/**
 * The one onboarding state for this Android user, shared by the Home card and Agents
 * (`content://org.agentos.agent.home-onboarding`). Sources of truth:
 * - progress: `Settings.Secure` [OnboardingRules.SETTING] (per user; cleared by factory reset);
 * - AI and Gemini, including a pending Google sign-in page: the broker's Gemini (agy) view
 *   through the assistant gateway (`accounts/agyRead`);
 * - Fal: Taku Audio's key status (`content://org.agentos.audio.open-access` `settings`);
 * - name: Memory `userName` (`content://org.agentos.memory.open-access`).
 * Blocking methods run on the caller's thread: an IO dispatcher or a provider binder thread.
 */
class OnboardingRepository private constructor(context: Context) {
  /** A one-off message for the screen setting up [service], such as why its connection failed. */
  data class Notice(val service: OnboardingService, val text: String)

  data class State(
    val facts: OnboardingFacts,
    val decision: OnboardingDecision,
    val userName: String?,
    val services: Services,
    /** Google's sign-in page while a Gemini sign-in waits for its code; else null. */
    val signIn: String?,
  ) {
    val step: OnboardingStep? get() = (decision as? OnboardingDecision.Show)?.step
    val canFinish: Boolean get() = step == OnboardingStep.CONNECT_AI && OnboardingRules.canFinish(facts)
  }

  private val app = context.applicationContext
  private val resolver = app.contentResolver
  private val gateway = AgentGateway(resolver)
  // A failed background read or write is logged; it must never take Home down.
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.w(TAG, "onboarding update failed", e) })
  private val lock = Any()
  private val liveUser = app.getSystemService(UserManager::class.java)?.isSystemUser == true
  private val liveFile by lazy { File(app.noBackupFilesDir, "live-onboard.json") }
  private val liveStore by lazy { OnboardStore(liveFile) }
  @Volatile private var liveStarted = liveUser && liveFile.exists()
  @Volatile private var liveUnavailable = false
  private val island = OnboardingIsland(app)

  @Volatile private var ai = AiAccess.UNKNOWN
  @Volatile private var services = Services.UNKNOWN
  @Volatile private var signIn: String? = null
  /** Guards read-modify-write of [ai], [services] and [settledAt] from concurrent readers. */
  private val factsLock = Any()
  /** When the account last gave a settled answer ([SystemClock.elapsedRealtime]). */
  private var settledAt = 0L
  /** Consecutive account reads the gateway could not answer; slows the poll down. */
  @Volatile private var accountFailures = 0
  @Volatile private var userName: String? = null
  @Volatile private var nameKnown = false
  @Volatile private var foreground = false

  private val mutable = MutableStateFlow(snapshotOf(facts()))
  val state: StateFlow<State> = mutable
  private val noticeFlow = MutableSharedFlow<Notice>(extraBufferCapacity = 4)
  /** One-off messages, each for the screen setting up its service (why a sign-in did not connect). */
  val notices: SharedFlow<Notice> = noticeFlow

  private var poll: Job? = null
  private var signInWatch: Job? = null

  init {
    val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
      override fun onChange(selfChange: Boolean) { scope.launch {
        publish()
        // A completed run stops polling. Replaying it must resume real account updates.
        if (foreground && poll?.isActive != true) setForeground(true)
      } }
    }
    for (uri in listOf(
      Settings.Secure.getUriFor(OnboardingRules.SETTING),
      Settings.Secure.getUriFor(OnboardingRules.TEST_SETTING),
      Settings.Secure.getUriFor(USER_SETUP_COMPLETE),
      Settings.Global.getUriFor(Settings.Global.DEVICE_PROVISIONED),
    )) resolver.registerContentObserver(uri, false, observer)
    scope.launch { refresh() }
  }

  /**
   * Home in the foreground: re-read now, then poll while onboarding is pending, so the card
   * appears as soon as every condition is confirmed. The island pill is only for while Home is
   * away; the card itself shows progress when Home is visible.
   */
  fun setForeground(foreground: Boolean) {
    this.foreground = foreground
    if (foreground) island.clear()
    poll?.cancel()
    poll = if (!foreground) null else scope.launch {
      runCatching { refresh() }.onFailure { Log.w(TAG, "onboarding refresh failed", it) }
      while (isActive && !OnboardingRules.isTerminal(state.value.facts.stored)) {
        // An unreachable gateway (no assistant on this build, broker down) backs off to 1 min.
        delay((POLL_MS shl accountFailures.coerceAtMost(4)).coerceAtMost(MAX_POLL_MS))
        runCatching { refresh() }.onFailure { Log.w(TAG, "onboarding refresh failed", it) }
      }
    }
  }

  /**
   * Every pending step may exit through the live surface, so keep the account current for all
   * of them. [full] (Agents' [describe]) reads every source once, whatever the step.
   */
  fun refresh(full: Boolean = false): State {
    val stored = stored()
    val pending = !OnboardingRules.isTerminal(stored)
    if (full || pending) readGemini()
    if (full || stored == OnboardingStep.CONNECT_AI) {
      val fal = readFal()
      updateServices { it.copy(fal = fal) }
    }
    // Read the name once; re-read it only while the card shows the intro or name step (an Agent
    // may set it there). A hidden card does not call Memory on every poll.
    val shown = (OnboardingRules.decide(facts()) as? OnboardingDecision.Show)?.step
    if (!OnboardingRules.isTerminal(stored) && (!nameKnown || shown == OnboardingStep.INTRO || shown == OnboardingStep.NAME)) readName()
    return publish()
  }

  /** Runs one card action exactly as the GUI does; returns the new state. */
  fun perform(action: OnboardingAction, rawName: String? = null): State = synchronized(lock) {
    val facts = facts()
    val step = shownStep(facts)
    var next = OnboardingRules.advance(step, action)
    when (action) {
      OnboardingAction.SUBMIT_NAME -> saveName(OnboardingRules.name(rawName))
      OnboardingAction.SET_UP -> readName()
      OnboardingAction.SKIP_NAME, OnboardingAction.EXPLORE -> Unit
      OnboardingAction.FINISH -> if (!OnboardingRules.canFinish(facts))
        throw OnboardingException("AI_NOT_CONNECTED", "sign in to Gemini before finishing")
    }
    next = OnboardingRules.resolve(next, nameSet(), facts.testMode)
    write(next)
    publish()
  }

  /**
   * Connects one service from the AI step, through the same operation as its settings page:
   * Gemini starts agy's Google sign-in and returns at once with Google's page in [State.signIn]
   * (the card opens it in the browser and takes the code Google shows, [submitCode]); Fal saves
   * the pasted key.
   */
  fun connect(service: OnboardingService, rawKey: String? = null): State {
    if (shownStep(facts()) != OnboardingStep.CONNECT_AI)
      throw OnboardingException("WRONG_STEP", "services are connected on the connect_ai step")
    connectService(service, rawKey)
    return refresh()
  }

  /**
   * The Gemini or Fal setup page reopened after onboarding (a card that needs Gemini, or voice
   * input that needs a Fal key): the same operations as [connect], with the same validation, at
   * any step. Gemini takes no key here either: this starts its sign-in.
   */
  fun setUp(service: OnboardingService, rawKey: String?): Connection {
    connectService(service, rawKey)
    return serviceStatus(service)
  }

  /** The current Gemini or Fal connection, read from its authority. Fal is `unknown` without Taku Audio. */
  fun serviceStatus(service: OnboardingService): Connection = when (service) {
    OnboardingService.GEMINI -> { readGemini(); publish(); services.gemini }
    OnboardingService.FAL -> (readFal() ?: Connection.UNKNOWN).also { status -> updateServices { if (it.fal != null) it.copy(fal = status) else it } }
  }

  /** Gemini: starts its sign-in (no key). Fal: saves the pasted key. */
  private fun connectService(service: OnboardingService, rawKey: String?) {
    when (service) {
      OnboardingService.GEMINI -> {
        if (rawKey != null) throw OnboardingException("UNSUPPORTED_PARAMETER", "gemini signs in through Google's page; no key")
        startSignIn()
      }
      OnboardingService.FAL -> saveFal(OnboardingRules.key(rawKey))
    }
  }

  /**
   * Starts agy's Google sign-in (gateway `accounts/agySignIn`, as the Accounts page does). Nothing
   * starts while Gemini is already signed in.
   */
  private fun startSignIn() {
    readGemini()
    if (services.gemini == Connection.CONNECTED) return
    applyGemini(call("accounts/agySignIn"))
    publish()
    watchSignIn()
  }

  /**
   * Sends the code Google showed to agy (gateway `accounts/agyCode`). The code is validated here
   * and goes only to the gateway; it is never kept or logged.
   */
  fun submitCode(rawCode: String?): State {
    val code = OnboardingRules.code(rawCode)
    applyGemini(call("accounts/agyCode", JSONObject().put("code", code)))
    publish()
    watchSignIn()
    return refresh()
  }

  /** Cancels a pending Gemini sign-in, as the Accounts page's "Cancel this sign-in". */
  fun cancelSignIn(): State {
    call("accounts/agyCancel")
    signInWatch?.cancel()
    synchronized(factsLock) { signIn = null }
    island.clear()
    return refresh()
  }

  /** Exit immediately without calling the broker, changing credentials or waiting for a key save. */
  fun dismiss(): State = synchronized(lock) {
    write(OnboardingRules.dismiss(stored()))
    stopOnboarding()
  }

  private fun stopOnboarding(): State {
    poll?.cancel()
    signInWatch?.cancel()
    island.clear()
    return publish()
  }

  /** Only for a failed native mount. No Settings write, no draft mutation, no account refresh. */
  fun hideForSession() {
    synchronized(lock) {
      liveUnavailable = true
      mutable.value = snapshotOf(mutable.value.facts.copy(liveUnavailable = true))
    }
  }

  internal fun liveRead(): JSONObject = synchronized(lock) {
    liveStore.read().response(facts())
  }

  internal fun liveSave(expectedRevision: Int, answers: JSONObject): JSONObject = synchronized(lock) {
    val current = facts()
    liveStore.save(expectedRevision, answers, current).response(current)
  }

  /** The live surface may resume before the first account poll, including a saved ALL_SET. */
  internal fun liveEnter(expectedRevision: Int): JSONObject {
    if (ai == AiAccess.UNKNOWN) readGemini()
    return synchronized(lock) {
      val saved = liveStore.enter(expectedRevision, facts(), ::write)
      saved.response(stopOnboarding().facts)
    }
  }

  /** Start over without clearing accounts or Memory. Test mode keeps the intro visible. */
  fun reset(): State = synchronized(lock) {
    if (liveUser) liveStore.reset(::write)
    else write(OnboardingStep.INTRO)
    liveUnavailable = false
    liveStarted = liveUser
    refresh().also { if (foreground) setForeground(true) }
  }

  /** The authoritative snapshot for Agents; dismiss can return local progress without external reads. */
  fun describe(refreshSources: Boolean = true): JSONObject {
    val s = if (refreshSources) refresh(full = true) else publish()
    val decision = s.decision
    return JSONObject()
      .put("setting", OnboardingRules.SETTING)
      .put("testModeSetting", OnboardingRules.TEST_SETTING)
      .put("testMode", s.facts.testMode)
      .put("stored", s.facts.stored?.id ?: JSONObject.NULL)
      .put("visible", decision is OnboardingDecision.Show)
      .put("step", s.step?.id ?: JSONObject.NULL)
      .put("hiddenReason", (decision as? OnboardingDecision.Hidden)?.reason ?: JSONObject.NULL)
      .put("phoneReady", s.facts.phoneReady)
      .put("ai", s.facts.ai.id)
      .put("nameSet", s.facts.nameSet ?: JSONObject.NULL)
      .put("canFinish", s.canFinish)
      .put("canDismiss", s.step == OnboardingStep.CONNECT_AI)
      .put("services", JSONObject()
        .put("gemini", s.services.gemini.id)
        .put("fal", s.services.fal?.id ?: JSONObject.NULL))
      .put("geminiSignIn", s.signIn?.let { JSONObject().put("url", it) } ?: JSONObject.NULL)
  }

  private fun shownStep(facts: OnboardingFacts): OnboardingStep = when (val decision = OnboardingRules.decide(facts)) {
    is OnboardingDecision.Show -> decision.step
    is OnboardingDecision.Hidden -> throw OnboardingException(
      when (decision.reason) {
        OnboardingRules.HIDDEN_PHONE -> "PHONE_NOT_READY"
        OnboardingRules.HIDDEN_AI_UNKNOWN -> "AI_STATUS_UNKNOWN"
        else -> "ALREADY_COMPLETED"
      },
      "onboarding is not showing (${decision.reason})",
    )
  }

  /**
   * Follows a Gemini sign-in: while the user is on Google's page in the browser the island shows
   * "Signing in…", and a brief "Connected" when it lands; in front, the card itself shows progress.
   */
  private fun watchSignIn() {
    signInWatch?.cancel()
    signInWatch = scope.launch {
      val deadline = SystemClock.elapsedRealtime() + SIGN_IN_MS
      try {
        while (isActive && !OnboardingRules.isTerminal(stored()) && SystemClock.elapsedRealtime() < deadline) {
          delay(SIGN_IN_POLL_MS)
          runCatching { readGemini(); publish() }
          if (!isActive || OnboardingRules.isTerminal(stored())) return@launch
          when (services.gemini) {
            Connection.CONNECTING, Connection.UNKNOWN -> if (foreground) island.clear() else island.signingIn()
            Connection.CONNECTED -> {
              // The pill is for while Home is away; in front, the card itself turns connected.
              if (!foreground) {
                island.connected()
                delay(CONNECTED_PILL_MS)
              }
              return@launch
            }
            Connection.NOT_CONNECTED -> return@launch
          }
        }
      } finally {
        island.clear()
      }
    }
  }

  private fun publish(): State = synchronized(lock) {
    var facts = facts()
    if (OnboardingRules.shouldComplete(facts)) {
      write(OnboardingStep.COMPLETED)
      facts = facts()
    } else {
      // Persist a skipped step so Agents and a later resume see where the card really is.
      val shown = (OnboardingRules.decide(facts) as? OnboardingDecision.Show)?.step
      if (shown != null && facts.stored != null && shown != facts.stored) { write(shown); facts = facts() }
    }
    return snapshotOf(facts).also { mutable.value = it }
  }

  private fun snapshotOf(facts: OnboardingFacts): State {
    val decision = OnboardingRules.decide(facts)
    if (liveUser && decision is OnboardingDecision.Show) liveStarted = true
    return State(facts, decision, userName.takeIf { OnboardingRules.isNameSet(it) }, services,
      signIn.takeIf { services.gemini == Connection.CONNECTING })
  }

  private fun facts(): OnboardingFacts {
    val step = stored()
    return OnboardingFacts(step, phoneReady(), ai, nameSet(),
      Settings.Secure.getString(resolver, OnboardingRules.TEST_SETTING) == "1",
      liveInProgress = liveStarted || (liveUser && OnboardingRules.takesOverHome(step)),
      liveUnavailable = liveUnavailable)
  }

  private fun nameSet(): Boolean? = if (nameKnown) OnboardingRules.isNameSet(userName) else null

  private fun stored(): OnboardingStep? = OnboardingStep.parse(Settings.Secure.getString(resolver, OnboardingRules.SETTING))

  private fun write(step: OnboardingStep) {
    val saved = try {
      Settings.Secure.putString(resolver, OnboardingRules.SETTING, step.id)
    } catch (e: SecurityException) {
      Log.w(TAG, "cannot write ${OnboardingRules.SETTING}", e)
      false
    }
    if (!saved) throw OnboardingException("SETTINGS_WRITE_FAILED", "could not save ${OnboardingRules.SETTING}")
  }

  private fun phoneReady(): Boolean {
    val provisioned = Settings.Global.getInt(resolver, Settings.Global.DEVICE_PROVISIONED, 0) == 1
    // Unreadable means unconfirmed, and unconfirmed keeps the card hidden.
    val setupComplete = try {
      Settings.Secure.getInt(resolver, USER_SETUP_COMPLETE, 0) == 1
    } catch (e: SecurityException) {
      Log.w(TAG, "cannot read $USER_SETUP_COMPLETE", e)
      false
    }
    val unlocked = app.getSystemService(UserManager::class.java)?.isUserUnlocked ?: true
    return provisioned && setupComplete && unlocked
  }

  /**
   * AI availability and the Gemini chip from one `accounts/agyRead`; reports a failed sign-in once.
   * An unsettled or failed read keeps the last settled answer for [UNSETTLED_GRACE_MS], so one
   * busy gateway call or a broker restart does not hide a card the user is working in. Longer
   * than that, it is unknown again (and an unknown status never shows the card).
   */
  private fun readGemini() {
    val view = try {
      gateway.call("accounts/agyRead").also { accountFailures = 0 }
    } catch (e: GatewayException) {
      Log.w(TAG, "gemini status unavailable: ${e.code}")
      accountFailures = (accountFailures + 1).coerceAtMost(8)
      synchronized(factsLock) { if (!withinGrace()) { ai = AiAccess.UNKNOWN; services = services.copy(gemini = Connection.UNKNOWN); signIn = null } }
      return
    }
    applyGemini(view)
  }

  /** Applies one agy view (an `accounts/agy*` reply) to [ai], the Gemini chip and [signIn]. */
  private fun applyGemini(view: JSONObject) {
    val state = view.optString("state")
    val signInView = view.optJSONObject("signIn") ?: JSONObject()
    val phase = signInView.optString("phase", "idle")
    val read = OnboardingRules.aiAccess(state)
    val gemini = OnboardingRules.geminiConnection(state, phase)
    // Read the previous chip and write the new one atomically, so two concurrent reads of the
    // same failure report it once and neither overwrites the other's Fal update.
    val failed = synchronized(factsLock) {
      val previous = services.gemini
      if (read != AiAccess.UNKNOWN) { ai = read; settledAt = SystemClock.elapsedRealtime() }
      else if (!withinGrace()) ai = AiAccess.UNKNOWN
      if (gemini != Connection.UNKNOWN || !withinGrace()) {
        services = services.copy(gemini = gemini)
        // Only "pending" carries Google's page; every other phase clears it.
        signIn = if (phase == "pending") OnboardingRules.googleSignInPage(signInView.optString("url")) else null
      }
      previous == Connection.CONNECTING && phase == "failed"
    }
    if (failed) noticeFlow.tryEmit(Notice(OnboardingService.GEMINI, FAILED))
  }

  /** A settled account answer is recent enough to stand in for an unsettled or failed read. Under [factsLock]. */
  private fun withinGrace(): Boolean = ai != AiAccess.UNKNOWN && SystemClock.elapsedRealtime() - settledAt < UNSETTLED_GRACE_MS

  private fun updateServices(change: (Services) -> Services) = synchronized(factsLock) { services = change(services) }

  /** Null when Taku Audio is not installed (component builds): the Fal chip is hidden. */
  private fun readFal(): Connection? {
    if (app.packageManager.resolveContentProvider(AUDIO.authority!!, 0) == null) return null
    return try {
      if (audio(JSONObject().put("action", "read")).optJSONObject("fal")?.optBoolean("configured") == true) Connection.CONNECTED
      else Connection.NOT_CONNECTED
    } catch (e: OnboardingException) {
      Log.w(TAG, "fal status unavailable: ${e.code}")
      Connection.UNKNOWN
    }
  }

  private fun saveFal(key: String) {
    audio(JSONObject().put("action", "saveFalKey").put("key", key))
  }

  private fun call(action: String, params: JSONObject = JSONObject()): JSONObject = try {
    gateway.call(action, params)
  } catch (e: GatewayException) {
    throw OnboardingException(e.code, e.message ?: e.code)
  }

  private fun audio(arg: JSONObject): JSONObject {
    val bundle = try {
      resolver.call(AUDIO, "settings", arg.toString(), null)
    } catch (e: RuntimeException) {
      throw OnboardingException("AUDIO_UNAVAILABLE", e.message ?: "Taku Audio is unavailable")
    } ?: throw OnboardingException("AUDIO_UNAVAILABLE", "Taku Audio is unavailable")
    val envelope = envelope(bundle.getString("result"), "AUDIO_UNAVAILABLE", "Taku Audio")
    if (!envelope.optBoolean("ok")) {
      val code = envelope.optString("code").ifBlank { "KEY_NOT_SAVED" }
      throw OnboardingException(if (code == "INVALID_ARGUMENT") "INVALID_KEY" else code, envelope.optString("message", code))
    }
    return envelope.optJSONObject("result") ?: JSONObject()
  }

  private fun readName() {
    try {
      val status = memory("status", JSONObject())
      userName = status.optString("userName")
      nameKnown = true
    } catch (e: OnboardingException) {
      Log.w(TAG, "memory status unavailable: ${e.message}")
    }
  }

  private fun saveName(name: String) {
    val config = try {
      memory("configure", JSONObject().put("userName", name))
    } catch (e: OnboardingException) {
      throw OnboardingException("NAME_NOT_SAVED", e.message ?: "Memory did not save the name")
    }
    userName = config.optString("userName", name)
    nameKnown = true
  }

  private fun memory(method: String, arg: JSONObject): JSONObject {
    val bundle = try {
      resolver.call(MEMORY, method, arg.toString(), null)
    } catch (e: RuntimeException) {
      throw OnboardingException("MEMORY_UNAVAILABLE", e.message ?: "Memory is unavailable")
    } ?: throw OnboardingException("MEMORY_UNAVAILABLE", "Memory is unavailable")
    val envelope = envelope(bundle.getString("result"), "MEMORY_UNAVAILABLE", "Memory")
    if (!envelope.optBoolean("ok")) throw OnboardingException("MEMORY_ERROR", envelope.optString("message", "Memory rejected the request"))
    return envelope.optJSONObject("result") ?: JSONObject()
  }

  /** A provider's `{ok, result}` envelope; missing or malformed is [code], never a raw JSON error. */
  private fun envelope(raw: String?, code: String, source: String): JSONObject = try {
    JSONObject(raw ?: throw OnboardingException(code, "$source returned nothing"))
  } catch (e: org.json.JSONException) {
    throw OnboardingException(code, "$source returned an invalid result")
  }

  companion object {
    private const val TAG = "TakuOnboarding"
    /** `Settings.Secure.USER_SETUP_COMPLETE` (hidden constant; per user). */
    private const val USER_SETUP_COMPLETE = "user_setup_complete"
    private const val POLL_MS = 3_000L
    private const val MAX_POLL_MS = 60_000L
    /** How long a settled account answer outlives failed or unsettled reads (a few polls). */
    private const val UNSETTLED_GRACE_MS = 15_000L
    private const val SIGN_IN_POLL_MS = 1_500L
    private const val SIGN_IN_MS = 15 * 60_000L
    private const val CONNECTED_PILL_MS = 3_000L
    private const val FAILED = "Gemini sign-in didn’t finish. Try again."
    private val MEMORY: Uri = Uri.parse("content://org.agentos.memory.open-access")
    private val AUDIO: Uri = Uri.parse("content://org.agentos.audio.open-access")

    @Volatile private var instance: OnboardingRepository? = null
    fun get(context: Context): OnboardingRepository =
      instance ?: synchronized(this) { instance ?: OnboardingRepository(context).also { instance = it } }
  }
}
