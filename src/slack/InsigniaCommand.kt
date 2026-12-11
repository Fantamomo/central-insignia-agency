package com.fantamomo.slack.cia.slack

import com.fantamomo.slack.cia.App
import com.fantamomo.slack.cia.data.Config
import com.fantamomo.slack.cia.data.Constants.BULLET
import com.fantamomo.slack.cia.data.SharedData
import com.fantamomo.slack.cia.insignia.*
import com.fantamomo.slack.cia.manager.DatabaseManager
import io.ktor.client.request.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

/**
 * `/insignia` (default command, may be overridden with [Config.SLACK_SLASH_COMMAND]),
 * the Slack way to do what the web UI does. Needs *Escape channels, users, and links* turned on,
 * so mentions arrive as `<@U123>`.
 */
object InsigniaCommand {
    private val log = LoggerFactory.getLogger(InsigniaCommand::class.java)
    private val mention = Regex("<@([UW][A-Z0-9]+)(?:\\|[^>]*)?>")

    private val command = Config.SLACK_SLASH_COMMAND

    private val usage = """
        `$command list` your insignia
        `$command bestow <insignia> @person` bestow a star-like insignia (uses up your charges)
        `$command pass <insignia> @person` pass on an insignia that has to be passed on
        Or manage them on the web: %s
    """.trimIndent()

    private val adminUsage = """
        *Admin*
        `$command create Name | Description | https://image-url | standard|star|hot-potato`
        `$command edit <insignia> Name | Description | https://image-url`
        `$command issue <insignia> @person [charges]`
        `$command revoke <award id>`
        `$command link <insignia>` link a Slack account by hand
        `$command sync` rewrite every profile field
        `<insignia>` is the id (like `star`) or the @account of the insignia.
    """.trimIndent()

    fun register(router: SlackRouter) {
        router.command(command) { request ->
            // slack wants an ack within 3 seconds, so the answer is sent to the response_url afterwards
            App.scope.launch {
                val answer = try {
                    handle(request.payload)
                } catch (e: InsigniaException) {
                    e.message.orEmpty()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.error("Command $command failed", e)
                    "Failed: ${e.message}"
                }
                SharedData.client.post(request.payload.string("response_url")!!) {
                    contentType(ContentType.Application.Json)
                    setBody(buildJsonObject { put("text", answer) }.toString())
                }
            }
            null
        }
    }

    private suspend fun handle(payload: JsonObject): String {
        val user = payload.string("user_id")!!
        val text = payload.string("text").orEmpty().trim().unescape()
        val action = text.substringBefore(' ').lowercase()
        val args = text.substringAfter(' ', "").trim()
        val admin = AwardService.isAdmin(user)

        return when (action) {
            "list", "" -> list(user)
            "bestow", "pass" -> transfer(user, args, bestow = action == "bestow")
            "create" -> admin(admin) { create(user, args) }
            "edit" -> admin(admin) { edit(user, args) }
            "issue", "give" -> admin(admin) { issue(user, args) }
            "revoke", "remove" -> admin(admin) {
                AwardService.revoke(user, args.toLongOrNull() ?: fail("Usage: `$command revoke <award id>`"))
                "Revoked."
            }
            "link" -> admin(admin) {
                val insignia = resolve(args.substringBefore(' '))
                "Sign in to Slack as the account of ${insignia.name} (best in a private window) and open: " +
                        InsigniaService.signInLink(insignia.id, user)
            }
            "sync" -> admin(admin) {
                App.scope.launch { ProfileSync.syncAll() }
                "Syncing every profile in the background."
            }
            else -> help(admin)
        }
    }

    private suspend fun list(user: String): String {
        val awards = AwardService.of(user)
        if (awards.isEmpty()) return "You have no insignia yet."
        return awards.joinToString("\n") { (award, insignia) ->
            buildString {
                append("$BULLET *${insignia.name}* (`${insignia.id}`)")
                if (insignia.rules.transfer == Transfer.BESTOW) append(", ${award.charges} charges")
                if (insignia.rules.transfer == Transfer.PASS) append(", can be passed on")
                if (award.hidden) append(", hidden")
            }
        } + "\nManage them: ${Config.PUBLIC_URL}"
    }

