package org.agentos.agent.live.skydive

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.agentos.agent.live.auth.obj
import org.agentos.agent.live.auth.str
import org.agentos.agent.live.log.Answer
import org.agentos.agent.live.log.SessionLog
import org.agentos.agent.live.log.ToolCall
import org.agentos.agent.live.log.Trigger
import org.agentos.agent.live.log.Trouble

/**
 * Skydive for the log. The model watches a stream and acts whenever it likes, so each delivery of commands counts as one
 * turn. The service tells neither what it heard nor what it used, and whether words or the last result made the model act
 * cannot be seen from here. Only typed text is known.
 */
internal class SkydiveTurns(
    private val log: SessionLog,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class Typed(
        val text: String,
        val at: Long,
    )

    private val typed = mutableListOf<Typed>()

    @Synchronized
    fun typed(text: String) {
        if (text.isNotBlank()) typed += Typed(text, now())
    }

    /** An event from the agent. */
    fun sent(event: JsonObject) {
        if (event.str("type") == "input.text.append") typed(event.str("text").orEmpty())
    }

    /** An event from the service, before the agent gets it. */
    @Synchronized
    fun received(event: JsonObject) {
        when (event.str("type")) {
            "computer.commands" -> {
                val updates = (event["updates"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.filter { it.str("op") == "ready" }
                if (updates.isNotEmpty()) turn(updates)
            }

            "error" -> {
                val error = event.obj("error") ?: event
                log.trouble(Trouble.SERVICE, listOfNotNull(error.str("code"), error.str("message")).joinToString(" "))
                log.service(event)
            }

            !in ORDINARY -> log.service(event)
        }
    }

    private fun turn(updates: List<JsonObject>) {
        val (reports, words) = typed.partition { it.text.startsWith(SkydiveSession.BACKGROUND_AGENT) }
        val trigger = if (words.isNotEmpty()) Trigger.TEXT else Trigger.BACKGROUND_AGENT.takeIf { reports.isNotEmpty() }
        log
            .turn(
                trigger = trigger,
                since = typed.firstOrNull()?.at,
                userText = words.joined(),
                phoneText = reports.joined(),
            ).answered(
                Answer(
                    status = SessionLog.COMPLETED,
                    calls = updates.map { call(it.obj("command") ?: JsonObject(emptyMap())) },
                    commands = updates.mapNotNull { it.str("command_id") },
                ),
            )
        typed.clear()
    }

    private fun List<Typed>.joined() = if (isEmpty()) null else joinToString("\n") { it.text }

    /** The phone's own requests travel as text, see [SkydiveCommands]. They are named after what they ask for. */
    private fun call(command: JsonObject): ToolCall {
        val own = command.str("text")?.takeIf { it.startsWith(OWN) }?.removePrefix(OWN)?.substringBefore(' ')
        return ToolCall(own ?: command.str("type").orEmpty().removePrefix("computer."), JsonObject(command - "type").toString())
    }

    private companion object {
        const val OWN = "@taku "

        /** They come all the time. What is not here can end or hold up a session, or is new. */
        val ORDINARY = setOf("computer.label.updated", "input.accepted", "annotations.clear", "computer.inspect.started", "session.created")
    }
}
