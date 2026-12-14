package org.agentos.agent.home.onboarding

/**
 * First-run onboarding progress, stored per Android user in `Settings.Secure`
 * [OnboardingRules.SETTING]. A factory reset clears it; a missing or unknown value means "not
 * started" ([INTRO]).
 */
enum class OnboardingStep(val id: String) {
  INTRO("intro"),
  NAME("name"),
  CONNECT_AI("connect_ai"),
  /** Agent progress marker. Like the other pending steps this stays inside the live surface. */
  ALL_SET("all_set"),
  COMPLETED("completed"),
  /** User chose to use Home now and configure AI later; never resumes automatically. */
  DISMISSED("dismissed");

  companion object {
    fun parse(raw: String?): OnboardingStep? = entries.firstOrNull { it.id == raw }
  }
}

/**
 * Whether the assistant's AI is usable, from the broker's Gemini view (gateway `accounts/agyRead`):
 * the Antigravity CLI (`agy acp`) is installed and signed in to the user's Google account.
 */
enum class AiAccess(val id: String) {
  /** The broker is still reading or verifying the account, or it cannot be reached. */
  UNKNOWN("unknown"),
  UNAVAILABLE("unavailable"),
  AVAILABLE("available"),
}

/** One service's connection on the AI step (chips: not connected, animated dots, checkmark). */
enum class Connection(val id: String) {
  UNKNOWN("unknown"),
  NOT_CONNECTED("not_connected"),
  CONNECTING("connecting"),
  CONNECTED("connected"),
}

/** The services on the AI step. [fal] is null when Taku Audio is not installed. */
data class Services(val gemini: Connection, val fal: Connection?) {
  companion object { val UNKNOWN = Services(Connection.UNKNOWN, Connection.UNKNOWN) }
}

enum class OnboardingService(val id: String) {
  /** Gemini through the Antigravity CLI and the user's Google subscription: the assistant's AI. */
  GEMINI("gemini"),
  /** fal speech and media, a Taku Audio key. */
  FAL("fal");

  companion object { fun parse(raw: String?) = entries.firstOrNull { it.id == raw } }
}

/** The authoritative inputs; GUI and Agents both decide from these. */
data class OnboardingFacts(
  val stored: OnboardingStep?,
  /** Setup wizard finished, device provisioned and this user unlocked, all confirmed. */
  val phoneReady: Boolean,
  val ai: AiAccess,
  /** Memory `userName` is set; null when Memory could not be read. */
  val nameSet: Boolean?,
  /** Explicit local replay; retains real accounts and never bypasses Continue validation. */
  val testMode: Boolean = false,
  /** A pending live run must survive a change in account status until the owner leaves it. */
  val liveInProgress: Boolean = false,
  /** A failed host yields Home without settling this user's onboarding. */
  val liveUnavailable: Boolean = false,
)

sealed interface OnboardingDecision {
  data class Hidden(val reason: String) : OnboardingDecision
  data class Show(val step: OnboardingStep) : OnboardingDecision
}

class OnboardingException(val code: String, message: String) : Exception(message)

/** The user's choices on the card. Agents send the same actions through the provider. */
enum class OnboardingAction(val id: String) {
  SET_UP("set-up"),
  SUBMIT_NAME("submit-name"),
  SKIP_NAME("skip-name"),
  /** "Continue" on the AI step, once AI is available: on to "You’re all set". */
  FINISH("finish"),
  /** "I’ll explore" on "You’re all set": onboarding is complete. */
  EXPLORE("explore"),
}

object OnboardingRules {
  const val SETTING = "taku_onboarding_step"
  /** Per-user opt-in; only the exact value "1" enables replay. Defaults off. */
  const val TEST_SETTING = "taku_onboarding_test_mode"
  /** Memory's `userName` until the user picks one (`MemoryStore.userName()`). */
  const val MEMORY_UNSET_NAME = "我"
  /** Memory's own limit (`MemoryStore.configure`); Memory remains the authority. */
  const val NAME_MAX = 20

