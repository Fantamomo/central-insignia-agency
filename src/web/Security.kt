package com.fantamomo.slack.cia.web

import com.fantamomo.slack.cia.data.Config
import com.fantamomo.slack.cia.insignia.AwardService
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.html.*
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.*
import java.util.concurrent.ConcurrentHashMap

/**
 * Headers every response gets. The CSP only allows scripts and styles from this server (no inline code),
 * images over https, and forbids framing, so injected markup can not run anything or be clickjacked.
 */
val SecurityHeaders = createApplicationPlugin("SecurityHeaders") {
    val https = Config.PUBLIC_URL.startsWith("https://")
    onCall { call ->
        val headers = call.response.headers
        headers.append(
            "Content-Security-Policy",
            "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' https: data:; connect-src 'self'; " +
                    "form-action 'self'; frame-ancestors 'none'; base-uri 'none'",
        )
        headers.append("X-Content-Type-Options", "nosniff")
        headers.append("X-Frame-Options", "DENY")
        // same-origin: the admin pages use the Referer to return to the page a form was on
        headers.append("Referrer-Policy", "same-origin")
        headers.append("Permissions-Policy", "camera=(), microphone=(), geolocation=(), payment=(), usb=()")
        headers.append("Cross-Origin-Opener-Policy", "same-origin")
        headers.append("Cross-Origin-Resource-Policy", "same-origin")
        if (https) headers.append("Strict-Transport-Security", "max-age=31536000; includeSubDomains")
        // pages show personal data: never keep them in shared caches or the back/forward cache of a shared computer
        // (static files and insignia pictures set their own)
        val path = call.request.path()
        if (!path.startsWith("/static/") && !path.startsWith("/img/")) headers.append(HttpHeaders.CacheControl, "no-store")
    }
}

private val random = SecureRandom()

fun randomToken(bytes: Int = 32): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(bytes).also(random::nextBytes))

fun constantTimeEquals(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

// the CSRF token of the page being rendered. HTML is built synchronously, so a thread local is enough
internal val currentCsrf = ThreadLocal<String?>()

// a POST form with the CSRF token. Every POST form of the site has to be made with this, if not, well we dont accept it
fun FlowContent.postForm(action: String, classes: String? = null, confirm: String? = null, block: FORM.() -> Unit) {
    form(action = action, method = FormMethod.post, classes = classes) {
        // attributes have to come before the first child
        if (confirm != null) attributes["data-confirm"] = confirm
        currentCsrf.get()?.let { token -> input(type = InputType.hidden, name = CSRF_FIELD) { value = token } }
        block()
    }
}

const val CSRF_FIELD = "_csrf"

/**
 * A POST route for signed-in people. Checks, in this order: the request comes from this site, someone is signed in,
 * the CSRF token matches their session, and they are not sending too many requests. Only then [body] runs.
 */
fun Route.formPost(path: String, body: suspend ApplicationCall.(user: UserSession, form: Parameters) -> Unit) {
    post(path) {
        if (!call.sameOrigin()) return@post call.respond(HttpStatusCode.Forbidden, "Cross-site request refused.")
        val user = call.user ?: return@post call.respondRedirect("/login")
        val form = call.form()
        val token = form[CSRF_FIELD]
        if (token == null || !constantTimeEquals(token, user.csrf)) {
            call.flash("This page was out of date, please try again.", error = true)
            return@post call.respondRedirect("/")
        }
        if (!actionLimiter.allow(user.userId)) {
            return@post call.respond(HttpStatusCode.TooManyRequests, "Wait, hold one, you need to slow down a little")
        }
        call.body(user, form)
    }
}

// like [formPost], for admins only
fun Route.adminPost(path: String, body: suspend ApplicationCall.(admin: UserSession, form: Parameters) -> Unit) =
    formPost(path) { user, form ->
        if (!AwardService.isAdmin(user.userId)) return@formPost respond(HttpStatusCode.Forbidden, "Admins only.")
        body(user, form)
    }

// a GET route for admins. Others are sent to the sign in or get a 403, before anything is loaded
fun Route.adminGet(path: String?, body: suspend ApplicationCall.(admin: UserSession) -> Unit) {
    val handler: suspend RoutingContext.() -> Unit = {
        val user = call.user
        when {
            user == null -> call.respondRedirect("/login?next=" + call.request.uri.encodeURLParameter())
            !AwardService.isAdmin(user.userId) -> call.respond(HttpStatusCode.Forbidden, "Admins only.")
            else -> call.body(user)
        }
    }
    if (path == null) get(handler) else get(path, handler)
}

// browsers say where a request comes from; refuse POSTs from other sites, also from sibling subdomains that
// SameSite cookies would let through
private fun ApplicationCall.sameOrigin(): Boolean {
    @Suppress("UastIncorrectHttpHeaderInspection")
    val fetchSite = request.headers["Sec-Fetch-Site"]
    if (fetchSite != null && fetchSite != "same-origin" && fetchSite != "none") return false
    val origin = request.headers[HttpHeaders.Origin] ?: return true
    if (origin == "null") return false
    val expected = Config.PUBLIC_URL.trimEnd('/').takeIf { it.isNotBlank() }
    if (expected != null) return origin.equals(expected, ignoreCase = true)
    val host = runCatching { Url(origin).hostWithPort }.getOrNull() ?: return false
    return host.equals(request.headers[HttpHeaders.Host], ignoreCase = true)
}

// a small token bucket per key: [burst] requests at once, refilled at [perSecond]
class RateLimiter(private val burst: Double, private val perSecond: Double) {
    private class Bucket(var tokens: Double, var at: Long)

    private val buckets = ConcurrentHashMap<String, Bucket>()

    fun allow(key: String): Boolean {
        val now = System.nanoTime()
        if (buckets.size > 10_000) buckets.entries.removeIf { (now - it.value.at) / 1e9 * perSecond > burst }
        val bucket = buckets.computeIfAbsent(key) { Bucket(burst, now) }
        synchronized(bucket) {
            bucket.tokens = minOf(burst, bucket.tokens + (now - bucket.at) / 1e9 * perSecond)
            bucket.at = now
            if (bucket.tokens < 1) return false
            bucket.tokens -= 1
            return true
        }
    }
}

// form posts: plenty for people clicking, too few for a script
val actionLimiter = RateLimiter(burst = 20.0, perSecond = 1.0)

// name suggestions: one request per keystroke at most
val searchLimiter = RateLimiter(burst = 30.0, perSecond = 5.0)

/** Only paths on this site, so a link can not send people elsewhere after signing in. */
fun safeLocalPath(path: String?): String? =
    path?.takeIf { it.length <= 512 && it.matches(Regex("^/(?![/\\\\])[A-Za-z0-9/_\\-.~%?=&#]*$")) }
