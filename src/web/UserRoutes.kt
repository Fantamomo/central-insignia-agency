package com.fantamomo.slack.cia.web

import com.fantamomo.slack.cia.data.Config
import com.fantamomo.slack.cia.insignia.*
import com.fantamomo.slack.cia.manager.DatabaseManager
import com.fantamomo.slack.cia.slack.SlackProfile
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.CancellationException
import kotlinx.html.*
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("com.fantamomo.slack.cia.web.UserRoutes")

/** Insignia ids are slugs; anything else can not exist, so it is not even looked up. */
val INSIGNIA_ID = Regex("[a-z0-9-]{1,64}")

fun Route.userRoutes() {
    get("/") {
        val user = call.user ?: return@get call.page("Welcome", bare = true) { welcome() }
        val awards = AwardService.of(user.userId)
        val shown = ProfileSync.shown(awards)
        val shownIds = shown.map { it.award.id }.toSet()
        val me = SlackProfile.person(user.userId)
        call.page("my-insignia", topic = "Your Slack profile shows up to ${Config.PROFILE_LIMIT} of your visible insignia.") {
            if (awards.isEmpty()) {
                emptyState(Icon.MEDAL, "You have no insignia yet") {
                    p { +"They are bestowed for awesome projects, earned, or (if you are unlucky) passed on to you." }
                    a(href = "/insignia", classes = "btn") { +"See what exists" }
                }
                return@page
            }
            div("profile-card") {
                a(href = "/people/${user.userId}", classes = "member-pic") {
                    attributes["data-profile"] = user.userId
                    attributes["aria-label"] = "Your profile"
                    avatar(me, me.name, "avatar-xl")
                }
                div("profile-body") {
                    div("profile-name") { +me.name }
                    div("profile-label") {
                        +"${shown.size} of ${awards.size} on your Slack profile"
                    }
                    div("profile-badges") {
                        if (shown.isEmpty()) span("muted small") { +"Nothing shown yet" }
                        shown.forEach { insigniaImage(it.insignia, "badge-img") }
                    }
                }
            }
            divider("Your insignia", awards.size)
            div("msgs") {
                awards.forEach { item -> myAward(item, item.award.id in shownIds) }
            }
        }
    }

    get("/insignia") {
        val query = call.request.queryParameters["q"]?.trim()?.take(64).orEmpty()
        val all = InsigniaService.all(includeArchived = false).filter {
            query.isEmpty() || it.name.contains(query, ignoreCase = true) || it.description.contains(query, ignoreCase = true)
        }
        val counts = DatabaseManager.transaction { AwardRepository.activeCounts() }
        call.page("catalog", topic = "Every insignia the agency hands out.") {
            div("toolbar") {
                span("muted") {
                    +if (query.isEmpty()) "${all.size} insignia" else "${all.size} result${if (all.size == 1) "" else "s"} for “$query”"
                }
                if (query.isNotEmpty()) a(href = "/insignia", classes = "btn btn-sm") { +"Clear search" }
            }
            if (all.isEmpty()) {
                if (query.isEmpty()) emptyState(Icon.GRID, "No insignia exist yet")
                else emptyState(Icon.SEARCH, "No results") { p { +"Nothing matches “$query”. Try another word." } }
            }
            if (all.isNotEmpty()) div("browser") {
                for (insignia in all) a(href = "/insignia/${insignia.id}", classes = "browse-row") {
                    insigniaImage(insignia, "row-img")
                    div("browse-main") {
                        div("browse-name") { +insignia.name }
                        div("browse-meta") {
                            span { +insignia.rules.transfer.label }
                            span("sep") { +"·" }
                            span { +holders(counts[insignia.id] ?: 0) }
                        }
                        div("browse-desc") { +insignia.description }
                    }
                    span("btn btn-sm browse-open") { +"View" }
                }
            }
        }
    }

    get("/insignia/{id}") {
        val viewer = call.requireSignIn() ?: return@get
        val id = call.parameters["id"]?.takeIf { it.matches(INSIGNIA_ID) } ?: return@get call.respond(HttpStatusCode.NotFound)
        val insignia = InsigniaService.find(id) ?: return@get call.respond(HttpStatusCode.NotFound)
        val holders = InsigniaService.holders(insignia.id)
        val people = SlackProfile.people(holders.map { it.owner })
        call.page(insignia.name, topic = insignia.description, glyph = Glyph.Picture(insignia), back = "/insignia" to "Catalog") {
            div("details") {
                div("details-hero") {
                    insigniaImage(insignia, "hero-img")
                    div {
                        h2("details-title") { +insignia.name }
                        p("muted") { +insignia.description }
                        div("tags") {
                            span("tag") { icon(Icon.USERS, 12); +holders(holders.size) }
                            if (insignia.archived) span("tag warn") { +"Archived: no longer issued" }
                        }
                    }
                }
                rulesSummary(insignia.rules)
            }
            divider("Held by", holders.size)
            if (holders.isEmpty()) emptyState(Icon.USERS, "Nobody yet") { p { +"Nobody holds ${insignia.name} right now." } }
            else div("members") {
                for (award in holders) div("member") {
                    a(href = "/people/${award.owner}", classes = "member-pic") {
                        attributes["data-profile"] = award.owner
                        attributes["tabindex"] = "-1"
                        avatar(people[award.owner], people[award.owner]?.name ?: award.owner, "avatar-md")
                    }
                    div("member-main") {
                        a(href = "/people/${award.owner}", classes = "member-name") {
                            attributes["data-profile"] = award.owner
                            +(people[award.owner]?.name ?: award.owner)
                        }
                        div("muted small") {
                            +"since ${award.grantedAt.date()}"
                            if (showCharges(insignia, award, viewer.userId)) +" · ${charges(award.charges)} left"
                        }
                    }
                    a(href = "/awards/${award.id}", classes = "btn btn-sm") { icon(Icon.TREE); +"Trace" }
                }
            }
        }
    }

    get("/awards/{id}") {
        val viewer = call.requireSignIn() ?: return@get
        val id = call.parameters["id"]?.toLongOrNull() ?: return@get call.respond(HttpStatusCode.NotFound)
        val chain = try {
            AwardService.chain(id)
        } catch (_: InsigniaException) {
            return@get call.respond(HttpStatusCode.NotFound)
        }
        val people = SlackProfile.people(chain.awards.flatMap { listOf(it.owner, it.grantedBy) })
        val links = chain.awards.size
        call.page(
            "Chain of ${chain.insignia.name}", topic = "Every hand it went through, like a thread",
            glyph = Glyph.Picture(chain.insignia), back = "/insignia/${chain.insignia.id}" to chain.insignia.name,
        ) {
            message("thread-root", picture = { insigniaImage(chain.insignia, "msg-img") }) {
                div("msg-head") {
                    b { +chain.insignia.name }
                    span("ts") { +chain.root.grantedAt.date() }
                }
                div("msg-text") {
                    +"Chain started by "
                    a(href = "/people/${chain.root.grantedBy}", classes = "mention") {
                        attributes["data-profile"] = chain.root.grantedBy
                        +"@${people[chain.root.grantedBy]?.name ?: chain.root.grantedBy}"
                    }
                    +"."
                }
            }
            divider("${links} link${if (links == 1) "" else "s"}")
            ul("tree") { chainNode(chain, chain.root, people, viewer.userId) }
        }
    }

    formPost("/awards/{id}/{action}") { user, form ->
        val id = parameters["id"]?.toLongOrNull() ?: return@formPost respond(HttpStatusCode.NotFound)
        // back to the card that was clicked, so a long list does not jump to the top
        action("/#award-$id") {
            when (parameters["action"]) {
                "hide" -> AwardService.setHidden(user.userId, id, true).let { "Hidden from your profile." }
                "show" -> AwardService.setHidden(user.userId, id, false).let { "Shown on your profile." }
                "bestow" -> {
                    val recipient = recipientFrom(form, "recipient")
                    val award = AwardService.bestow(user.userId, id, recipient)
                    "Bestowed on ${SlackProfile.person(recipient).name}. Theirs has ${charges(award.charges)}."
                }
                "pass" -> {
                    val recipient = recipientFrom(form, "recipient")
                    AwardService.pass(user.userId, id, recipient)
                    "Passed on to ${SlackProfile.person(recipient).name}. Good riddance."
                }
                else -> fail("Unknown action.")
            }
        }
    }
}

