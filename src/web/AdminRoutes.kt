package com.fantamomo.slack.cia.web

import com.fantamomo.slack.cia.App
import com.fantamomo.slack.cia.insignia.*
import com.fantamomo.slack.cia.manager.DatabaseManager
import com.fantamomo.slack.cia.slack.SlackProfile
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.launch
import kotlinx.html.*
import java.util.concurrent.atomic.AtomicBoolean

private val syncRunning = AtomicBoolean(false)

fun Route.adminRoutes() {
    route("/admin") {
        // every route checks for an admin itself (adminGet/adminPost), before it loads anything
        adminGet(null) { adminHome() }

        adminGet("/insignia/{id}") {
            val id = parameters["id"]?.takeIf { it.matches(INSIGNIA_ID) } ?: return@adminGet respond(HttpStatusCode.NotFound)
            adminInsignia(id)
        }

        adminGet("/people/{id}") {
            val id = parameters["id"]?.takeIf { it.matches(AwardService.SLACK_USER_ID) } ?: return@adminGet respond(HttpStatusCode.NotFound)
            adminPerson(id)
        }

        adminGet("/people") {
            val id = try {
                recipientFrom(parameters, "q")
            } catch (e: InsigniaException) {
                flash(e.message.orEmpty(), error = true)
                return@adminGet respondRedirect("/admin")
            }
            respondRedirect("/admin/people/$id")
        }

        adminPost("/issue") { admin, form ->
            action(back("/admin")) {
                val insignia = InsigniaService.find(form["insignia"].orEmpty()) ?: fail("Choose an insignia.")
                val recipients = recipientsFrom(form, "recipients")
                // empty charges field: the most the insignia allows
                val charges = form["charges"]?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { it.toIntOrNull() ?: fail("Charges has to be a number.") }
                    ?: insignia.rules.maxCharges
                val results = AwardService.issueMany(admin.userId, insignia.id, recipients, charges)
                "${insignia.name}:\n" + results.joinToString("\n")
            }
        }

        adminPost("/insignia") { admin, form ->
            action("/admin") {
                InsigniaService.create(admin.userId, form["name"].orEmpty(), form["description"].orEmpty(), form["image"].orEmpty(), form.rules())
            }
        }

        adminPost("/insignia/{id}") { admin, form ->
            val id = parameters["id"]?.takeIf { it.matches(INSIGNIA_ID) } ?: return@adminPost respond(HttpStatusCode.NotFound)
            action("/admin/insignia/$id") {
                InsigniaService.edit(
                    admin.userId, id, form["name"].orEmpty(), form["description"].orEmpty(), form["image"].orEmpty(),
                    form.rules(), archived = form["archived"] == "on",
                )
            }
        }

        adminPost("/insignia/{id}/link") { admin, _ ->
            val id = parameters["id"]?.takeIf { it.matches(INSIGNIA_ID) } ?: return@adminPost respond(HttpStatusCode.NotFound)
            action("/admin/insignia/$id") {
                "Sign in to Slack as the insignia's account (best in a private window) and open this link there. " +
                        "It works for an hour or until the app restarts.\n" + InsigniaService.signInLink(id, admin.userId)
            }
        }

        adminPost("/insignia/{id}/unlink") { admin, _ ->
            val id = parameters["id"]?.takeIf { it.matches(INSIGNIA_ID) } ?: return@adminPost respond(HttpStatusCode.NotFound)
            action("/admin/insignia/$id") { InsigniaService.unlink(admin.userId, id) }
        }

        adminPost("/insignia/{id}/delete") { admin, _ ->
            val id = parameters["id"]?.takeIf { it.matches(INSIGNIA_ID) } ?: return@adminPost respond(HttpStatusCode.NotFound)
            action("/admin") { InsigniaService.delete(admin.userId, id) }
        }

        adminPost("/awards/{id}/revoke") { admin, _ ->
            val id = parameters["id"]?.toLongOrNull() ?: return@adminPost respond(HttpStatusCode.NotFound)
            action(back("/admin")) {
                AwardService.revoke(admin.userId, id)
                "Revoked."
            }
        }

        adminPost("/awards/{id}/restore") { admin, _ ->
            val id = parameters["id"]?.toLongOrNull() ?: return@adminPost respond(HttpStatusCode.NotFound)
            action(back("/admin")) {
                AwardService.restore(admin.userId, id)
                "Restored."
            }
        }

        adminPost("/awards/{id}/charges") { admin, form ->
            val id = parameters["id"]?.toLongOrNull() ?: return@adminPost respond(HttpStatusCode.NotFound)
            action(back("/admin")) {
                val charges = form["charges"]?.trim()?.toIntOrNull() ?: fail("Enter a number of charges.")
                AwardService.setCharges(admin.userId, id, charges)
                "Charges set to $charges."
            }
        }

        adminPost("/people/{id}/sync") { _, _ ->
            val id = parameters["id"]?.takeIf { it.matches(AwardService.SLACK_USER_ID) } ?: return@adminPost respond(HttpStatusCode.NotFound)
            action("/admin/people/$id") {
                ProfileSync.sync(id)
                "Profile field rewritten."
            }
        }

        adminPost("/sync") { _, _ ->
            action("/admin") {
                if (!syncRunning.compareAndSet(false, true)) fail("A rewrite is already running.")
                App.scope.launch {
                    try {
                        ProfileSync.syncAll()
                    } finally {
                        syncRunning.set(false)
                    }
                }
                "Rewriting every profile field in the background, see the log for errors."
            }
        }
    }
}

