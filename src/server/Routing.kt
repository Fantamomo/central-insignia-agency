package com.fantamomo.slack.cia.server

import com.fantamomo.slack.cia.App
import com.fantamomo.slack.cia.data.Config
import com.fantamomo.slack.radar.slack.SlackKind
import com.fantamomo.slack.radar.slack.string
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.parseQueryString
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/**
 * HTTP transport: point the Slack app's Request URLs at these endpoints.
 *   Events:         POST /slack/events
 *   Interactivity:  POST /slack/interactivity
 *   Slash commands: POST /slack/commands
 */
fun Application.configureRouting() {
    val signingSecret = Config.SIGNING_SECRET.takeIf { it.isNotBlank() } ?: return

    routing {
        route("/slack") {
            post("/events") {
                val body = call.receiveVerified(signingSecret) ?: return@post
                val json = Json.parseToJsonElement(body).jsonObject
                if (json.string("type") == "url_verification") {
                    call.respondText(json.string("challenge").orEmpty())
                    return@post
                }
                call.respondAck(App.router.dispatch(SlackKind.EVENT, json))
            }

            post("/interactivity") {
                val body = call.receiveVerified(signingSecret) ?: return@post
                val payload = parseQueryString(body)["payload"]
                    ?: return@post call.respond(HttpStatusCode.BadRequest)
                call.respondAck(App.router.dispatch(SlackKind.INTERACTION, Json.parseToJsonElement(payload).jsonObject))
            }

            post("/commands") {
                val body = call.receiveVerified(signingSecret) ?: return@post
                val fields = parseQueryString(body).entries()
                    .associate { (key, values) -> key to JsonPrimitive(values.firstOrNull()) }
                call.respondAck(App.router.dispatch(SlackKind.COMMAND, JsonObject(fields)))
            }
        }
    }
}

private suspend fun ApplicationCall.respondAck(response: JsonObject?) {
    if (response == null) respond(HttpStatusCode.OK)
    else respondText(response.toString(), ContentType.Application.Json)
}

/** Reads the raw body and checks Slack's request signature. Responds 401 and returns null if it is invalid. */
private suspend fun ApplicationCall.receiveVerified(signingSecret: String): String? {
    val body = receiveText()
    val timestamp = request.header("X-Slack-Request-Timestamp")?.toLongOrNull()
    val signature = request.header("X-Slack-Signature")

    val valid = timestamp != null && signature != null &&
            abs(System.currentTimeMillis() / 1000 - timestamp) <= 60 * 5 &&
            MessageDigest.isEqual(sign(signingSecret, "v0:$timestamp:$body").toByteArray(), signature.toByteArray())

    if (!valid) {
        respond(HttpStatusCode.Unauthorized)
        return null
    }
    return body
}

private fun sign(secret: String, data: String): String {
    val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }
    return "v0=" + mac.doFinal(data.toByteArray()).joinToString("") { "%02x".format(it) }
}
