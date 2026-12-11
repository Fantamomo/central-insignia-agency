package com.fantamomo.slack.cia.slack

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.seconds

/**
 * Keeps a Socket Mode connection open, acknowledges every envelope and hands its payload to the [SlackRouter].
 */
class SocketModeClient(private val appToken: String, private val router: SlackRouter) {
    private val log = LoggerFactory.getLogger(SocketModeClient::class.java)
    private val http = HttpClient(CIO) { install(WebSockets) }

    suspend fun run() = withContext(CoroutineName("socket-mode-client")) {
        while (isActive) {
            try {
                connect()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("Socket Mode connection failed", e)
                delay(5.seconds)
            }
        }
    }

    /** Asks Slack for a fresh WebSocket URL (each URL can be used once). */
    private suspend fun openUrl(): String {
        val response = http.post("https://slack.com/api/apps.connections.open") { bearerAuth(appToken) }
        val json = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        check(json["ok"]?.jsonPrimitive?.boolean == true) { "apps.connections.open failed: ${json.string("error")}" }
        return json.string("url")!!
    }

    private suspend fun connect() {
        http.webSocket(openUrl()) {
            for (frame in incoming) {
                if (frame !is Frame.Text) continue
                val message = Json.parseToJsonElement(frame.readText()).jsonObject
                when (message.string("type")) {
                    "hello" -> log.info("Socket Mode connected")
                    "disconnect" -> {
                        log.info("Slack asked to reconnect ({})", message.string("reason"))
                        return@webSocket
                    }
                    else -> launch { handleEnvelope(message) }
                }
            }
        }
    }

    private suspend fun DefaultClientWebSocketSession.handleEnvelope(envelope: JsonObject) {
        val envelopeId = envelope.string("envelope_id") ?: return
        val kind = when (envelope.string("type")) {
            "events_api" -> SlackKind.EVENT
            "interactive" -> SlackKind.INTERACTION
            "slash_commands" -> SlackKind.COMMAND
            else -> null
        }
        val payload = envelope["payload"]?.jsonObject
        val response = if (kind != null && payload != null) router.dispatch(kind, payload) else null

        val ack = buildJsonObject {
            put("envelope_id", envelopeId)
            if (response != null) put("payload", response)
        }
        outgoing.send(Frame.Text(ack.toString()))
    }
}