private suspend fun ApplicationCall.adminHome() {
    val all = InsigniaService.all()
    val (counts, recent) = DatabaseManager.transaction { AwardRepository.activeCounts() to AwardRepository.recent(30) }
    val holderCount = DatabaseManager.transaction { AwardRepository.owners().size }
    val names = all.associateBy { it.id }
    val people = SlackProfile.people(recent.flatMap { listOf(it.owner, it.grantedBy) })
    page("admin", topic = "Issue insignia, link their Slack accounts and keep an eye on what happens.", glyph = Glyph.Private) {
        div("stats") {
            stat(all.count { !it.archived }, "insignia in use", Icon.MEDAL)
            stat(counts.values.sum(), "awards held", Icon.GIFT)
            stat(holderCount, "people with insignia", Icon.USERS)
            stat(all.count { it.slackUserId == null && !it.archived }, "without Slack account", Icon.LINK)
        }

        div("cols") {
            div("panel") {
                panelHead("Issue an insignia", "Pick several people at once, e.g. all winners of an event.")
                issueForm(all, preselected = null, recipient = null)
            }
            div("panel") {
                panelHead("Find a person", "See everything someone holds, and fix it.")
                form(action = "/admin/people", method = FormMethod.get, classes = "inline find") {
                    personPicker("q", placeholder = "Name, @handle or member ID")
                    button(classes = "btn") { icon(Icon.SEARCH); +"Open" }
                }
            }
        }

        div("section-head") {
            h2 { +"Insignia" }
            details("new-insignia") {
                summary("btn btn-primary") { icon(Icon.PLUS); +"New insignia" }
                div("modal") {
                    div("modal-card") {
                        div("modal-head") {
                            h3 { +"New insignia" }
                            a(href = "/admin", classes = "modal-x") { attributes["aria-label"] = "Close"; +"×" }
                        }
                        postForm("/admin/insignia") {
                            div("modal-body") { insigniaFields(null) }
                            div("modal-foot") { button(classes = "btn btn-primary") { +"Create" } }
                        }
                    }
                }
            }
        }
        div("table") {
            table {
                thead { tr { th { span("sr") { +"Image" } }; th { +"Name" }; th { +"Transfer" }; th { +"Holders" }; th { +"Slack account" }; th { span("sr") { +"Edit" } } } }
                tbody {
                    for (insignia in all) tr {
                        td { insigniaImage(insignia, "small") }
                        td {
                            a(href = "/admin/insignia/${insignia.id}") { +insignia.name }
                            div("muted small") { +insignia.id; if (insignia.archived) +" · archived" }
                        }
                        td("muted nowrap") { +insignia.rules.transfer.label }
                        td("muted") { +"${counts[insignia.id] ?: 0}" }
                        td { if (insignia.slackUserId != null) span("status ok") { +"Linked" } else span("status bad") { +"Missing" } }
                        td("right") { a(href = "/admin/insignia/${insignia.id}", classes = "btn btn-sm") { icon(Icon.SETTINGS); +"Edit" } }
                    }
                }
            }
        }
        h2 { +"Recent activity" }
        if (recent.isEmpty()) emptyState(Icon.TREE, "Nothing yet")
        else div("table") {
            table {
                for (award in recent) tr {
                    td { names[award.insigniaId]?.let { insigniaImage(it, "small") }; +" "; b { +(names[award.insigniaId]?.name ?: award.insigniaId) } }
                    td { person(people[award.owner], award.owner) }
                    td("muted small") { +"from "; person(people[award.grantedBy], award.grantedBy); +" · ${award.grantedAt.date()}" }
                    td { statusTag(award) }
                    td { a(href = "/awards/${award.id}", classes = "btn btn-sm") { icon(Icon.TREE); +"Trace" } }
                    td { awardButtons(award) }
                }
            }
        }

        h2 { +"Maintenance" }
        div("panel row") {
            div {
                b { +"Rewrite every profile field" }
                p("muted small") { +"Rewrites the profile field of everyone from the database, e.g. after someone edited it by hand." }
            }
            postButton("/admin/sync", "Rewrite all", confirm = "Rewrite the profile field of every holder?", icon = Icon.REFRESH)
        }
    }
}

