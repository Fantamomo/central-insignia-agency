package com.fantamomo.slack.cia.web

import com.fantamomo.slack.cia.data.Config
import com.fantamomo.slack.cia.insignia.AwardService
import com.fantamomo.slack.cia.insignia.AwardWithInsignia
import com.fantamomo.slack.cia.insignia.ProfileSync
import com.fantamomo.slack.cia.slack.SlackProfile
import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.html.*
import kotlinx.html.stream.createHTML
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.*

/**
 * A member's profile, like the one Slack opens next to the conversation: picture, name, title, status, local time
 * and their insignia. `/people/<id>` is a page of its own; with `?panel=1` only the profile is sent, and app.js shows
 * it in a panel on the right (a sheet on phones). Email addresses and phone numbers are never read, so never shown.
 */
fun Route.profileRoutes() {
    get("/people/{id}") {
        val panel = call.parameters["panel"] == "1"
        val viewer = call.user ?: return@get if (panel) call.respond(HttpStatusCode.Unauthorized) else {
            call.respondRedirect("/login?next=" + "/people/${call.parameters["id"].orEmpty()}".encodeURLParameter())
        }
        val id = call.parameters["id"]?.takeIf { it.matches(AwardService.SLACK_USER_ID) } ?: return@get call.respond(HttpStatusCode.NotFound)
        val details = SlackProfile.details(id) ?: return@get call.respond(HttpStatusCode.NotFound)
        val isAdmin = AwardService.isAdmin(viewer.userId)
        val awards = AwardService.of(id).filter { it.award.active }
        val shown = ProfileSync.shown(awards).map { it.award.id }.toSet()
        // hidden insignia are only for their holder and admins, like on Slack, where they are simply not there
        val visible = if (viewer.userId == id || isAdmin) awards else awards.filter { it.award.id in shown }
        val view = ProfileView(details, visible, shown, isAdmin, viewer.userId == id)
        if (panel) {
            val html = createHTML(prettyPrint = false).div("flexpane-inner") {
                div("flexpane-head") {
                    h2 { +"Profile" }
                    button(type = ButtonType.button, classes = "icon-btn") {
                        attributes["data-close-panel"] = ""
                        attributes["aria-label"] = "Close"
                        title = "Close"
                        icon(Icon.X, 20)
                    }
                }
                div("flexpane-body") { profile(view) }
            }
            call.respondText(html, ContentType.Text.Html.withCharset(Charsets.UTF_8))
        } else {
            call.page(details.name, topic = details.title, glyph = Glyph.Avatar(SlackProfile.Person(id, details.name, details.imageUrl))) {
                div("profile-page") { profile(view) }
            }
        }
    }
}

class ProfileView(
    val details: SlackProfile.Details,
    val awards: List<AwardWithInsignia>,
    val shown: Set<Long>,
    val viewerIsAdmin: Boolean,
    val self: Boolean,
)

