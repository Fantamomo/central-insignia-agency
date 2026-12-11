package com.fantamomo.slack.cia.slack

import com.fantamomo.slack.cia.data.Config
import com.fantamomo.slack.cia.data.Constants.BULLET
import com.fantamomo.slack.cia.insignia.*
import com.fantamomo.slack.cia.manager.DatabaseManager
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import kotlin.time.Instant

object AppHome {

    private val log = LoggerFactory.getLogger(AppHome::class.java)

    // slack allows 100 blocks in a view, these limits keep us well below that
    private const val MAX_OWN = 15
    private const val MAX_CATALOGUE = 20
    private const val MAX_RECENT = 8

    private val command = Config.SLACK_SLASH_COMMAND

    fun register(router: SlackRouter) {
        if (Config.SLACK_BOT_TOKEN.isBlank()) {
            log.warn("SLACK_BOT_TOKEN is not set, will not receive app_home_opened events")
            return
        }
        router.event("app_home_opened") { request ->
            val event = request.event
            if (event.string("tab") != "home") return@event
            val user = event.string("user") ?: return@event
            publish(user)
        }
        router.interaction("block_actions") { request ->
            val actions = request.payload["actions"]?.jsonArray.orEmpty().map { it.jsonObject }
            for (action in actions) {
                if (action.string("action_id")?.startsWith(TransferModal.ACTION_PREFIX) == true) {
                    TransferModal.open(request.payload, action)
                }
            }
            null
        }
        TransferModal.register(router)
    }

    suspend fun publish(user: String) {
        try {
            val view = build(user)
            slackApi("views.publish", Config.SLACK_BOT_TOKEN, "user_id" to user, "view" to view.toString())
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error("Could not publish the Home tab of {}", user, e)
        }
    }

    private suspend fun build(user: String): JsonObject {
        val admin = AwardService.isAdmin(user)
        val data = DatabaseManager.transaction {
            val insignia = InsigniaRepository.all(includeArchived = true)
            HomeData(
                own = AwardRepository.ofOwner(user),
                insignia = insignia,
                counts = AwardRepository.activeCounts(),
                recent = if (admin) AwardRepository.recent(MAX_RECENT) else emptyList(),
                holders = if (admin) AwardRepository.owners().size else 0,
            )
        }

        val blocks = buildJsonArray {
            header("Central Insignia Agency")
            context("Insignia show up on your Slack profile. Use `$command` or the web UI to manage them.")
            webButton("Open the web UI", "/", style = "primary")
            divider()

            ownSection(data)
            divider()
            catalogueSection(data)

            if (admin) {
                divider()
                adminSection(data)
            }
        }

        return buildJsonObject {
            put("type", "home")
            put("blocks", blocks)
        }
    }

    private fun JsonArrayBuilder.ownSection(data: HomeData) {
        header("Your insignia")
        if (data.own.isEmpty()) {
            section("You have no insignia yet. Someone who holds one that can be bestowed or passed on might give you one.")
            return
        }
        for (award in data.own.take(MAX_OWN)) {
            val insignia = data.byId[award.insigniaId] ?: continue
            val notes = buildList {
                when (insignia.rules.transfer) {
                    Transfer.BESTOW -> add(
                        if (award.charges > 0) "${award.charges} charge${plural(award.charges)} left"
                        else "no charges left, it ends with you"
                    )
                    Transfer.PASS -> add("can be passed on" + if (insignia.rules.hideable) "" else ", can not be hidden until you do")
                    Transfer.NONE -> {}
                }
                if (award.hidden) add("hidden from your profile")
                add("since ${award.grantedAt.slackDate()}")
            }
            insigniaSection(insignia, extra = notes.joinToString(" · "), link = "/awards/${award.id}")
            if (TransferModal.canTransfer(award, insignia)) {
                add(buildJsonObject {
                    put("type", "actions")
                    putJsonArray("elements") { add(TransferModal.button(award, insignia)) }
                })
            }
        }
        if (data.own.size > MAX_OWN) context("And ${data.own.size - MAX_OWN} more, see them all in the web UI.")
    }

    private fun JsonArrayBuilder.catalogueSection(data: HomeData) {
        val active = data.insignia.filterNot { it.archived }
        header("All insignia (${active.size})")
        if (active.isEmpty()) {
            section("There are no insignia yet.")
            return
        }
        // most held first, so the well known ones are on top
        val sorted = active.sortedByDescending { data.counts[it.id] ?: 0 }
        for (insignia in sorted.take(MAX_CATALOGUE)) {
            val count = data.counts[insignia.id] ?: 0
            val extra = "${insignia.rules.transfer.label} · held by $count ${if (count == 1) "person" else "people"}" +
                    (insignia.slackUserId?.let { " · <@$it>" } ?: "")
            insigniaSection(insignia, extra = extra, link = "/insignia/${insignia.id}")
        }
        if (sorted.size > MAX_CATALOGUE) context("And ${sorted.size - MAX_CATALOGUE} more in the web UI.")
    }

