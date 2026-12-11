package com.fantamomo.slack.cia.server

import com.fantamomo.slack.cia.App
import com.fantamomo.slack.cia.data.Config
import com.fantamomo.slack.cia.slack.OAuth
import com.fantamomo.slack.cia.slack.SlackKind
import com.fantamomo.slack.cia.slack.string
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.parseQueryString
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

private val logger = LoggerFactory.getLogger("Routing")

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

/** OAuth redirect URL: GET /slack/oauth/callback. Also needed in Socket Mode. */
fun Application.configureOAuth() {
    routing {
        get("/slack/oauth/callback") {
            try {
                call.respondText(OAuth.callback(call.parameters["code"], call.parameters["state"]))
            } catch (e: IllegalStateException) {
                if (e is CancellationException) {
                    currentCoroutineContext().ensureActive()
                }
                call.application.log.error("OAuth failed", e)
                call.respondText("Failed: ${e.message}", status = HttpStatusCode.BadRequest)
            }
        }
    }
}

private suspend fun ApplicationCall.respondAck(response: JsonObject?) {
    if (response == null) respond(HttpStatusCode.OK)
    else respondText(response.toString(), ContentType.Application.Json)
}

// reads the raw body and checks Slack's request signature. responds 401 and returns null if it is invalid
private suspend fun ApplicationCall.receiveVerified(signingSecret: String): String? {
    val body = receive<ByteArray>()
    val timestamp = request.header("X-Slack-Request-Timestamp")?.trim()?.toLongOrNull()
    val signature = request.header("X-Slack-Signature")?.trim()

    val fresh = timestamp != null && abs(System.currentTimeMillis() / 1000 - timestamp) <= 60 * 5
    val valid = fresh && signature != null &&
            MessageDigest.isEqual(
                sign(signingSecret, "v0:$timestamp:".toByteArray(Charsets.UTF_8) + body).toByteArray(Charsets.US_ASCII),
                signature.lowercase().toByteArray(Charsets.US_ASCII),
            )

    if (!valid) {
        logger.warn(
            "Rejected Slack request to {}: {}",
            request.path(),
            when {
                timestamp == null -> "missing X-Slack-Request-Timestamp"
                signature == null -> "missing X-Slack-Signature"
                !fresh -> "timestamp $timestamp is more than 5 minutes off"
                else -> "signature does not match (wrong signing secret?)"
            },
        )
        respond(HttpStatusCode.Unauthorized)
        return null
    }
    return body.toString(Charsets.UTF_8)
}

private fun sign(secret: String, data: ByteArray): String {
    val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.trim().toByteArray(Charsets.UTF_8), "HmacSHA256")) }
    return "v0=" + mac.doFinal(data).joinToString("") { "%02x".format(it) }
}