private fun FlowContent.welcome() {
    div("signin") {
        div("signin-brand") { span("ws-tile") { icon(Icon.MEDAL, 22) }; +"Central Insignia Agency" }
        h1 { +"Sign in to Central Insignia Agency" }
        p("signin-lead") {
            +"Insignia are badges on your Slack profile: some are earned, some are bestowed, some are a curse you have to pass on."
        }
        div("signin-card") {
            a(href = "/login", classes = "btn btn-aubergine btn-lg") { +"Sign in with Slack" }
            p("muted small") { +"We use your Slack account, so there is no password to remember." }
        }
        p("signin-alt") { +"Just looking? "; a(href = "/insignia") { +"Browse the catalog" } }
    }
}

private fun DIV.myAward(item: AwardWithInsignia, onProfile: Boolean) {
    val (award, insignia) = item
    val rules = insignia.rules
    message(if (onProfile) "award" else "award dim", id = "award-${award.id}", picture = { insigniaImage(insignia, "msg-img") }) {
        div("msg-head") {
            a(href = "/insignia/${insignia.id}", classes = "msg-name") { +insignia.name }
            when {
                onProfile -> span("status ok") { +"On your profile" }
                award.hidden && rules.hideable -> span("status") { +"Hidden" }
                insignia.slackUserId == null -> span("status") { +"Not in Slack yet" }
                else -> span("status") { +"Not shown: more than ${Config.PROFILE_LIMIT}" }
            }
            span("ts") { +award.grantedAt.date() }
        }
        div("msg-text") { +insignia.description }
        val hasChain = award.parentId != null || rules.transfer != Transfer.NONE
        if (rules.transfer == Transfer.BESTOW || !rules.hideable || hasChain) div("reactions") {
            if (rules.transfer == Transfer.BESTOW) span(if (award.charges > 0) "reaction mine" else "reaction") {
                icon(Icon.GIFT, 12); +"${charges(award.charges)} left"
            }
            if (!rules.hideable) span("reaction warn") { icon(Icon.LOCK, 12); +"Can not be hidden" }
            if (hasChain) a(href = "/awards/${award.id}", classes = "reaction link") { icon(Icon.TREE, 12); +"View chain" }
        }
        div("actions") {
            if (rules.hideable) {
                if (award.hidden) postButton("/awards/${award.id}/show", "Show on profile", "btn btn-sm", icon = Icon.EYE)
                else postButton("/awards/${award.id}/hide", "Hide", "btn btn-sm", icon = Icon.EYE_OFF)
            }
            if (rules.transfer == Transfer.BESTOW && award.charges > 0) {
                give(insignia, "Bestow", Icon.GIFT, "/awards/${award.id}/bestow", "Bestow ${insignia.name} on…",
                    confirm = "Bestow ${insignia.name}? You can only do this once.")
            }
            if (rules.transfer == Transfer.PASS) {
                give(insignia, "Pass on", Icon.SEND, "/awards/${award.id}/pass", "Pass ${insignia.name} on to…", confirm = null)
            }
        }
    }
}