  const val HIDDEN_COMPLETED = "completed"
  const val HIDDEN_DISMISSED = "dismissed"
  const val HIDDEN_AI = "ai_available"
  const val HIDDEN_AI_UNKNOWN = "ai_unknown"
  const val HIDDEN_PHONE = "phone_not_ready"
  const val HIDDEN_LIVE = "live_unavailable"

  /**
   * A fresh run waits for the account check. Once shown or restored, the live surface stays
   * available through account changes. Terminal choices and an unavailable host always win.
   */
  fun decide(facts: OnboardingFacts): OnboardingDecision = when {
    facts.stored == OnboardingStep.COMPLETED -> OnboardingDecision.Hidden(HIDDEN_COMPLETED)
    facts.stored == OnboardingStep.DISMISSED -> OnboardingDecision.Hidden(HIDDEN_DISMISSED)
    facts.liveUnavailable -> OnboardingDecision.Hidden(HIDDEN_LIVE)
    facts.stored == OnboardingStep.CONNECT_AI || facts.stored == OnboardingStep.ALL_SET ->
      if (facts.phoneReady) OnboardingDecision.Show(facts.stored) else OnboardingDecision.Hidden(HIDDEN_PHONE)
    facts.testMode -> if (facts.phoneReady)
      OnboardingDecision.Show(facts.stored ?: OnboardingStep.INTRO)
      else OnboardingDecision.Hidden(HIDDEN_PHONE)
    facts.liveInProgress -> if (facts.phoneReady)
      OnboardingDecision.Show(resolve(facts.stored ?: OnboardingStep.INTRO, facts.nameSet))
      else OnboardingDecision.Hidden(HIDDEN_PHONE)
    facts.ai == AiAccess.AVAILABLE -> OnboardingDecision.Hidden(HIDDEN_AI)
    facts.ai == AiAccess.UNKNOWN -> OnboardingDecision.Hidden(HIDDEN_AI_UNKNOWN)
    !facts.phoneReady -> OnboardingDecision.Hidden(HIDDEN_PHONE)
    else -> OnboardingDecision.Show(resolve(facts.stored ?: OnboardingStep.INTRO, facts.nameSet))
  }

  /** Recognize existing users without interrupting a live run or settling a failed mount. */
  fun shouldComplete(facts: OnboardingFacts): Boolean =
    !facts.liveUnavailable && !facts.liveInProgress && !facts.testMode &&
      !isTerminal(facts.stored) && facts.stored != OnboardingStep.CONNECT_AI &&
      facts.stored != OnboardingStep.ALL_SET && facts.ai == AiAccess.AVAILABLE

  /** Settled onboarding stays hidden even after AI becomes unavailable. */
  fun isTerminal(step: OnboardingStep?): Boolean = step == OnboardingStep.COMPLETED || step == OnboardingStep.DISMISSED

  /** The live surface owns all visible steps, including a previously saved ALL_SET. */
  fun takesOverHome(step: OnboardingStep?): Boolean = step != null && !isTerminal(step)

  /** Local escape, including when AI is unavailable or still connecting. Repeats are harmless. */
  fun dismiss(current: OnboardingStep?): OnboardingStep = when (current) {
    OnboardingStep.CONNECT_AI, OnboardingStep.DISMISSED -> OnboardingStep.DISMISSED
    OnboardingStep.COMPLETED -> OnboardingStep.COMPLETED
    else -> throw OnboardingException("WRONG_STEP", "dismiss applies to step connect_ai")
  }

  /** Continue needs a working AI: Gemini signed in. */
  fun canFinish(facts: OnboardingFacts): Boolean = facts.ai == AiAccess.AVAILABLE

  /** Skips steps that are already done: the name step when Memory already has a name. */
  fun resolve(step: OnboardingStep, nameSet: Boolean?, testMode: Boolean = false): OnboardingStep =
    if (!testMode && step == OnboardingStep.NAME && nameSet == true) OnboardingStep.CONNECT_AI else step