private suspend fun ApplicationCall.adminInsignia(id: String) {
    val insignia = InsigniaService.find(id) ?: return respond(HttpStatusCode.NotFound)
    val holders = InsigniaService.holders(insignia.id)
    val people = SlackProfile.people(holders.map { it.owner } + listOfNotNull(insignia.slackUserId))
    val everAwarded = DatabaseManager.transaction { AwardRepository.everAwarded(id) }
    page(insignia.name, topic = insignia.id, glyph = Glyph.Picture(insignia), back = "/admin" to "Admin") {
        div("toolbar") {
            span("muted") { +"Editing ${insignia.name}" }
            a(href = "/insignia/${insignia.id}", classes = "btn btn-sm") { +"Public page" }
        }
        h2 { +"Details" }
        div("panel") {
            postForm("/admin/insignia/${insignia.id}") {
                insigniaFields(insignia)
                div("form-actions") { button(classes = "btn btn-primary") { +"Save changes" } }
            }
        }

        h2 { +"Slack account" }
        div("panel") {
            if (insignia.slackUserId != null) {
                p { +"Linked to "; person(people[insignia.slackUserId], insignia.slackUserId) }
            } else {
                p("muted") { +"Not linked yet, so it can not show up in profiles." }
            }
            p("muted small") {
                +"A sign-in link connects the Slack account it is opened with. Open it while signed in to Slack as the account that should be this insignia."
            }
            div("blocks") {
                postButton("/admin/insignia/${insignia.id}/link", "Make sign-in link", icon = Icon.LINK)
                if (insignia.slackUserId != null) postButton(
                    "/admin/insignia/${insignia.id}/unlink", "Unlink", "danger",
                    confirm = "Unlink the Slack account? It disappears from every holder's profile.",
                )
            }
        }

        if (!insignia.archived) {
            h2 { +"Issue ${insignia.name}" }
            div("panel") { issueForm(listOf(insignia), preselected = insignia, recipient = null) }
        }

        h2 { +"Holders (${holders.size})" }
        if (holders.isEmpty()) emptyState(Icon.USERS, "Nobody holds it")
        else div("table") {
            table {
                for (award in holders) tr {
                    td { person(people[award.owner], award.owner) }
                    td("muted small") { +"since ${award.grantedAt.date()}" }
                    td { if (insignia.rules.transfer == Transfer.BESTOW) chargesForm(award, insignia) }
                    td { a(href = "/awards/${award.id}", classes = "btn btn-sm") { icon(Icon.TREE); +"Trace" } }
                    td { awardButtons(award) }
                }
            }
        }

        if (!everAwarded) {
            h2 { +"Danger zone" }
            div("panel row danger-zone") {
                div {
                    b { +"Delete this insignia" }
                    p("muted small") { +"Only possible while it was never awarded. Afterwards, archive it instead." }
                }
                postButton(
                    "/admin/insignia/${insignia.id}/delete", "Delete ${insignia.name}", "danger",
                    confirm = "Delete ${insignia.name} for good?", icon = Icon.TRASH,
                )
            }
        }
    }
}