/** A button that opens a message box: pick someone, send. A <details>, so it works without JavaScript too. */
private fun FlowContent.give(insignia: Insignia, label: String, icon: Icon, action: String, placeholder: String, confirm: String?) {
    details("give") {
        summary("btn btn-sm") { icon(icon); +label }
        postForm(action, "composer", confirm) {
            personPicker("recipient", placeholder = placeholder)
            button(classes = "send") { attributes["aria-label"] = "$label ${insignia.name}"; title = label; icon(Icon.SEND) }
        }
    }
}

private fun UL.chainNode(chain: Chain, award: Award, people: Map<String, SlackProfile.Person>, viewer: String) {
    li {
        div(if (award.id == chain.focus) "node focus" else "node") {
            a(href = "/people/${award.owner}", classes = "member-pic") {
                attributes["data-profile"] = award.owner
                attributes["tabindex"] = "-1"
                avatar(people[award.owner], people[award.owner]?.name ?: award.owner, "avatar-md")
            }
            div("node-main") {
                div("msg-head") {
                    a(href = "/people/${award.owner}", classes = "msg-name") {
                        attributes["data-profile"] = award.owner
                        +(people[award.owner]?.name ?: award.owner)
                    }
                    span("ts") { +award.grantedAt.date() }
                    if (award.id == chain.focus) span("status ok") { +"This one" }
                }
                div("msg-text") {
                    when (award.status) {
                        AwardStatus.ACTIVE -> +"Holds it"
                        AwardStatus.PASSED -> +"Passed it on ${award.endedAt?.date().orEmpty()}"
                        AwardStatus.REVOKED -> +"Revoked"
                    }
                    if (showCharges(chain.insignia, award, viewer)) +" · ${charges(award.charges)} left"
                }
            }
        }
        val children = chain.children[award.id].orEmpty()
        if (children.isNotEmpty()) ul { children.forEach { chainNode(chain, it, people, viewer) } }
    }
}

fun holders(count: Int) = if (count == 1) "1 holder" else "$count holders"

fun charges(count: Int) = if (count == 1) "1 charge" else "$count charges"

private fun showCharges(insignia: Insignia, award: Award, viewer: String) =
    insignia.rules.transfer == Transfer.BESTOW &&
            (insignia.rules.chargesPublic || viewer == award.owner || AwardService.isAdmin(viewer))

/**
 * Runs a form action, shows its message (or error) on the next page and redirects to [back].
 * Mentions in the message are turned into names.
 */
suspend fun ApplicationCall.action(back: String, block: suspend () -> String?) {
    try {
        block()?.let { flash(withNames(it)) }
    } catch (e: InsigniaException) {
        flash(withNames(e.message.orEmpty()), error = true)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.error("Action {} failed", request.path(), e)
        // details only for admins: they can fix it, everyone else would only see internals
        val admin = user?.let { AwardService.isAdmin(it.userId) } == true
        flash("Something went wrong" + if (admin) ": ${e.message}" else ", please try again later.", error = true)
    }
    respondRedirect(back)
}

private suspend fun withNames(text: String): String {
    val mention = Regex("<@([UW][A-Z0-9]+)(?:\\|[^>]*)?>")
    val ids = mention.findAll(text).map { it.groupValues[1] }.toSet()
    if (ids.isEmpty()) return text
    val people = SlackProfile.people(ids)
    return mention.replace(text) { people[it.groupValues[1]]?.name ?: it.value }
}