fun FlowContent.profile(view: ProfileView) {
    val d = view.details
    div("profile") {
        div("profile-photo") {
            if (d.bigImageUrl != null) img(src = d.bigImageUrl, alt = "Profile picture of ${d.name}") {
                attributes["referrerpolicy"] = "no-referrer"
            }
            else span("photo-initial") {
                attributes["data-hue"] = d.name.hashCode().mod(6).toString()
                attributes["aria-hidden"] = "true"
                +(d.name.firstOrNull()?.uppercase() ?: "?")
            }
        }
        div("profile-who") {
            div("pf-name") {
                h3 { +d.name }
                if (d.pronouns != null) span("pronouns") { +d.pronouns }
            }
            if (d.realName != null && d.realName != d.name) div("profile-sub") { +d.realName }
            if (d.title != null) div("profile-job") { +d.title }
            if (d.deactivated) span("status bad") { +"Deactivated" }
        }
        div("profile-lines") {
            if (d.statusText != null || d.statusEmoji != null) div("profile-line") {
                val emoji = d.statusEmoji?.let { STATUS_EMOJI[it] }
                if (emoji != null) span("line-icon emoji") { attributes["aria-hidden"] = "true"; +emoji }
                else span("line-icon") { icon(Icon.CHAT, 18) }
                span { +(d.statusText ?: d.statusEmoji.orEmpty().trim(':').replace('_', ' ')) }
            }
            localTime(d.timeZone)?.let { time ->
                div("profile-line") {
                    span("line-icon") { icon(Icon.CLOCK, 18) }
                    span {
                        span("local-time") { attributes["data-tz"] = d.timeZone.orEmpty(); +time }
                        +" local time"
                    }
                }
            }
        }
        div("profile-actions") {
            if (Config.SLACK_TEAM_ID.isNotBlank()) {
                a(href = "slack://user?team=${Config.SLACK_TEAM_ID}&id=${d.id}", classes = "btn") { icon(Icon.CHAT); +"Open in Slack" }
            }
            if (view.viewerIsAdmin) a(href = "/admin/people/${d.id}", classes = "btn") { icon(Icon.SETTINGS); +"Manage" }
            button(type = ButtonType.button, classes = "btn btn-square js-only") {
                attributes["data-copy"] = d.id
                attributes["data-copied"] = "Member ID copied"
                attributes["aria-label"] = "Copy member ID"
                title = "Copy member ID"
                icon(Icon.COPY)
            }
        }
        div("profile-section") {
            div("section-title") {
                h4 { +"Insignia" }
                span("count") { +view.awards.size.toString() }
            }
            if (view.awards.isEmpty()) p("muted") { +if (view.self) "You have no insignia yet." else "No insignia yet." }
            else ul("profile-insignia") {
                view.awards.forEach { (award, insignia) ->
                    li {
                        a(href = "/insignia/${insignia.id}") {
                            insigniaImage(insignia, "row-img")
                            span("pi-text") {
                                span("pi-name") {
                                    +insignia.name
                                    if (award.id !in view.shown) span("status") { +if (award.hidden) "Hidden" else "Not shown" }
                                }
                                span("pi-desc") { +insignia.description }
                            }
                        }
                    }
                }
            }
        }
        div("profile-section") {
            div("section-title") { h4 { +"Member ID" } }
            code("member-id") { +d.id }
        }
    }
}

private fun localTime(zone: String?): String? {
    val id = zone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: return null
    return ZonedDateTime.now(id).format(DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH))
}

/** The status emoji people use most; anything else gets a speech bubble. */
private val STATUS_EMOJI = mapOf(
    ":palm_tree:" to "🌴", ":spiral_calendar_pad:" to "🗓️", ":calendar:" to "📆", ":face_with_thermometer:" to "🤒",
    ":house_with_garden:" to "🏡", ":house:" to "🏠", ":bus:" to "🚌", ":car:" to "🚗", ":airplane:" to "✈️",
    ":headphones:" to "🎧", ":coffee:" to "☕", ":zzz:" to "💤", ":sleeping:" to "😴", ":computer:" to "💻",
    ":speech_balloon:" to "💬", ":tada:" to "🎉", ":books:" to "📚", ":hammer_and_wrench:" to "🛠️", ":rocket:" to "🚀",
    ":no_entry:" to "⛔", ":red_circle:" to "🔴", ":large_green_circle:" to "🟢", ":video_camera:" to "📹",
    ":thinking_face:" to "🤔", ":fire:" to "🔥", ":star:" to "⭐", ":sparkles:" to "✨", ":wave:" to "👋",
    ":eyes:" to "👀", ":medal:" to "🏅", ":sports_medal:" to "🏅", ":trophy:" to "🏆", ":school:" to "🏫",
    ":christmas_tree:" to "🎄", ":snowflake:" to "❄️", ":sunny:" to "☀️", ":pizza:" to "🍕", ":hamburger:" to "🍔",
)
