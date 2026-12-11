package com.fantamomo.slack.cia.web

import com.fantamomo.slack.cia.data.Config
import com.fantamomo.slack.cia.slack.slackApi
import com.fantamomo.slack.cia.slack.string
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sessions.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.security.SecureRandom
import java.util.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

/**
 * The login. [csrf] is a random token per sign in that every form has to send back.
 * [expires] (epoch seconds) is checked on the server too, so a copied cookie does not work forever.
 */
@Serializable
data class UserSession(val userId: String, val name: String, val csrf: String = "", val expires: Long = 0)

@Serializable
data class Flash(val text: String, val error: Boolean = false)

/** Between /login and the callback: ties the answer from Slack to the browser that asked for it. */
@Serializable
data class LoginState(val state: String, val nonce: String, val next: String, val expires: Long)

private val log = LoggerFactory.getLogger("com.fantamomo.slack.cia.web.Auth")
private val SESSION_LENGTH = 30.days

/** Login cookie and one-time messages, both signed so they can not be forged. */
fun Application.configureSessions() {
    val key = Config.SESSION_SECRET.takeIf { it.length >= 32 }?.toByteArray() ?: run {
        log.warn("session.secret is missing or shorter than 32 characters: using a random one, everyone is signed out on restart")
        ByteArray(32).also(SecureRandom()::nextBytes)
    }
    val secure = Config.PUBLIC_URL.startsWith("https://")
    // __Host-: the browser only accepts it over https from this exact host, so a subdomain can not set or overwrite it
    val prefix = if (secure) "__Host-" else ""
    install(Sessions) {
        cookie<UserSession>("${prefix}cia_session") {
            cookie.path = "/"
            cookie.httpOnly = true
            cookie.secure = secure
            cookie.maxAgeInSeconds = SESSION_LENGTH.inWholeSeconds
            // Lax: not sent with forms posted from other sites. Every form also carries a CSRF token.
            cookie.extensions["SameSite"] = "lax"
            transform(SessionTransportTransformerMessageAuthentication(key))
        }
        cookie<Flash>("${prefix}cia_flash") {
            cookie.path = "/"
            cookie.maxAgeInSeconds = 300
            cookie.httpOnly = true
            cookie.secure = secure
            cookie.extensions["SameSite"] = "lax"
            transform(SessionTransportTransformerMessageAuthentication(key))
        }
        cookie<LoginState>("${prefix}cia_login") {
            cookie.path = "/"
            cookie.httpOnly = true
            cookie.secure = secure
            cookie.maxAgeInSeconds = 10.minutes.inWholeSeconds
            // Lax is sent on the top-level redirect back from Slack
            cookie.extensions["SameSite"] = "lax"
            transform(SessionTransportTransformerMessageAuthentication(key))
        }
    }
}

/** Sign in with Slack (OpenID Connect). Redirect URL in the Slack app: `<public.url>/auth/callback`. */
fun Route.authRoutes() {
    val redirectUri = Config.PUBLIC_URL.trimEnd('/') + "/auth/callback"

    get("/login") {
        if (Config.SLACK_CLIENT_ID.isBlank() || Config.SLACK_CLIENT_SECRET.isBlank() || Config.PUBLIC_URL.isBlank()) {
            return@get call.respondText(
                "Sign in is not configured: slack.client.id, slack.client.secret and public.url are needed.",
                status = HttpStatusCode.ServiceUnavailable,
            )
        }
        val login = LoginState(
            state = randomToken(),
            nonce = randomToken(),
            next = safeLocalPath(call.parameters["next"]) ?: "/",
            expires = (Clock.System.now() + 10.minutes).epochSeconds,
        )
        call.sessions.set(login)
        val url = URLBuilder("https://slack.com/openid/connect/authorize").apply {
            parameters.append("response_type", "code")
            parameters.append("scope", "openid profile")
            parameters.append("client_id", Config.SLACK_CLIENT_ID)
            parameters.append("redirect_uri", redirectUri)
            parameters.append("state", login.state)
            parameters.append("nonce", login.nonce)
            if (Config.SLACK_TEAM_ID.isNotBlank()) parameters.append("team", Config.SLACK_TEAM_ID)
        }.buildString()
        call.respondRedirect(url)
    }

    get("/auth/callback") {
        val login = call.sessions.get<LoginState>()
        call.sessions.clear<LoginState>()
        val state = call.parameters["state"]
        val code = call.parameters["code"]
        if (call.parameters["error"] != null) {
            call.flash("Sign in was cancelled.", error = true)
            return@get call.respondRedirect("/")
        }
        if (login == null || state == null || code == null || login.expires < Clock.System.now().epochSeconds ||
            !constantTimeEquals(state, login.state)
        ) {
            call.flash("This sign in expired, please try again.", error = true)
            return@get call.respondRedirect("/")
        }
        val claims = try {
            val response = slackApi(
                "openid.connect.token", null,
                "client_id" to Config.SLACK_CLIENT_ID,
                "client_secret" to Config.SLACK_CLIENT_SECRET,
                "code" to code,
                "redirect_uri" to redirectUri,
            )
            // The token comes straight from Slack over TLS, so its signature does not have to be checked
            // (OIDC Core 3.1.3.7), but who it is for and which sign in it belongs to are
            decodeJwtPayload(response.string("id_token") ?: error("Slack sent no id_token")).also { verifyClaims(it, login.nonce) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("Sign in failed: {}", e.message)
            call.flash("Sign in failed, please try again.", error = true)
            return@get call.respondRedirect("/")
        }
        val userId = claims.string("https://slack.com/user_id")!!
        val name = claims.string("name")?.take(80) ?: userId
        call.sessions.set(UserSession(userId, name, csrf = randomToken(), expires = (Clock.System.now() + SESSION_LENGTH).epochSeconds))
        call.respondRedirect(login.next)
    }

    formPost("/logout") { _, _ ->
        sessions.clear<UserSession>()
        respondRedirect("/")
    }
}

private fun verifyClaims(claims: JsonObject, nonce: String) {
    check(claims.string("iss") == "https://slack.com") { "wrong issuer ${claims.string("iss")}" }
    check(claims.string("aud") == Config.SLACK_CLIENT_ID) { "id_token is for another app" }
    check(claims.string("nonce")?.let { constantTimeEquals(it, nonce) } == true) { "nonce does not match" }
    val exp = claims["exp"]?.jsonPrimitive?.longOrNull
    check(exp != null && exp > Clock.System.now().epochSeconds) { "id_token expired" }
    // only members of our workspace, people from other workspaces have nothing to do here
    if (Config.SLACK_TEAM_ID.isNotBlank()) {
        check(claims.string("https://slack.com/team_id") == Config.SLACK_TEAM_ID) {
            "user of another workspace ${claims.string("https://slack.com/team_id")}"
        }
    }
    check(claims.string("https://slack.com/user_id")?.matches(Regex("[UW][A-Z0-9]{2,20}")) == true) { "no valid user id" }
}

private fun decodeJwtPayload(jwt: String) =
    Json.parseToJsonElement(String(Base64.getUrlDecoder().decode(jwt.split('.')[1]))).jsonObject

val ApplicationCall.user: UserSession?
    get() = sessions.get<UserSession>()?.takeIf { it.csrf.isNotEmpty() && it.expires > Clock.System.now().epochSeconds }

fun ApplicationCall.flash(text: String, error: Boolean = false) =
    sessions.set(Flash(if (text.length > 1500) text.take(1500) + "\n…" else text, error))

fun ApplicationCall.takeFlash(): Flash? = sessions.get<Flash>()?.also { sessions.clear<Flash>() }