private suspend fun ApplicationCall.adminPerson(id: String) {
    val history = AwardService.history(id)
    val person = SlackProfile.person(id)
    val shown = ProfileSync.shown(history.filter { it.award.active }).map { it.award.id }.toSet()
    val all = InsigniaService.all()
    val givers = SlackProfile.people(history.map { it.award.grantedBy })
    page(person.name, topic = id, glyph = Glyph.Avatar(person), back = "/admin" to "Admin") {
        h2 { +"Insignia" }
        if (history.isEmpty()) emptyState(Icon.MEDAL, "Never had an insignia")
        else div("table") {
            table {
                for ((award, insignia) in history) tr {
                    td { insigniaImage(insignia, "small") }
                    td {
                        a(href = "/admin/insignia/${insignia.id}") { +insignia.name }
                        div("muted small") {
                            +"from "; person(givers[award.grantedBy], award.grantedBy); +" · ${award.grantedAt.date()}"
                        }
                    }
                    td {
                        statusTag(award)
                        if (award.active) {
                            +" "
                            if (award.id in shown) span("status ok") { +"On profile" }
                            else if (award.hidden) span("status") { +"Hidden" }
                        }
                    }
                    td { if (insignia.rules.transfer == Transfer.BESTOW && award.active) chargesForm(award, insignia) }
                    td { a(href = "/awards/${award.id}", classes = "btn btn-sm") { icon(Icon.TREE); +"Trace" } }
                    td { awardButtons(award) }
                }
            }
        }

        h2 { +"Issue to ${person.name}" }
        div("panel") { issueForm(all, preselected = null, recipient = person) }

        h2 { +"Profile field" }
        div("panel row") {
            div {
                b { +"Rewrite profile field" }
                p("muted small") { +"Rewrites ${person.name}'s profile field from the database." }
            }
            postButton("/admin/people/$id/sync", "Rewrite", icon = Icon.REFRESH)
        }
    }
}

private fun FlowContent.stat(value: Int, label: String, icon: Icon) {
    div("stat") {
        span("stat-icon") { icon(icon, 18) }
        div { b { +value.toString() }; span { +label } }
    }
}

private fun FlowContent.panelHead(title: String, hint: String) {
    div("panel-head") { h3 { +title }; p("muted small") { +hint } }
}

private fun FlowContent.statusTag(award: Award) {
    when (award.status) {
        AwardStatus.ACTIVE -> span("status ok") { +"Active" }
        AwardStatus.PASSED -> span("status") { +"Passed on" }
        AwardStatus.REVOKED -> span("status bad") { +"Revoked" }
    }
}

private fun FlowContent.awardButtons(award: Award) {
    when (award.status) {
        AwardStatus.ACTIVE -> postButton("/admin/awards/${award.id}/revoke", "Revoke", "btn btn-sm btn-danger", confirm = "Revoke this insignia?")
        AwardStatus.REVOKED -> postButton("/admin/awards/${award.id}/restore", "Restore", "btn btn-sm")
        AwardStatus.PASSED -> {}
    }
}

private fun FlowContent.chargesForm(award: Award, insignia: Insignia) {
    postForm("/admin/awards/${award.id}/charges", "inline") {
        input(type = InputType.number, name = "charges") {
            min = "0"; max = insignia.rules.maxCharges.toString(); value = award.charges.toString()
            attributes["aria-label"] = "Charges"
        }
        button(classes = "btn btn-sm") { +"Set" }
    }
}

/** Issue form. Several people can be chosen at once, e.g. all winners of an event. */
private fun FlowContent.issueForm(insignia: List<Insignia>, preselected: Insignia?, recipient: SlackProfile.Person?) {
    val issuable = insignia.filter { !it.archived }
    if (issuable.isEmpty()) {
        p("muted") { +"Create an insignia first." }
        return
    }
    postForm("/admin/issue", "issue-form") {
        div("grid") {
            label("key") { htmlFor = "issue-insignia"; +"Insignia" }
            select {
                id = "issue-insignia"
                name = "insignia"
                required = true
                issuable.forEach {
                    option {
                        value = it.id
                        selected = it.id == preselected?.id
                        if (it.rules.transfer == Transfer.BESTOW) attributes["data-max-charges"] = it.rules.maxCharges.toString()
                        +it.name
                    }
                }
            }
            span("key") { +"To" }
            if (recipient != null) {
                div {
                    input(type = InputType.hidden, name = "recipients") { value = recipient.id }
                    person(recipient, recipient.id)
                }
            } else peoplePicker("recipients")
            label("key") { attributes["data-charges"] = ""; htmlFor = "issue-charges"; +"Charges" }
            div("field") {
                attributes["data-charges"] = ""
                input(type = InputType.number, name = "charges") {
                    id = "issue-charges"
                    min = "1"; max = InsigniaRules.MAX_CHARGES_LIMIT.toString(); placeholder = "max"
                }
                span("hint") { +"How often it can be bestowed on. Empty: the most it allows." }
            }
        }
        div("form-actions") { button(classes = "btn btn-primary") { icon(Icon.SEND); +"Issue" } }
    }
}

/** The admin page the form was on (path only, so a foreign Referer can not redirect elsewhere). */
private fun ApplicationCall.back(default: String): String {
    val referer = request.headers[HttpHeaders.Referrer] ?: return default
    val url = runCatching { Url(referer) }.getOrNull() ?: return default
    val path = url.encodedPath
    return if (path.startsWith("/admin") && safeLocalPath(path) != null) path else default
}

