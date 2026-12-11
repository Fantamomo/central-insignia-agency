package com.fantamomo.slack.cia.web

import com.fantamomo.slack.cia.data.Config
import com.fantamomo.slack.cia.insignia.AwardService
import com.fantamomo.slack.cia.slack.SlackProfile
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sessions.*
import org.slf4j.LoggerFactory
import java.net.InetAddress
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

private val log = LoggerFactory.getLogger("com.fantamomo.slack.cia.web.DevLogin")

fun Route.devRoutes() {
    if (!Config.DEV_LOGIN) return
    val publicHost = Config.PUBLIC_URL.takeIf { it.isNotBlank() }?.let { runCatching { Url(it).host }.getOrNull() }
    if (publicHost != null && publicHost !in LOCAL_HOSTS) {
        log.error("dev.login is ignored: public.url is {}, it only works on a local server", Config.PUBLIC_URL)
        return
    }
    log.warn("dev.login is ON: anyone on this computer can sign in as anyone at /dev/login?as=<member id>")

    get("/dev/login") {
        val local = call.isLocal()
        if (!local) return@get call.respond(HttpStatusCode.NotFound)
        val id = call.parameters["as"]?.trim()?.takeIf { it.matches(AwardService.SLACK_USER_ID) }
            ?: Config.ADMIN_USERS.firstOrNull()
            ?: return@get call.respondText("Give a member id: /dev/login?as=U123…", status = HttpStatusCode.BadRequest)
        val name = SlackProfile.person(id).name
        call.sessions.set(UserSession(id, name, csrf = randomToken(), expires = (Clock.System.now() + 1.days).epochSeconds))
        call.respondRedirect(safeLocalPath(call.parameters["next"]) ?: "/")
    }

    // shows the one-time message on the next page, to look at it without doing anything real
    get("/dev/flash") {
        val local = call.isLocal()
        if (!local) return@get call.respond(HttpStatusCode.NotFound)
        call.flash(call.parameters["text"]?.take(500) ?: "Bestowed on someone. Theirs has 2 charges.", error = call.parameters["error"] == "1")
        call.respondRedirect(safeLocalPath(call.parameters["next"]) ?: "/")
    }
}

private val LOCAL_HOSTS = setOf("localhost", "127.0.0.1", "::1", "[::1]")

// the connection itself has to come from this computer (not a forwarded header), and be addressed to localhost
private fun ApplicationCall.isLocal(): Boolean {
    val address = request.local.remoteAddress.substringBefore('%')
    val loopback = runCatching { InetAddress.ofLiteral(address).isLoopbackAddress }.getOrDefault(false)
    val ok = loopback && request.local.serverHost in LOCAL_HOSTS && request.headers["X-Forwarded-For"] == null
    if (!ok) log.warn("Refused {} from {} to host {}", request.local.uri, request.local.remoteAddress, request.local.serverHost)
    return ok
}
