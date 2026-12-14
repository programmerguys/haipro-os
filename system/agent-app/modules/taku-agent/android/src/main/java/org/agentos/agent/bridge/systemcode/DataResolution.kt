// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.bridge.systemcode

import android.content.Context
import org.agentos.agent.bridge.liveshell.data.LiveData
import org.agentos.agent.bridge.liveshell.data.LiveDataBus
import org.json.JSONObject

/** A program may select an existing writer for a live conflict. It never sees or changes the values. */
internal class DataResolution private constructor(owner: () -> LiveDataBus) : AtomicBinding {
  constructor(context: Context) : this({ LiveData.get(context).bus })
  constructor(bus: LiveDataBus) : this({ bus })

  override val name = "livedata.resolve"
  private val source = lazy(owner)

  override fun capture(): InputFrame {
    // A status read can beat the Android timer. Don't attest an expired receipt.
    source.value.expireResolution()
    val (epoch, conflicts) = source.value.captureResolution()
    return InputFrame(epoch, JSONObject().put("conflicts", conflicts))
  }

  private fun choices(conflicts: Set<String>, output: JSONObject): Map<String, String> {
    val raw = output.optJSONObject("choices")
    require(output.length() == 1 && raw != null && raw.length() <= conflicts.size) { INVALID }
    return raw.keys().asSequence().associateWith { topic ->
      val writer = raw.opt(topic)
      require(topic in conflicts && writer is String && (writer == "app" || writer == "broker")) { INVALID }
      writer
    }
  }

  private fun conflicts(frame: InputFrame) = frame.facts.getJSONObject("conflicts").keys().asSequence().toSet()

  override fun validate(frame: InputFrame, output: JSONObject): JSONObject =
    JSONObject().put("choices", JSONObject(choices(conflicts(frame), output)))

  override fun publish(frame: InputFrame, validated: JSONObject?, accept: () -> Boolean): Boolean {
    val names = conflicts(frame)
    val selected = validated?.let { choices(names, it) }
    return source.value.publishResolution(frame.epoch, names, selected, accept)
  }

  override fun prepare(frame: InputFrame, validated: JSONObject): PreparedProjection {
    val names = conflicts(frame)
    return checkNotNull(source.value.prepareResolution(frame.epoch, names, choices(names, validated))) { "INPUT_CHANGED" }
  }

  override fun prepareReset(): PreparedProjection = source.value.prepareResolutionReset()

  override fun effective(frame: InputFrame): JSONObject? {
    val actual = source.value.effectiveResolution(frame.epoch, conflicts(frame)) ?: return null
    return JSONObject().put("choices", JSONObject(actual))
  }

  override fun agrees(expected: JSONObject, actual: JSONObject): Boolean {
    val wanted = expected.getJSONObject("choices")
    val resolved = actual.getJSONObject("choices")
    return wanted.keys().asSequence().all { resolved.opt(it) == wanted.get(it) }
  }

  override fun listen(changed: () -> Unit) = source.value.listenResolutionInputs(changed)

  override fun reset() {
    if (source.isInitialized()) source.value.resetResolution()
  }

  private companion object {
    const val INVALID = "LIVEDATA_RESOLUTION_INVALID"
  }
}