  /** The step after [action]; throws `WRONG_STEP` when the card is not showing that step. */
  fun advance(current: OnboardingStep, action: OnboardingAction): OnboardingStep {
    val expected = when (action) {
      OnboardingAction.SET_UP -> OnboardingStep.INTRO
      OnboardingAction.SUBMIT_NAME, OnboardingAction.SKIP_NAME -> OnboardingStep.NAME
      OnboardingAction.FINISH -> OnboardingStep.CONNECT_AI
      OnboardingAction.EXPLORE -> OnboardingStep.ALL_SET
    }
    if (current != expected)
      throw OnboardingException("WRONG_STEP", "${action.id} applies to step ${expected.id}; onboarding is at ${current.id}")
    return when (action) {
      OnboardingAction.SET_UP -> OnboardingStep.NAME
      OnboardingAction.SUBMIT_NAME, OnboardingAction.SKIP_NAME -> OnboardingStep.CONNECT_AI
      OnboardingAction.FINISH -> OnboardingStep.ALL_SET
      OnboardingAction.EXPLORE -> OnboardingStep.COMPLETED
    }
  }

  /**
   * AI availability from agy's `state` (gateway `accounts/agyRead`): signed in is available; a
   * missing sign-in or a missing CLI is unavailable; checking, a transient failure or anything
   * unknown is not settled either way.
   */
  fun aiAccess(agyState: String?): AiAccess = when (agyState) {
    "ready" -> AiAccess.AVAILABLE
    "needs_login", "agy_missing" -> AiAccess.UNAVAILABLE
    else -> AiAccess.UNKNOWN
  }

  /** The Gemini chip from agy's `state` and its sign-in `phase`. */
  fun geminiConnection(agyState: String?, signInPhase: String?): Connection = when {
    agyState == "ready" -> Connection.CONNECTED
    signInPhase in SIGNING_IN_PHASES -> Connection.CONNECTING
    aiAccess(agyState) == AiAccess.UNAVAILABLE -> Connection.NOT_CONNECTED
    else -> Connection.UNKNOWN
  }

  private val SIGNING_IN_PHASES = setOf("starting", "pending", "verifying")

  /** An API key as the key stores accept it (Taku Audio's fal key). */
  fun key(raw: String?): String {
    val key = raw?.trim().orEmpty()
    if (key.isEmpty() || key.length > 4096 || key.any { it.isWhitespace() || it == ',' })
      throw OnboardingException("INVALID_KEY", "key must be one complete API key")
    return key
  }

  fun canSaveKey(draft: String): Boolean = runCatching { key(draft) }.isSuccess

  /** The authorization code Google shows after sign-in, as agy accepts it (`accounts/agyCode`). */
  fun code(raw: String?): String {
    val code = raw?.trim().orEmpty()
    if (code.isEmpty() || code.length > 4096 || code.any { it.isWhitespace() })
      throw OnboardingException("INVALID_CODE", "paste the one code Google shows")
    return code
  }

  fun canSubmitCode(draft: String): Boolean = runCatching { code(draft) }.isSuccess

  /**
   * The broker's pending Google sign-in page, or null when there is none or it is not safe to
   * send the user to: an https page on `accounts.google.com` itself, with no port or user info.
   */
  fun googleSignInPage(url: String?): String? {
    val u = url?.trim().orEmpty()
    val host = HTTPS_URL.matchEntire(u)?.groupValues?.get(1)?.lowercase() ?: return null
    return u.takeIf { host == GOOGLE_SIGN_IN_HOST }
  }

  /** An https URL with a bare host (no port or user info); group 1 is the host. */
  private val HTTPS_URL = Regex("https://([^/?#:@]+)(?:[/?#].*)?")
  private const val GOOGLE_SIGN_IN_HOST = "accounts.google.com"

  /** Trimmed name, or `INVALID_NAME` (the same rule Memory enforces). */
  fun name(raw: String?): String {
    val name = raw?.trim().orEmpty()
    if (name.isEmpty() || name.length > NAME_MAX)
      throw OnboardingException("INVALID_NAME", "name must be 1–$NAME_MAX characters")
    return name
  }

  fun canContinue(draft: String): Boolean = draft.trim().let { it.isNotEmpty() && it.length <= NAME_MAX }

  fun isNameSet(userName: String?): Boolean =
    !userName.isNullOrBlank() && userName.trim() != MEMORY_UNSET_NAME
}
