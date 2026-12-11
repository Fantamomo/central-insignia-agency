package com.fantamomo.slack.cia.web

import com.fantamomo.slack.cia.insignia.AwardService
import com.fantamomo.slack.cia.insignia.InsigniaService
import com.fantamomo.slack.cia.insignia.fail
import com.fantamomo.slack.cia.slack.Directory
import com.fantamomo.slack.cia.slack.SlackProfile
import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.json.*

/**
 * People pickers: forms send the chosen member id in `<field>` and whatever was typed in `<field>_text`.
 * Without a choice (no JavaScript, or typed and submitted), the text is resolved here: member ids, mentions and
 * profile links work, and names when exactly one person has that name.
 */
private const val MAX_RECIPIENTS = 200

fun Route.peopleApi() {
    get("/api/people") {
        val user = call.user ?: return@get call.respond(HttpStatusCode.Unauthorized)
        if (!searchLimiter.allow(user.userId)) return@get call.respond(HttpStatusCode.TooManyRequests)
        val query = call.parameters["q"].orEmpty().trim().take(64)
        // insignia accounts can not receive anything, so do not suggest them
        val insigniaAccounts = InsigniaService.all().mapNotNull { it.slackUserId }.toSet()
        val idInQuery = AwardService.SLACK_USER_ID.find(query)?.value
        val byId = idInQuery?.let { id ->
            Directory.find(id)?.let { Suggestion(it.id, it.name, it.handle, it.imageUrl) }
                ?: if (SlackProfile.exists(id)) SlackProfile.person(id).let { Suggestion(it.id, it.name, "", it.imageUrl) } else null
        }
        val byName = Directory.search(query, limit = 8, exclude = insigniaAccounts).map { Suggestion(it.id, it.name, it.handle, it.imageUrl) }
        val people = (listOfNotNull(byId) + byName).filter { it.id !in insigniaAccounts }.distinctBy { it.id }.take(8)
        val body = buildJsonObject {
            put("ready", Directory.ready)
            putJsonArray("people") {
                people.forEach {
                    addJsonObject {
                        put("id", it.id)
                        put("name", it.name)
                        put("handle", it.handle)
                        put("image", it.image)
                    }
                }
            }
        }
        call.respondText(body.toString(), ContentType.Application.Json)
    }
}

private class Suggestion(val id: String, val name: String, val handle: String, val image: String?)

/** One person from a single picker. */
suspend fun recipientFrom(form: Parameters, field: String): String {
    form[field]?.trim()?.takeIf { it.matches(AwardService.SLACK_USER_ID) }?.let { return checkExists(it) }
    val text = form["${field}_text"]?.trim().orEmpty()
    if (text.isEmpty()) fail("Choose someone.")
    return resolve(text)
}

/** Everyone from a multi picker; pasted lists of ids or names (one per line or comma separated) work too. */
suspend fun recipientsFrom(form: Parameters, field: String): List<String> {
    val chosen = form.getAll(field).orEmpty().map { it.trim() }.filter { it.matches(AwardService.SLACK_USER_ID) }
    val typed = form["${field}_text"].orEmpty()
        .split(',', ';', '\n')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .flatMap { part ->
            val ids = AwardService.SLACK_USER_ID.findAll(part).map { it.value }.toList()
            ids.ifEmpty { listOf(resolve(part)) }
        }
    val all = (chosen + typed).distinct()
    if (all.isEmpty()) fail("Choose at least one person.")
    if (all.size > MAX_RECIPIENTS) fail("At most $MAX_RECIPIENTS people at once.")
    return all.onEach { checkExists(it) }
}

/** A member id, mention, profile link or exact name. */
suspend fun resolve(text: String): String {
    val clean = text.trim().take(200)
    AwardService.SLACK_USER_ID.find(clean)?.value?.let { return checkExists(it) }
    val matches = Directory.exact(clean)
    return when {
        matches.size == 1 -> matches.single().id
        matches.size > 1 -> fail("Several people are called \"$clean\". Pick the right one from the suggestions.")
        !Directory.ready -> fail("The member list is still loading. Enter their member ID for now (in Slack: their profile, ⋮, Copy member ID).")
        else -> fail("Nobody is called \"$clean\". Start typing and pick someone from the suggestions.")
    }
}

private suspend fun checkExists(id: String): String {
    if (Directory.find(id) == null && !SlackProfile.exists(id)) fail("There is no Slack user $id.")
    return id
}