    private suspend fun transfer(user: String, args: String, bestow: Boolean): String {
        val (reference, recipient) = insigniaAndPerson(args)
            ?: fail("Usage: `$command ${if (bestow) "bestow" else "pass"} <insignia> @person`")
        val insignia = resolve(reference)
        // with stackable insignia someone can hold several: use the one with the most charges
        val award = AwardService.of(user).map { it.award }
            .filter { it.insigniaId == insignia.id }
            .maxByOrNull { it.charges }
            ?: fail("You do not have ${insignia.name}.")
        return if (bestow) {
            val given = AwardService.bestow(user, award.id, recipient)
            "You bestowed ${insignia.name} on <@$recipient>, their's has ${given.charges} charges."
        } else {
            AwardService.pass(user, award.id, recipient)
            "${insignia.name} is now <@$recipient>'s problem."
        }
    }

    private suspend fun create(user: String, args: String): String {
        // we use | instead of the normally used ' ' (space) because a description can contain spaces, but | is unlikely to be used in a description
        // and if | still needs to be in a description, please use the website instead
        val parts = args.split("|").map { it.trim() }
        if (parts.size !in 3..4) fail("Usage: `$command create Name | Description | https://image-url | standard|star|hot-potato`")
        val rules = parts.getOrNull(3)?.let { InsigniaRules.presets[it.lowercase()] ?: fail("Unknown preset `$it`.") }
            ?: InsigniaRules()
        return InsigniaService.create(user, parts[0], parts[1], parts[2].link(), rules)
    }

    private suspend fun edit(user: String, args: String): String {
        val insignia = resolve(args.substringBefore(' '))
        val parts = args.substringAfter(' ', "").split("|").map { it.trim() }
        if (parts.size != 3) fail("Usage: `$command edit <insignia> Name | Description | https://image-url`")
        return InsigniaService.edit(user, insignia.id, parts[0], parts[1], parts[2].link(), insignia.rules, insignia.archived)
    }

    private suspend fun issue(user: String, args: String): String {
        val (reference, recipient) = insigniaAndPerson(args) ?: fail("Usage: `$command issue <insignia> @person [charges]`")
        val insignia = resolve(reference)
        val charges = args.trim().substringAfterLast(' ').toIntOrNull() ?: insignia.rules.maxCharges
        val award = AwardService.issue(user, insignia.id, recipient, charges)
        return "Issued ${insignia.name} to <@$recipient>" +
                (if (insignia.rules.transfer == Transfer.BESTOW) " with ${award.charges} charges." else ".")
    }

    private fun insigniaAndPerson(args: String): Pair<String, String>? {
        val reference = args.substringBefore(' ').takeIf { it.isNotBlank() } ?: return null
        val rest = args.substringAfter(' ', "")
        val person = mention.find(rest)?.groupValues?.get(1) ?: return null
        return reference to person
    }

    private suspend fun resolve(reference: String): Insignia = DatabaseManager.transaction {
        val id = mention.matchEntire(reference)?.groupValues?.get(1)
        (if (id != null) InsigniaRepository.findBySlackUser(id) else InsigniaRepository.find(reference.lowercase()))
            ?: fail("There is no insignia `$reference`.")
    }

    private inline fun admin(isAdmin: Boolean, block: () -> String): String =
        if (isAdmin) block() else "Only admins can do that."

    private fun help(admin: Boolean) = usage.format(Config.PUBLIC_URL) + if (admin) "\n\n$adminUsage" else ""

    // slack turns links into <url> or <url|label>
    private fun String.link() = removeSurrounding("<", ">").substringBefore('|')

    private fun String.unescape() = replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
}