    private fun JsonArrayBuilder.adminSection(data: HomeData) {
        header("Admin")
        val archived = data.insignia.count { it.archived }
        add(buildJsonObject {
            put("type", "section")
            putJsonArray("fields") {
                field("*Insignia*\n${data.insignia.size - archived}" + if (archived > 0) " (+$archived archived)" else "")
                field("*Active awards*\n${data.counts.values.sum()}")
                field("*People with insignia*\n${data.holders}")
                field("*Log channel*\n" + Config.SLACK_CHANNEL_LOG.ifBlank { "not set" }.let { if (it.startsWith("C")) "<#$it>" else it })
            }
        })
        webButton("Admin dashboard", "/admin", style = "primary")

        val unlinked = data.insignia.filter { !it.archived && it.slackUserId == null }
        val problems = buildList {
            if (unlinked.isNotEmpty()) {
                add("No Slack account, so not shown in profiles: " + unlinked.joinToString(", ") { "*${it.name.escape()}* (`${it.id}`)" } +
                        ". Fix with `$command link <insignia>`.")
            }
            if (Config.SLACK_USER_TOKEN.isBlank()) add("`slack.user.token` is not set, so profiles can not be updated.")
            if (Config.USER_PROFILE_FIELD_ID.isBlank()) add("`user.profile.field.id` is not set, so insignia are not shown in profiles.")
            if (Config.PUBLIC_URL.isBlank()) add("`public.url` is not set, so links to the web UI do not work.")
        }
        if (problems.isNotEmpty()) {
            section("*Needs attention*\n" + problems.joinToString("\n") { "$BULLET $it" })
        }

        if (data.recent.isNotEmpty()) {
            section("*Recent activity*\n" + data.recent.joinToString("\n") { award ->
                val name = data.byId[award.insigniaId]?.name?.escape() ?: award.insigniaId
                val status = when (award.status) {
                    AwardStatus.REVOKED -> " (revoked since)"
                    AwardStatus.PASSED -> " (passed on since)"
                    AwardStatus.ACTIVE -> ""
                }
                "$BULLET <@${award.grantedBy}> gave *$name* to <@${award.owner}>, ${award.grantedAt.slackDate()}$status `#${award.id}`"
            })
        }

        context(
            "`$command issue <insignia> @person [charges]` · `$command revoke <award id>` · " +
                    "`$command create …` · `$command sync`"
        )
    }

    private fun JsonArrayBuilder.insigniaSection(insignia: Insignia, extra: String, link: String) {
        add(buildJsonObject {
            put("type", "section")
            putJsonObject("text") {
                put("type", "mrkdwn")
                val name = "*${insignia.name.escape()}*"
                val title = if (Config.PUBLIC_URL.isBlank()) name else "<${webUrl(link)}|$name>"
                put("text", "$title\n${insignia.description.escape().take(300)}\n_${extra}_".take(3000))
            }
            putJsonObject("accessory") {
                put("type", "image")
                put("image_url", insignia.imageUrl)
                put("alt_text", insignia.name.take(2000))
            }
        })
    }

    private class HomeData(
        val own: List<Award>,
        val insignia: List<Insignia>,
        val counts: Map<String, Int>,
        val recent: List<Award>,
        val holders: Int,
    ) {
        val byId = insignia.associateBy { it.id }
    }

    private fun JsonArrayBuilder.header(text: String) = add(buildJsonObject {
        put("type", "header")
        putJsonObject("text") {
            put("type", "plain_text")
            put("text", text.take(150))
        }
    })

    private fun JsonArrayBuilder.section(text: String) = add(buildJsonObject {
        put("type", "section")
        putJsonObject("text") {
            put("type", "mrkdwn")
            put("text", text.take(3000))
        }
    })

    private fun JsonArrayBuilder.context(text: String) = add(buildJsonObject {
        put("type", "context")
        putJsonArray("elements") {
            addJsonObject {
                put("type", "mrkdwn")
                put("text", text.take(3000))
            }
        }
    })

    private fun JsonArrayBuilder.divider() = add(buildJsonObject { put("type", "divider") })

    private fun JsonArrayBuilder.field(text: String) = addJsonObject {
        put("type", "mrkdwn")
        put("text", text.take(2000))
    }

    private fun JsonArrayBuilder.webButton(text: String, path: String, style: String? = null) {
        if (Config.PUBLIC_URL.isBlank()) return
        add(buildJsonObject {
            put("type", "actions")
            putJsonArray("elements") { add(button(text, path, style)) }
        })
    }

    private fun button(text: String, path: String, style: String? = null) = buildJsonObject {
        put("type", "button")
        putJsonObject("text") {
            put("type", "plain_text")
            put("text", text)
        }
        put("action_id", "link:$path")
        put("url", webUrl(path))
        if (style != null) put("style", style)
    }

    private fun webUrl(path: String) = Config.PUBLIC_URL.trimEnd('/') + path

    private fun plural(n: Int) = if (n == 1) "" else "s"

    private fun Instant.slackDate() = "<!date^$epochSeconds^{date_short}|${toString().substringBefore('T')}>"

    private fun String.escape() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
