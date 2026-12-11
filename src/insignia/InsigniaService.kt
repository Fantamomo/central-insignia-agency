package com.fantamomo.slack.cia.insignia

import com.fantamomo.slack.cia.data.Config
import com.fantamomo.slack.cia.manager.DatabaseManager
import com.fantamomo.slack.cia.slack.DummyAccounts
import com.fantamomo.slack.cia.slack.OAuth
import com.fantamomo.slack.cia.slack.hasAdminScope
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory

// creating and editing insignia, and keeping their dummy Slack account (name, photo, title) in step with them.
// all functions return a message for the admin
object InsigniaService {
    private val log = LoggerFactory.getLogger(InsigniaService::class.java)

    suspend fun all(includeArchived: Boolean = true) = DatabaseManager.transaction { InsigniaRepository.all(includeArchived) }

    suspend fun find(id: String) = DatabaseManager.transaction { InsigniaRepository.find(id) }

    suspend fun holders(id: String) = DatabaseManager.transaction { AwardRepository.ofInsignia(id) }

    suspend fun create(admin: String, name: String, description: String, imageUrl: String, rules: InsigniaRules): String {
        requireAdmin(admin)
        validate(name, description, imageUrl)
        val insignia = DatabaseManager.transaction {
            val base = slug(name)
            var id = base
            var n = 2
            while (InsigniaRepository.find(id) != null) id = "$base-${n++}"
            InsigniaRepository.insert(id, name.trim(), description.trim(), imageUrl.trim(), rules)
            InsigniaRepository.find(id)!!
        }
        return "Created ${insignia.name} (`${insignia.id}`). " + createSlackAccount(insignia, admin)
    }

    suspend fun edit(
        admin: String,
        id: String,
        name: String,
        description: String,
        imageUrl: String,
        rules: InsigniaRules,
        archived: Boolean,
    ): String {
        requireAdmin(admin)
        validate(name, description, imageUrl)
        val (before, after) = DatabaseManager.transaction {
            val before = InsigniaRepository.find(id) ?: fail("There is no insignia `$id`.")
            InsigniaRepository.update(id, name.trim(), description.trim(), imageUrl.trim(), rules, archived)
            before to InsigniaRepository.find(id)!!
        }
        if (before.rules.hideable != after.rules.hideable) {
            ProfileSync.request(*holders(id).map { it.owner }.toTypedArray())
        }
        val slackChanged = before.name != after.name || before.description != after.description || before.imageUrl != after.imageUrl
        return "Saved ${after.name}. " + if (slackChanged) updateSlackAccount(after, admin) else ""
    }

    suspend fun delete(admin: String, id: String): String {
        requireAdmin(admin)
        val insignia = DatabaseManager.transaction {
            val insignia = InsigniaRepository.find(id) ?: fail("There is no insignia `$id`.")
            if (AwardRepository.everAwarded(id)) fail("${insignia.name} was already awarded, archive it instead.")
            InsigniaRepository.delete(id)
            insignia
        }
        return "Deleted ${insignia.name}." + (insignia.slackUserId?.let { " Its Slack account <@$it> still exists, deactivate it by hand." } ?: "")
    }

    suspend fun unlink(admin: String, id: String): String {
        requireAdmin(admin)
        DatabaseManager.transaction {
            InsigniaRepository.find(id) ?: fail("There is no insignia `$id`.")
            InsigniaRepository.linkSlackUser(id, null)
        }
        ProfileSync.request(*holders(id).map { it.owner }.toTypedArray())
        return "Unlinked. Link another account to show it in profiles again."
    }

    suspend fun signInLink(id: String, admin: String): String {
        requireAdmin(admin)
        val insignia = find(id) ?: fail("There is no insignia `$id`.")
        return OAuth.link { userId, token ->
            check(userId != admin && userId !in Config.ADMIN_USERS) {
                "You are signed in as yourself. Open the link while signed in as the account of the insignia."
            }
            DatabaseManager.transaction {
                val other = InsigniaRepository.findBySlackUser(userId)
                check(other == null || other.id == insignia.id) { "This account already is the insignia ${other!!.name}." }
                check(!AwardRepository.ofOwner(userId).any()) { "This account holds insignia, so it is a real person." }
            }
            val current = find(id)!!
            val warning = DummyAccounts.applyWithToken(userId, token, current.name, current.description, current.imageUrl)
            OAuth.saveToken(userId, token)
            DatabaseManager.transaction { InsigniaRepository.linkSlackUser(id, userId) }
            "Done, this account is now the insignia ${current.name}." + warning?.let { "\n\nBut: $it" }.orEmpty()
        }
    }

    private suspend fun createSlackAccount(insignia: Insignia, admin: String): String {
        return try {
            if (!hasAdminScope()) {
                return "Make a Slack account for it, sign in as that account (best in a private window) and open this link there: " +
                        signInLink(insignia.id, admin)
            }
            val userId = DummyAccounts.createAsAdmin(insignia.name, insignia.description, insignia.imageUrl)
            DatabaseManager.transaction { InsigniaRepository.linkSlackUser(insignia.id, userId) }
            "Its Slack account is <@$userId>."
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error("Could not create the Slack account of {}", insignia.id, e)
            "But its Slack account could not be created (${e.message}). Link one by hand."
        }
    }

    private suspend fun updateSlackAccount(insignia: Insignia, admin: String): String {
        val userId = insignia.slackUserId ?: return "It has no Slack account yet."
        return try {
            val token = OAuth.token(userId)
            when {
                token != null -> DummyAccounts.applyWithToken(userId, token, insignia.name, insignia.description, insignia.imageUrl)
                    ?.let { "Slack account partly updated: $it" } ?: "Slack account updated."

                hasAdminScope() -> {
                    DummyAccounts.editAsAdmin(userId, insignia.name, insignia.description, insignia.imageUrl)
                    "Slack account updated."
                }

                else -> "To update its Slack account, sign in as <@$userId> and open: " + signInLink(insignia.id, admin)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error("Could not update the Slack account of {}", insignia.id, e)
            "Its Slack account could not be updated: ${e.message}"
        }
    }

    private fun requireAdmin(user: String) {
        if (!AwardService.isAdmin(user)) fail("Only admins can do that.")
    }

    private fun validate(name: String, description: String, imageUrl: String) {
        if (name.isBlank() || name.length > 80) fail("The name has to be 1 to 80 characters long.")
        if (description.isBlank() || description.length > 500) fail("The description has to be 1 to 500 characters long.")
        val image = imageUrl.trim()
        if (image.length > 1000 || !image.startsWith("https://") || image.any { it.isWhitespace() || it == '"' || it == '<' || it == '>' }) {
            fail("The image has to be a public https link.")
        }
    }

    private fun slug(name: String) =
        name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(48).ifEmpty { "insignia" }
}
