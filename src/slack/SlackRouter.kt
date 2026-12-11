package com.fantamomo.slack.cia.slack

import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory

enum class SlackKind { EVENT, INTERACTION, COMMAND }

/**
 * One incoming request from Slack, the same whether it arrived over Socket Mode or HTTP.
 *
 * - EVENT:       [type] is the event type (e.g. `app_home_opened`), [payload] is the `event_callback` wrapper.
 * - INTERACTION: [type] is the interaction type (e.g. `block_actions`), [payload] is the interaction payload.
 * - COMMAND:     [type] is the command (e.g. `/insignia`), [payload] holds the command fields (`text`, `user_id`, ...).
 */
class SlackRequest(val kind: SlackKind, val type: String, val payload: JsonObject) {
    /** The inner `event` object (only for [SlackKind.EVENT]). */
    val event: JsonObject get() = payload.getValue("event").jsonObject
}

/** Returns the body for Slack's acknowledgement (e.g. a message for a slash command), or null for an empty ack. */
typealias SlackHandler = suspend (SlackRequest) -> JsonObject?

class SlackRouter(private val scope: CoroutineScope) {
    private val log = LoggerFactory.getLogger(SlackRouter::class.java)
    private val handlers = mutableMapOf<Pair<SlackKind, String>, SlackHandler>()

    /** Events are acknowledged immediately; the handler runs in the background. */
    fun event(type: String, handler: suspend (SlackRequest) -> Unit) {
        handlers[SlackKind.EVENT to type] = { handler(it); null }
    }

    /** Runs before the ack: must finish within Slack's 3 second limit. */
    fun interaction(type: String, handler: SlackHandler) {
        handlers[SlackKind.INTERACTION to type] = handler
    }

    /** Runs before the ack: must finish within Slack's 3 second limit. */
    fun command(command: String, handler: SlackHandler) {
        handlers[SlackKind.COMMAND to command] = handler
    }

    /** Called by the transports. Returns the ack body, if any. */
    suspend fun dispatch(kind: SlackKind, payload: JsonObject): JsonObject? {
        val type = when (kind) {
            SlackKind.EVENT -> payload["event"]?.jsonObject?.string("type")
            SlackKind.INTERACTION -> payload.string("type")
            SlackKind.COMMAND -> payload.string("command")
        } ?: return null

        val handler = handlers[kind to type] ?: run {
            log.debug("No handler for {} '{}'", kind, type)
            return null
        }
        val request = SlackRequest(kind, type, payload)

        if (kind == SlackKind.EVENT) {
            scope.launch { runHandler(handler, request) }
            return null
        }
        return runHandler(handler, request)
    }

    private suspend fun runHandler(handler: SlackHandler, request: SlackRequest): JsonObject? =
        try {
            handler(request)
        } catch (e: Exception) {
            if (e is CancellationException) {
                currentCoroutineContext().ensureActive()
            }
            log.error("Handler for {} '{}' failed", request.kind, request.type, e)
            null
        }
}

fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
