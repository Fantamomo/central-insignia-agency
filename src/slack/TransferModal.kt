package com.fantamomo.slack.cia.slack

import com.fantamomo.slack.cia.App
import com.fantamomo.slack.cia.data.Config
import com.fantamomo.slack.cia.insignia.*
import com.fantamomo.slack.cia.manager.DatabaseManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory

object TransferModal {
    private val log = LoggerFactory.getLogger(TransferModal::class.java)

    const val ACTION_PREFIX = "transfer:"
    private const val CALLBACK_ID = "transfer"
    private const val RECIPIENT_BLOCK = "recipient"
    private const val RECIPIENT_ACTION = "user"

    fun canTransfer(award: Award, insignia: Insignia) = award.active && when (insignia.rules.transfer) {
        Transfer.BESTOW -> award.charges > 0
        Transfer.PASS -> true
        Transfer.NONE -> false
    }

    fun button(award: Award, insignia: Insignia) = buildJsonObject {
        put("type", "button")
        putJsonObject("text") {
            put("type", "plain_text")
            put("text", if (insignia.rules.transfer == Transfer.BESTOW) "Bestow…" else "Pass on…")
        }
        put("action_id", "$ACTION_PREFIX${award.id}")
        put("value", award.id.toString())
        put("style", "primary")
    }

    fun register(router: SlackRouter) {
        router.interaction("view_submission") { request ->
            val view = request.payload["view"]?.jsonObject ?: return@interaction null
            if (view.string("callback_id") != CALLBACK_ID) return@interaction null
            submit(request.payload, view)
        }
    }

    fun open(payload: JsonObject, action: JsonObject) {
        val user = payload["user"]?.jsonObject?.string("id") ?: return
        val trigger = payload.string("trigger_id") ?: return
        val awardId = action.string("value")?.toLongOrNull() ?: return
        App.scope.launch {
            try {
                val view = try {
                    val (award, insignia) = load(awardId)
                    if (award.owner != user || !award.active) fail("You do not hold this ${insignia.name} anymore.")
                    if (!canTransfer(award, insignia)) fail("Your ${insignia.name} can not be given to anyone.")
                    form(award, insignia)
                } catch (e: InsigniaException) {
                    AppHome.publish(user) // the Home tab was out of date
                    message("Not possible", e.message.orEmpty())
                }
                slackApi("views.open", Config.SLACK_BOT_TOKEN, "trigger_id" to trigger, "view" to view.toString())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error("Could not open the transfer modal for {}", user, e)
            }
        }
    }

    private suspend fun submit(payload: JsonObject, view: JsonObject): JsonObject {
        val user = payload["user"]?.jsonObject?.string("id")!!
        val awardId = view.string("private_metadata")?.toLongOrNull()
            ?: return update(message("Something went wrong", "This form is broken, open it again from the Home tab."))
        val recipient = view["state"]?.jsonObject
            ?.get("values")?.jsonObject
            ?.get(RECIPIENT_BLOCK)?.jsonObject
            ?.get(RECIPIENT_ACTION)?.jsonObject
            ?.string("selected_user")
            ?: return errors("Choose a person.")

        val text = try {
            val (award, insignia) = load(awardId)
            when (insignia.rules.transfer) {
                Transfer.BESTOW -> {
                    val given = AwardService.bestow(user, award.id, recipient)
                    "You bestowed *${insignia.name.escape()}* on <@$recipient>. Theirs has ${given.charges} charge${if (given.charges == 1) "" else "s"}."
                }
                Transfer.PASS -> {
                    AwardService.pass(user, award.id, recipient)
                    "*${insignia.name.escape()}* is now <@$recipient>'s problem."
                }
                Transfer.NONE -> fail("${insignia.name} can not be given to anyone.")
            }
        } catch (e: InsigniaException) {
            return errors(e.message.orEmpty().replace(Regex("<@[A-Z0-9]+>"), "This person"))
        }

        App.scope.launch {
            AppHome.publish(user)
            AppHome.publish(recipient)
        }
        return update(message("Done", text))
    }

    private suspend fun load(awardId: Long): Pair<Award, Insignia> = DatabaseManager.transaction {
        val award = AwardRepository.find(awardId) ?: fail("This insignia does not exist.")
        award to InsigniaRepository.find(award.insigniaId)!!
    }

    private fun form(award: Award, insignia: Insignia): JsonObject {
        val bestow = insignia.rules.transfer == Transfer.BESTOW
        val explanation = if (bestow) {
            val next = award.charges - 1
            "Your ${insignia.name.escape()} keeps existing, but its charges drop to 0. " +
                    "The person you choose gets one with $next charge${if (next == 1) "" else "s"}" +
                    (if (next == 0) ", so it ends with them." else ", so they can bestow it on someone else.")
        } else {
            "It moves to the person you choose and you lose it."
        }
        return buildJsonObject {
            put("type", "modal")
            put("callback_id", CALLBACK_ID)
            put("private_metadata", award.id.toString())
            put("title", plain(if (bestow) "Bestow insignia" else "Pass on insignia"))
            put("submit", plain(if (bestow) "Bestow" else "Pass on"))
            put("close", plain("Cancel"))
            putJsonArray("blocks") {
                addJsonObject {
                    put("type", "section")
                    putJsonObject("text") {
                        put("type", "mrkdwn")
                        put("text", "*${insignia.name.escape()}*\n${insignia.description.escape().take(500)}")
                    }
                    putJsonObject("accessory") {
                        put("type", "image")
                        put("image_url", insignia.imageUrl)
                        put("alt_text", insignia.name.take(2000))
                    }
                }
                addJsonObject {
                    put("type", "context")
                    putJsonArray("elements") {
                        addJsonObject {
                            put("type", "mrkdwn")
                            put("text", explanation)
                        }
                    }
                }
                addJsonObject {
                    put("type", "input")
                    put("block_id", RECIPIENT_BLOCK)
                    put("label", plain(if (bestow) "Bestow it on" else "Pass it on to"))
                    putJsonObject("element") {
                        put("type", "users_select")
                        put("action_id", RECIPIENT_ACTION)
                        put("placeholder", plain("Choose a person"))
                    }
                }
            }
        }
    }

    private fun message(title: String, text: String) = buildJsonObject {
        put("type", "modal")
        put("title", plain(title))
        put("close", plain("Close"))
        putJsonArray("blocks") {
            addJsonObject {
                put("type", "section")
                putJsonObject("text") {
                    put("type", "mrkdwn")
                    put("text", text.take(3000))
                }
            }
        }
    }

    private fun errors(message: String) = buildJsonObject {
        put("response_action", "errors")
        putJsonObject("errors") { put(RECIPIENT_BLOCK, message.take(2000)) }
    }

    private fun update(view: JsonObject) = buildJsonObject {
        put("response_action", "update")
        put("view", view)
    }

    private fun plain(text: String) = buildJsonObject {
        put("type", "plain_text")
        put("text", text.take(24))
    }

    private fun String.escape() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}