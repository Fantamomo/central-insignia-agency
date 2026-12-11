package com.fantamomo.slack.cia.slack

import com.fantamomo.slack.cia.App
import com.fantamomo.slack.cia.data.Config
import com.fantamomo.slack.cia.insignia.Award
import com.fantamomo.slack.cia.insignia.Insignia
import com.fantamomo.slack.cia.insignia.Transfer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

// tells people when they receive an insignia, and logs every change to `slack.channel.log`.
// needs `slack.bot.token` with `chat:write`, without it, it does nothing.
object Notifier {
    private val log = LoggerFactory.getLogger(Notifier::class.java)

    fun received(award: Award, insignia: Insignia, from: String, how: String) {
        val extra = when (insignia.rules.transfer) {
            Transfer.BESTOW if award.charges > 0 ->
                " It has ${award.charges} charge${if (award.charges == 1) "" else "s"}: you can bestow it on someone whose project you find awesome."

            Transfer.BESTOW -> " It has no charges, so it ends with you."
            Transfer.PASS -> " You can pass it on to someone else" +
                    (if (insignia.rules.hideable) "." else ", and you can not hide it until you do. :smiling_imp:")

            else -> ""
        }
        dm(award.owner, "<@$from> $how *${insignia.name}* on you! _${insignia.description}_$extra\nManage your insignia: ${manageUrl()}")
        audit("<@$from> $how *${insignia.name}* on <@${award.owner}>" + chargesNote(award, insignia))
    }

    fun revoked(award: Award, insignia: Insignia, by: String) {
        audit("<@$by> revoked *${insignia.name}* from <@${award.owner}>")
    }

    private fun chargesNote(award: Award, insignia: Insignia) =
        if (insignia.rules.transfer == Transfer.BESTOW) " (${award.charges} charges)" else ""

    private fun manageUrl() = Config.PUBLIC_URL.trimEnd('/').ifEmpty { "(web UI not configured)" }

    private fun dm(user: String, text: String) = post(user, text)

    private fun audit(text: String) {
        if (Config.SLACK_CHANNEL_LOG.isNotBlank()) post(Config.SLACK_CHANNEL_LOG, text)
    }

    private fun post(channel: String, text: String) {
        if (Config.SLACK_BOT_TOKEN.isBlank()) return
        App.scope.launch {
            try {
                slackApi("chat.postMessage", Config.SLACK_BOT_TOKEN, "channel" to channel, "text" to text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("Could not post to {}: {}", channel, e.message)
            }
        }
    }
}
