// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.onboarding

import android.content.Context
import android.os.UserHandle
import android.os.UserManager
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.json.JSONObject
import org.json.JSONTokener

/** The live surface owns its answers, never the account state or the authoritative onboarding step. */
internal object OnboardBridge {
  fun read(context: Context): String = respond(context) { it.liveRead() }

  fun save(context: Context, expectedRevision: Int, json: String): String = respond(context) {
    it.liveSave(expectedRevision, parseOnboardObject(json))
  }

  fun enter(context: Context, expectedRevision: Int): String = respond(context) { it.liveEnter(expectedRevision) }

  fun provider(context: Context, callerUid: Int, method: String, arg: String?): String = respond(context, callerUid) { repo ->
    val p = parseOnboardObject(arg?.takeUnless { it.isBlank() } ?: "{}", envelope = true)
    fun only(vararg keys: String) {
      if (p.keys().asSequence().any { it !in keys }) fail("UNSUPPORTED_PARAMETER")
    }
    fun revision() = p.opt("expectedRevision") as? Int ?: fail("INVALID_ARGUMENT")
    when (method) {
      "onboarding/live-read" -> { only(); repo.liveRead() }
      "onboarding/live-save" -> {
        only("expectedRevision", "state")
        repo.liveSave(revision(), p.optJSONObject("state") ?: fail("INVALID_STATE"))
      }
      "onboarding/live-enter" -> { only("expectedRevision"); repo.liveEnter(revision()) }
      else -> fail("UNKNOWN_METHOD")
    }
  }

  private inline fun respond(context: Context, callerUid: Int? = null, action: (OnboardingRepository) -> JSONObject): String {
    val code = try {
      if (callerUid != null && UserHandle.getUserHandleForUid(callerUid) != UserHandle.getUserHandleForUid(0))
        fail("UNSUPPORTED_USER")
      if (context.getSystemService(UserManager::class.java)?.isSystemUser != true) fail("UNSUPPORTED_USER")
      return action(OnboardingRepository.get(context)).toString()
    } catch (e: OnboardingException) {
      e.code
    } catch (_: Exception) {
      "UNAVAILABLE"
    }
    return JSONObject().put("ok", false).put("code", code).toString()
  }
}

private fun fail(code: String): Nothing = throw OnboardingException(code, code)
private const val MAX_BYTES = 32 * 1024

/** Bound recursion before invoking Android's recursive JSON parser. The envelope adds one object. */
internal fun parseOnboardObject(raw: String, envelope: Boolean = false): JSONObject {
  val limit = if (envelope) MAX_BYTES + 128 else MAX_BYTES
  if (raw.length > limit || raw.toByteArray().size > limit) fail("STATE_TOO_LARGE")
  val depthLimit = if (envelope) 33 else 32
  var depth = 0
  var quoted = false
  var escaped = false
  for (ch in raw) {
    if (escaped) { escaped = false; continue }
    if (ch == '"') { quoted = !quoted; continue }
    if (quoted) { escaped = ch == '\\'; continue }
    when (ch) {
      '{', '[' -> if (++depth > depthLimit) fail("INVALID_STATE")
      '}', ']' -> if (--depth < 0) fail("INVALID_STATE")
      '/', '#', '\'', '\u0000' -> fail("INVALID_STATE")
    }
  }
  if (depth != 0 || quoted) fail("INVALID_STATE")
  try {
    val parser = JSONTokener(raw)
    val value = parser.nextValue()
    if (value is JSONObject && parser.nextClean() == '\u0000') return value
  } catch (_: org.json.JSONException) {
    // Do not echo the submitted state in a provider error.
  }
  fail("INVALID_STATE")
}

private fun active(facts: OnboardingFacts) = OnboardingRules.decide(facts) is OnboardingDecision.Show

internal data class OnboardDraft(val revision: Int, val state: JSONObject) {
  fun json(): JSONObject = JSONObject().put("revision", revision).put("state", state)
  fun response(facts: OnboardingFacts): JSONObject = json().put("ok", true).put("active", active(facts))
}

/**
 * Both entry points run in Home's process. Its repository lock also serializes ordinary onboarding
 * actions. Keep the revision and the entire answer object in one atomic replacement across reloads.
 */
internal class OnboardStore(private val file: File) {
  @Synchronized fun read(): OnboardDraft {
    if (Files.notExists(file.toPath())) return OnboardDraft(0, JSONObject())
    try {
      if (file.length() > MAX_BYTES + 128) fail("STATE_READ_FAILED")
      val data = parseOnboardObject(file.readText(), envelope = true)
      val revision = data.opt("revision") as? Int ?: fail("STATE_READ_FAILED")
      if (revision < 0) fail("STATE_READ_FAILED")
      return OnboardDraft(revision, data.optJSONObject("state") ?: fail("STATE_READ_FAILED"))
    } catch (_: Exception) {
      fail("STATE_READ_FAILED")
    }
  }

  private fun checked(expected: Int, facts: OnboardingFacts): OnboardDraft {
    if (expected < 0) fail("INVALID_ARGUMENT")
    val current = read()
    if (current.revision != expected) fail("REVISION_CONFLICT")
    if (!active(facts)) fail("WRONG_STEP")
    return current
  }

  @Synchronized fun save(expected: Int, state: JSONObject, facts: OnboardingFacts): OnboardDraft {
    val current = checked(expected, facts)
    if (state.toString().toByteArray().size > MAX_BYTES) fail("STATE_TOO_LARGE")
    return persist(next(current, state))
  }

  /** Leaving the live surface does not synthesize any of the Agent's onboarding actions. */
  @Synchronized fun enter(expected: Int, facts: OnboardingFacts, write: (OnboardingStep) -> Unit): OnboardDraft {
    val current = checked(expected, facts)
    write(if (OnboardingRules.canFinish(facts)) OnboardingStep.COMPLETED else OnboardingStep.DISMISSED)
    return current
  }

  @Synchronized fun reset(write: (OnboardingStep) -> Unit) {
    val current = read()
    // Invalidate stale JS saves before making INTRO visible again, even across a process restart.
    persist(next(current, JSONObject()))
    try {
      write(OnboardingStep.INTRO)
    } catch (e: OnboardingException) {
      persist(current)
      throw e
    }
  }

  private fun next(current: OnboardDraft, state: JSONObject): OnboardDraft {
    if (current.revision == Int.MAX_VALUE) fail("STATE_WRITE_FAILED")
    return OnboardDraft(current.revision + 1, state)
  }

  private fun persist(value: OnboardDraft): OnboardDraft {
    val staging = File(file.parentFile, file.name + ".new")
    try {
      FileOutputStream(staging).use {
        it.write(value.json().toString().toByteArray())
        it.fd.sync()
      }
      Files.move(staging.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      return value
    } catch (_: Exception) {
      staging.delete()
      fail("STATE_WRITE_FAILED")
    }
  }
}
