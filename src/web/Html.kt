package com.fantamomo.slack.cia.web

import com.fantamomo.slack.cia.insignia.AwardService
import com.fantamomo.slack.cia.insignia.Insignia
import com.fantamomo.slack.cia.insignia.InsigniaRules
import com.fantamomo.slack.cia.insignia.Transfer
import com.fantamomo.slack.cia.slack.SlackProfile
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.html.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.CancellationException
import kotlinx.html.*
import java.security.MessageDigest
import kotlin.time.Instant

/** What the pane header shows in front of the title, like a channel's # or a person's picture. */
sealed interface Glyph {
    data object Channel : Glyph
    data object Private : Glyph
    class Picture(val insignia: Insignia) : Glyph
    class Avatar(val person: SlackProfile.Person) : Glyph
}

/**
 * Every page: the workspace frame (top bar, rail, sidebar) and a pane with a header ([title], [topic]) and the
 * one-time message, then [content]. [bare] pages (signed out welcome) get a centered sign-in layout instead.
 */
suspend fun ApplicationCall.page(
    title: String,
    topic: String? = null,
    glyph: Glyph = Glyph.Channel,
    back: Pair<String, String>? = null,
    bare: Boolean = false,
    content: FlowContent.() -> Unit,
) {
    val user = user
    val isAdmin = user != null && AwardService.isAdmin(user.userId)
    val me = user?.let { SlackProfile.person(it.userId) }
    val mine = user?.let { AwardService.of(it.userId) }.orEmpty()
    val flash = takeFlash()
    val path = request.path()
    val query = if (path == "/insignia") request.queryParameters["q"].orEmpty() else ""
    respondHtml {
        currentCsrf.set(user?.csrf)
        try {
            lang = "en"
            head {
                meta(charset = "utf-8")
                meta(name = "viewport", content = "width=device-width, initial-scale=1")
                meta(name = "color-scheme", content = "light dark")
                meta(name = "theme-color", content = "#3f0e40")
                meta(name = "referrer", content = "same-origin")
                title("$title · Central Insignia Agency")
                link(rel = "icon", href = FAVICON)
                link(rel = "stylesheet", href = Assets.url("app.css"))
                script(src = Assets.url("app.js")) { defer = true }
            }
            if (bare) body("bare") {
                main {
                    id = "main"
                    flash?.let { flashMessage(it) }
                    content()
                }
                footer("bare-foot") { +"Central Insignia Agency · a Hack Club scheme" }
            } else body("app") {
                a(href = "#main", classes = "skip") { +"Skip to content" }
                header("topbar") {
                    div("top-search") {
                        form(action = "/insignia", method = FormMethod.get, classes = "search") {
                            attributes["role"] = "search"
                            icon(Icon.SEARCH)
                            input(type = InputType.search, name = "q") {
                                placeholder = "Search insignia"
                                value = query
                                maxLength = "64"
                                attributes["aria-label"] = "Search insignia"
                                attributes["autocomplete"] = "off"
                            }
                        }
                    }
                    div("top-right") {
                        if (user == null) a(href = "/login?next=${path.encodeURLParameter()}", classes = "btn btn-primary btn-sm") { +"Sign in" }
                        else details("menu") {
                            summary("me") {
                                attributes["aria-label"] = "Account: ${user.name}"
                                avatar(me, user.name, "avatar-md")
                                span("presence") {}
                            }
                            div("menu-pop") {
                                div("menu-head") {
                                    avatar(me, user.name, "avatar-lg")
                                    div {
                                        b { +user.name }
                                        div("menu-status") { span("dot") {}; +"Active" }
                                    }
                                }
                                hr {}
                                a(href = "/people/${user.userId}", classes = "menu-item") {
                                    attributes["data-profile"] = user.userId
                                    +"Profile"
                                }
                                a(href = "/", classes = "menu-item") { +"My insignia" }
                                a(href = "/insignia", classes = "menu-item") { +"Browse the catalog" }
                                if (isAdmin) a(href = "/admin", classes = "menu-item") { +"Admin" }
                                hr {}
                                postForm("/logout") {
                                    button(classes = "menu-item") { +"Sign out of Central Insignia Agency" }
                                }
                            }
                        }
                    }
                }
                div("frame") {
                    nav("rail") {
                        attributes["aria-label"] = "Main"
                        a(href = "/", classes = "ws-tile") {
                            attributes["aria-label"] = "Central Insignia Agency"
                            icon(Icon.MEDAL, 22)
                        }
                        railLink("/", "Home", Icon.HOME, path == "/")
                        railLink("/insignia", "Catalog", Icon.GRID, path.startsWith("/insignia") || path.startsWith("/awards"))
                        if (isAdmin) railLink("/admin", "Admin", Icon.SHIELD, path.startsWith("/admin"))
                    }
                    div("shell") {
                        aside("sidebar") {
                            attributes["aria-label"] = "Sidebar"
                            div("ws-head") {
                                a(href = "/", classes = "ws-name") { span { +"Central Insignia Agency" }; icon(Icon.CHEVRON) }
                            }
                            div("side-scroll") {
                                sideSection("Channels") {
                                    if (user != null) sideLink("/", "my-insignia", Glyph.Channel, path == "/")
                                    sideLink("/insignia", "catalog", Glyph.Channel, path == "/insignia")
                                    if (isAdmin) sideLink("/admin", "admin", Glyph.Private, path.startsWith("/admin"))
                                }
                                if (user != null) sideSection("Your insignia") {
                                    if (mine.isEmpty()) div("side-note") { +"None yet" }
                                    mine.distinctBy { it.insignia.id }.forEach { (_, insignia) ->
                                        sideLink("/insignia/${insignia.id}", insignia.name, Glyph.Picture(insignia), path == "/insignia/${insignia.id}")
                                    }
                                }
                                if (user == null) div("side-signin") {
                                    p { +"Sign in to see your insignia and pass them on." }
                                    a(href = "/login?next=${path.encodeURLParameter()}", classes = "btn btn-primary btn-sm") { +"Sign in with Slack" }
                                }
                            }
                        }
                        div("pane") {
                            div("pane-head") {
                                if (back != null) a(href = back.first, classes = "crumb") {
                                    attributes["aria-label"] = "Back to ${back.second}"
                                    icon(Icon.BACK)
                                }
                                div("pane-title") {
                                    h1 {
                                        glyph(glyph)
                                        span("t") { +title }
                                    }
                                    if (topic != null) div("topic") { +topic }
                                }
                            }
                            main("pane-body") {
                                id = "main"
                                div("content") {
                                    flash?.let { flashMessage(it) }
                                    content()
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            currentCsrf.remove()
        }
    }
}

/** The one-time message, shown like an ephemeral message from the app: only the person sees it. */
private fun FlowContent.flashMessage(flash: Flash) {
    div(if (flash.error) "msg ephemeral error" else "msg ephemeral") {
        attributes["role"] = if (flash.error) "alert" else "status"
        div("msg-avatar bot") { icon(if (flash.error) Icon.ALERT else Icon.MEDAL, 20) }
        div("msg-main") {
            div("msg-head") {
                b { +"C.I.A." }
                span("badge") { +"APP" }
                span("ts") { +"just now" }
            }
            div("msg-text") { slackText(flash.text) }
            div("ephemeral-note") { icon(Icon.EYE, 12); +"Only visible to you" }
        }
    }
}

private fun FlowOrPhrasingContent.glyph(glyph: Glyph) {
    when (glyph) {
        Glyph.Channel -> span("glyph") { icon(Icon.HASH) }
        Glyph.Private -> span("glyph") { icon(Icon.LOCK) }
        is Glyph.Picture -> insigniaImage(glyph.insignia, "glyph-img")
        is Glyph.Avatar -> avatar(glyph.person, glyph.person.name, "glyph-img")
    }
}

/** A person's Slack picture, or their initial on a colored square. */
fun FlowOrPhrasingContent.avatar(person: SlackProfile.Person?, name: String, size: String = "") {
    val url = person?.imageUrl?.takeIf { it.startsWith("https://") }
    if (url != null) img(src = url, alt = "", classes = "avatar $size") { attributes["referrerpolicy"] = "no-referrer" }
    else span("avatar initial $size") {
        attributes["aria-hidden"] = "true"
        attributes["data-hue"] = (name.hashCode().mod(6)).toString()
        +(name.firstOrNull()?.uppercase() ?: "?")
    }
}

/** For pages that show people: those are only for members of the workspace. */
suspend fun ApplicationCall.requireSignIn(): UserSession? {
    val user = user
    if (user == null) respondRedirect("/login?next=" + request.uri.encodeURLParameter())
    return user
}

private fun NAV.railLink(href: String, text: String, icon: Icon, active: Boolean) {
    a(href = href, classes = if (active) "rail-item active" else "rail-item") {
        if (active) attributes["aria-current"] = "page"
        span("rail-icon") { icon(icon, 20) }
        span("rail-label") { +text }
    }
}

private fun FlowContent.sideSection(title: String, block: DIV.() -> Unit) {
    details("side-section") {
        open = true
        summary { icon(Icon.CHEVRON, 14); +title }
        div("side-list") { block() }
    }
}

private fun DIV.sideLink(href: String, text: String, glyph: Glyph, active: Boolean) {
    a(href = href, classes = if (active) "side-item active" else "side-item") {
        if (active) attributes["aria-current"] = "page"
        glyph(glyph)
        span("side-text") { +text }
    }
}

/** Pane sections: a heading like Slack's date dividers, with an optional count. */
fun FlowContent.divider(text: String, count: Int? = null) {
    h2("divider") {
        span("pill") { +text; if (count != null) span("count") { +count.toString() } }
    }
}

/** A message row: picture on the left, name and time on top, then the body. */
fun FlowContent.message(classes: String = "", id: String? = null, picture: DIV.() -> Unit, body: DIV.() -> Unit) {
    div("msg $classes".trim()) {
        if (id != null) this.id = id
        div("msg-avatar") { picture() }
        div("msg-main") { body() }
    }
}

/** An empty state: a big icon, a headline and some text. */
fun FlowContent.emptyState(icon: Icon, title: String, block: DIV.() -> Unit = {}) {
    div("empty") {
        span("empty-icon") { icon(icon, 28) }
        h3 { +title }
        block()
    }
}

/** Shows Slack-formatted text: `<@U123>` becomes @U123, https links become clickable, backticks are dropped. */
fun FlowOrPhrasingContent.slackText(text: String) {
    val cleaned = text.replace(Regex("<@([UW][A-Z0-9]+)(?:\\|[^>]*)?>"), "@$1").replace("`", "")
    val lines = cleaned.split('\n')
    lines.forEachIndexed { i, line ->
        var last = 0
        for (match in Regex("https://[^\\s<>\"]+").findAll(line)) {
            +line.substring(last, match.range.first)
            a(href = match.value) { attributes["rel"] = "noopener noreferrer"; +match.value }
            last = match.range.last + 1
        }
        +line.substring(last)
        if (i < lines.lastIndex) br
    }
}

/** The insignia's picture; app.js swaps a broken one for its first letter. */
fun FlowOrPhrasingContent.insigniaImage(insignia: Insignia, size: String = "") {
    img(src = ImageProxy.url(insignia), alt = insignia.name, classes = "icon $size") {
        attributes["loading"] = "lazy"
        attributes["referrerpolicy"] = "no-referrer"
    }
}

/** A person's picture and name; opens their profile (in the side panel when app.js runs). */
fun FlowOrPhrasingContent.person(person: SlackProfile.Person?, id: String) {
    a(href = "/people/$id", classes = "person") {
        attributes["data-profile"] = id
        avatar(person, person?.name ?: id, "avatar-xs")
        span("person-name") { +(person?.name ?: id) }
    }
}

fun FlowContent.rulesSummary(rules: InsigniaRules) {
    fun DIV.fact(key: String, value: DIV.() -> Unit) = div("fact") { div("k") { +key }; div("v") { value() } }
    div("facts") {
        fact("Transfer") { b { +rules.transfer.label }; div("muted") { +rules.transfer.explanation } }
        if (rules.transfer == Transfer.BESTOW) fact("Charges") { +"Issued with up to ${rules.maxCharges}" }
        fact("Hiding") { +if (rules.hideable) "Holders can hide it" else "Can not be hidden" }
        if (rules.stackable) fact("Stacking") { +"One person can hold it several times" }
    }
}

/**
 * Pick one person by name. Sends the chosen member id as [name] and the typed text as `<name>_text`;
 * see `recipientFrom`.
 */
fun FlowContent.personPicker(name: String, placeholder: String = "Name or @handle", required: Boolean = true) {
    div("picker") {
        attributes["data-picker"] = "single"
        input(type = InputType.hidden, name = name)
        input(type = InputType.text, name = "${name}_text", classes = "picker-text") {
            this.placeholder = placeholder
            this.required = required
            maxLength = "200"
            attributes["autocomplete"] = "off"
            attributes["spellcheck"] = "false"
            attributes["aria-label"] = placeholder
        }
    }
}

/** Pick several people; each choice becomes a chip with a hidden [name] field. See `recipientsFrom`. */
fun FlowContent.peoplePicker(name: String, placeholder: String = "Type a name, pick, repeat") {
    div("picker multi") {
        attributes["data-picker"] = "multi"
        attributes["data-name"] = name
        div("chips") {}
        input(type = InputType.text, name = "${name}_text", classes = "picker-text") {
            this.placeholder = placeholder
            maxLength = "5000"
            attributes["autocomplete"] = "off"
            attributes["spellcheck"] = "false"
            attributes["aria-label"] = placeholder
        }
    }
}

/** A button that posts to [action]. With [confirm], the browser asks first. */
fun FlowContent.postButton(
    action: String,
    label: String,
    style: String = "btn",
    confirm: String? = null,
    tooltip: String? = null,
    icon: Icon? = null,
) {
    postForm(action, "inline", confirm) {
        button(classes = if (style.startsWith("btn")) style else "btn btn-$style") {
            if (tooltip != null) { title = tooltip; attributes["aria-label"] = tooltip }
            if (icon != null) icon(icon)
            +label
        }
    }
}

/** "Oct 12", or "Oct 12, 2025" for other years: the way Slack writes dates. */
fun Instant.date(): String {
    val zone = java.time.ZoneId.of("UTC")
    val date = java.time.LocalDate.ofInstant(java.time.Instant.ofEpochSecond(epochSeconds), zone)
    val pattern = if (date.year == java.time.LocalDate.now(zone).year) "MMM d" else "MMM d, yyyy"
    return date.format(java.time.format.DateTimeFormatter.ofPattern(pattern, java.util.Locale.ENGLISH))
}

/**
 * The submitted form. Never fails: buttons without fields post an empty body, and a missing or unexpected
 * content type must not turn a click into an error page (the CSRF check then refuses it).
 */
suspend fun ApplicationCall.form(): Parameters = try {
    if (request.contentType().match(ContentType.Application.FormUrlEncoded)) receiveParameters() else Parameters.Empty
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    Parameters.Empty
}

/** Icons from a small built-in set (Lucide-style strokes), always decorative: the text next to them says it. */
enum class Icon(val paths: String) {
    MEDAL("<path d=\"M7.2 2h9.6L14 8.5h-4z\"/><circle cx=\"12\" cy=\"15\" r=\"6\"/><path d=\"m12 12 .9 1.9 2.1.3-1.5 1.4.4 2.1-1.9-1-1.9 1 .4-2.1-1.5-1.4 2.1-.3z\"/>"),
    PLUS("<path d=\"M12 5v14M5 12h14\"/>"),
    CHECK("<path d=\"m5 12 5 5 9-10\"/>"),
    ALERT("<circle cx=\"12\" cy=\"12\" r=\"9\"/><path d=\"M12 8v5M12 16.5v.5\"/>"),
    EYE("<path d=\"M2 12s3.6-7 10-7 10 7 10 7-3.6 7-10 7S2 12 2 12z\"/><circle cx=\"12\" cy=\"12\" r=\"3\"/>"),
    EYE_OFF("<path d=\"M3 3l18 18M10.6 5.1A10 10 0 0 1 12 5c6.4 0 10 7 10 7a17 17 0 0 1-3.2 4.2M6.6 6.6A17 17 0 0 0 2 12s3.6 7 10 7a10 10 0 0 0 5.4-1.6\"/><path d=\"M9.9 9.9a3 3 0 0 0 4.2 4.2\"/>"),
    SEND("<path d=\"M22 2 11 13M22 2l-7 20-4-9-9-4z\"/>"),
    GIFT("<rect x=\"3\" y=\"8\" width=\"18\" height=\"4\" rx=\"1\"/><path d=\"M12 8v13M19 12v9H5v-9M7.5 8a2.5 2.5 0 0 1 0-5C10 3 12 8 12 8s2-5 4.5-5a2.5 2.5 0 0 1 0 5\"/>"),
    TREE("<circle cx=\"6\" cy=\"5\" r=\"2\"/><circle cx=\"6\" cy=\"19\" r=\"2\"/><circle cx=\"18\" cy=\"12\" r=\"2\"/><path d=\"M6 7v10M6 12h6a4 4 0 0 0 4-4V7\"/>"),
    SEARCH("<circle cx=\"11\" cy=\"11\" r=\"7\"/><path d=\"m20 20-3.5-3.5\"/>"),
    BACK("<path d=\"M19 12H5M11 18l-6-6 6-6\"/>"),
    LINK("<path d=\"M10 13a5 5 0 0 0 7.5.5l3-3a5 5 0 0 0-7-7l-1.7 1.7\"/><path d=\"M14 11a5 5 0 0 0-7.5-.5l-3 3a5 5 0 0 0 7 7l1.7-1.7\"/>"),
    REFRESH("<path d=\"M21 12a9 9 0 0 1-15.5 6.2L3 16M3 12a9 9 0 0 1 15.5-6.2L21 8\"/><path d=\"M21 3v5h-5M3 21v-5h5\"/>"),
    TRASH("<path d=\"M3 6h18M8 6V4h8v2M19 6l-1 14H6L5 6\"/>"),
    HASH("<path d=\"M5 9h14M5 15h14M10 3 8 21M16 3l-2 18\"/>"),
    LOCK("<rect x=\"5\" y=\"11\" width=\"14\" height=\"10\" rx=\"2\"/><path d=\"M8 11V7a4 4 0 0 1 8 0v4\"/>"),
    HOME("<path d=\"M3 10.5 12 3l9 7.5V20a1 1 0 0 1-1 1h-5v-6h-6v6H4a1 1 0 0 1-1-1z\"/>"),
    GRID("<rect x=\"3\" y=\"3\" width=\"7\" height=\"7\" rx=\"1.5\"/><rect x=\"14\" y=\"3\" width=\"7\" height=\"7\" rx=\"1.5\"/><rect x=\"3\" y=\"14\" width=\"7\" height=\"7\" rx=\"1.5\"/><rect x=\"14\" y=\"14\" width=\"7\" height=\"7\" rx=\"1.5\"/>"),
    SHIELD("<path d=\"M12 3 4 6v6c0 5 3.5 8 8 9 4.5-1 8-4 8-9V6z\"/>"),
    CHEVRON("<path d=\"m6 9 6 6 6-6\"/>"),
    X("<path d=\"M18 6 6 18M6 6l12 12\"/>"),
    CLOCK("<circle cx=\"12\" cy=\"12\" r=\"9\"/><path d=\"M12 7v5l3 2\"/>"),
    CHAT("<path d=\"M21 12a8 8 0 0 1-11.8 7L4 20l1.1-4.6A8 8 0 1 1 21 12z\"/>"),
    COPY("<rect x=\"9\" y=\"9\" width=\"12\" height=\"12\" rx=\"2\"/><path d=\"M5 15H4a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1h10a1 1 0 0 1 1 1v1\"/>"),
    USER("<circle cx=\"12\" cy=\"8\" r=\"4\"/><path d=\"M4 21a8 8 0 0 1 16 0\"/>"),
    USERS("<circle cx=\"9\" cy=\"8\" r=\"3.5\"/><path d=\"M2.5 20a6.5 6.5 0 0 1 13 0M16 4.5a3.5 3.5 0 0 1 0 7M21.5 20a6.5 6.5 0 0 0-4-6\"/>"),
    SETTINGS("<circle cx=\"12\" cy=\"12\" r=\"3\"/><path d=\"M19.4 15a1.7 1.7 0 0 0 .3 1.8l.1.1a2 2 0 1 1-2.8 2.8l-.1-.1a1.7 1.7 0 0 0-1.8-.3 1.7 1.7 0 0 0-1 1.5V21a2 2 0 1 1-4 0v-.1a1.7 1.7 0 0 0-1.1-1.5 1.7 1.7 0 0 0-1.8.3l-.1.1a2 2 0 1 1-2.8-2.8l.1-.1a1.7 1.7 0 0 0 .3-1.8 1.7 1.7 0 0 0-1.5-1H3a2 2 0 1 1 0-4h.1a1.7 1.7 0 0 0 1.5-1.1 1.7 1.7 0 0 0-.3-1.8l-.1-.1a2 2 0 1 1 2.8-2.8l.1.1a1.7 1.7 0 0 0 1.8.3H9a1.7 1.7 0 0 0 1-1.5V3a2 2 0 1 1 4 0v.1a1.7 1.7 0 0 0 1 1.5 1.7 1.7 0 0 0 1.8-.3l.1-.1a2 2 0 1 1 2.8 2.8l-.1.1a1.7 1.7 0 0 0-.3 1.8V9a1.7 1.7 0 0 0 1.5 1H21a2 2 0 1 1 0 4h-.1a1.7 1.7 0 0 0-1.5 1z\"/>"),
}

fun FlowOrPhrasingContent.icon(icon: Icon, size: Int = 16) {
    span("i") {
        attributes["aria-hidden"] = "true"
        unsafe {
            +"<svg viewBox=\"0 0 24 24\" width=\"$size\" height=\"$size\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"2\" stroke-linecap=\"round\" stroke-linejoin=\"round\">${icon.paths}</svg>"
        }
    }
}

private val FAVICON = "data:image/svg+xml," + (
        "<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 24 24' fill='none' stroke='%23e0b44c' stroke-width='2' " +
                "stroke-linecap='round' stroke-linejoin='round'>" + Icon.MEDAL.paths.replace('"', '\'') + "</svg>"
        ).replace("#", "%23").replace("<", "%3C").replace(">", "%3E").replace(" ", "%20")

/**
 * CSS and JavaScript from `resources/static`. Served with a content hash in the link, so browsers may cache them
 * forever and still get a new version after a deploy. Only the files listed here can be fetched.
 */
object Assets {
    private class Asset(val bytes: ByteArray, val type: ContentType, val hash: String)

    private val files: Map<String, Asset> = mapOf(
        "app.css" to ContentType.Text.CSS.withCharset(Charsets.UTF_8),
        "app.js" to ContentType.Text.JavaScript.withCharset(Charsets.UTF_8),
    ).mapValues { (name, type) ->
        val bytes = checkNotNull(Assets::class.java.getResourceAsStream("/static/$name")) { "static/$name is missing" }.use { it.readBytes() }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).take(6).joinToString("") { "%02x".format(it) }
        Asset(bytes, type, hash)
    }

    fun url(name: String) = "/static/$name?v=${files.getValue(name).hash}"

    fun Route.assetRoutes() {
        get("/static/{name}") {
            val asset = files[call.parameters["name"]] ?: return@get call.respond(HttpStatusCode.NotFound)
            call.response.header(HttpHeaders.CacheControl, "public, max-age=31536000, immutable")
            call.respondBytes(asset.bytes, asset.type)
        }
    }
}