/**
 * Name, picture and rules. The preset buttons and showing only the fields that matter for the chosen transfer
 * are done by app.js; without it every field is simply shown.
 */
private fun FlowContent.insigniaFields(insignia: Insignia?) {
    val rules = insignia?.rules ?: InsigniaRules()
    val prefix = insignia?.id ?: "new"
    div("grid") {
        label("key") { htmlFor = "$prefix-name"; +"Name" }
        input(type = InputType.text, name = "name") {
            id = "$prefix-name"; required = true; maxLength = "80"; value = insignia?.name.orEmpty()
        }
        label("key") { htmlFor = "$prefix-description"; +"Description" }
        div("field") {
            textArea {
                id = "$prefix-description"; name = "description"; required = true; maxLength = "500"; rows = "3"
                +insignia?.description.orEmpty()
            }
            span("hint") { +"Shown as the title of its Slack account." }
        }
        label("key") { htmlFor = "$prefix-image"; +"Image" }
        div("field") {
            input(type = InputType.url, name = "image") {
                id = "$prefix-image"; required = true; maxLength = "1000"
                value = insignia?.imageUrl.orEmpty(); placeholder = "https://…"
                attributes["pattern"] = "https://.+"
            }
            span("hint") { +"A public https link to a square picture." }
        }
        span("key js-only") { +"Start from" }
        div("presets js-only") {
            InsigniaRules.presets.forEach { (name, preset) ->
                button(type = ButtonType.button, classes = "btn btn-sm") {
                    attributes["data-preset-transfer"] = preset.transfer.name
                    attributes["data-preset-max"] = preset.maxCharges.toString()
                    attributes["data-preset-hideable"] = preset.hideable.toString()
                    attributes["data-preset-public"] = preset.chargesPublic.toString()
                    attributes["data-preset-stackable"] = preset.stackable.toString()
                    +PRESET_NAMES.getOrDefault(name, name)
                }
            }
        }
        label("key") { htmlFor = "$prefix-transfer"; +"Transfer" }
        div("field") {
            select {
                id = "$prefix-transfer"
                name = "transfer"
                attributes["data-transfer"] = ""
                Transfer.entries.forEach {
                    option {
                        value = it.name; selected = it == rules.transfer
                        attributes["data-explanation"] = it.explanation
                        +it.label
                    }
                }
            }
            span("hint") { attributes["data-transfer-hint"] = ""; +rules.transfer.explanation }
        }
        label("key") { attributes["data-bestow-only"] = ""; htmlFor = "$prefix-max"; +"Max charges" }
        div("field") {
            attributes["data-bestow-only"] = ""
            input(type = InputType.number, name = "maxCharges") {
                id = "$prefix-max"
                min = "0"; max = InsigniaRules.MAX_CHARGES_LIMIT.toString(); value = rules.maxCharges.toString()
            }
            span("hint") { +"The most charges it can be issued with. Stars use 3." }
        }
        span("key") { +"Options" }
        div("checks") {
            checkbox("hideable", "Holders can hide it", rules.hideable)
            checkbox("chargesPublic", "Everyone sees the charges", rules.chargesPublic, bestowOnly = true)
            checkbox("stackable", "One person can hold it several times", rules.stackable)
            if (insignia != null) checkbox("archived", "Archived: can not be issued anymore, holders keep it", insignia.archived)
        }
    }
}

private val PRESET_NAMES = mapOf("standard" to "Standard", "star" to "Star", "hot-potato" to "Hot potato")

private fun DIV.checkbox(name: String, text: String, checked: Boolean, bestowOnly: Boolean = false) {
    label("check") {
        if (bestowOnly) attributes["data-bestow-only"] = ""
        input(type = InputType.checkBox, name = name) { this.checked = checked }
        span { +text }
    }
}

private fun Parameters.rules(): InsigniaRules {
    val transfer = Transfer.entries.firstOrNull { it.name == this["transfer"] } ?: fail("Choose how it can be transferred.")
    val bestow = transfer == Transfer.BESTOW
    return try {
        InsigniaRules(
            transfer = transfer,
            // charges only mean something for Bestow; stored as 0 otherwise so the hidden field can not leave junk
            maxCharges = if (bestow) this["maxCharges"]?.trim()?.toIntOrNull() ?: fail("Max charges has to be a number.") else 0,
            hideable = this["hideable"] == "on",
            chargesPublic = bestow && this["chargesPublic"] == "on",
            stackable = this["stackable"] == "on",
        )
    } catch (e: IllegalArgumentException) {
        fail(e.message ?: "Invalid rules.")
    }
}
