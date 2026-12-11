package com.fantamomo.slack.cia.insignia

import com.fantamomo.slack.cia.data.Config
import com.fantamomo.slack.cia.manager.DatabaseManager
import com.fantamomo.slack.cia.slack.Notifier

object AwardService {

    fun isAdmin(user: String) = user in Config.ADMIN_USERS

    // an admin gives someone an insignia, For BESTOW insignia, [charges] is how long the chain may become
    suspend fun issue(admin: String, insigniaId: String, recipient: String, charges: Int = 0): Award {
        if (!isAdmin(admin)) fail("Only admins can issue insignia.")
        val (award, insignia) = DatabaseManager.transaction {
            val insignia = InsigniaRepository.find(insigniaId) ?: fail("There is no insignia `$insigniaId`.")
            if (insignia.archived) fail("${insignia.name} is archived and can not be issued anymore.")
            val rules = insignia.rules
            val issuedCharges = if (rules.transfer == Transfer.BESTOW) {
                if (charges !in 1..rules.maxCharges) fail("${insignia.name} can be issued with 1 to ${rules.maxCharges} charges.")
                charges
            } else 0
            checkCanReceive(insignia, recipient)
            val id = AwardRepository.insert(insignia.id, recipient, issuedCharges, parent = null, grantedBy = admin)
            AwardRepository.find(id)!! to insignia
        }
        ProfileSync.request(recipient)
        Notifier.received(award, insignia, from = admin, how = "issued")
        return award
    }


    // BESTOW: the holder gives it on. Their award keeps existing with 0 charges (they keep the recognition),
    // the recipient gets a new award with one charge less, linked to the holder's
    suspend fun bestow(actor: String, awardId: Long, recipient: String): Award {
        val (award, insignia) = DatabaseManager.transaction {
            val award = AwardRepository.find(awardId, lock = true) ?: fail("This insignia does not exist.")
            val insignia = InsigniaRepository.find(award.insigniaId)!!
            if (award.owner != actor) fail("This is not your ${insignia.name}.")
            if (!award.active) fail("You do not hold this ${insignia.name} anymore.")
            if (insignia.rules.transfer != Transfer.BESTOW) fail("${insignia.name} can not be bestowed.")
            if (award.charges <= 0) fail("Your ${insignia.name} has no charges left.")
            if (recipient == actor) fail("You can not bestow it on yourself.")
            checkCanReceive(insignia, recipient)

            AwardRepository.setCharges(award.id, 0)
            val id = AwardRepository.insert(insignia.id, recipient, award.charges - 1, parent = award, grantedBy = actor)
            AwardRepository.find(id)!! to insignia
        }
        ProfileSync.request(recipient)
        Notifier.received(award, insignia, from = actor, how = "bestowed")
        return award
    }

    // PASS: the insignia moves to the recipient, the holder loses it
    suspend fun pass(actor: String, awardId: Long, recipient: String): Award {
        val (award, insignia) = DatabaseManager.transaction {
            val award = AwardRepository.find(awardId, lock = true) ?: fail("This insignia does not exist.")
            val insignia = InsigniaRepository.find(award.insigniaId)!!
            if (award.owner != actor) fail("This is not your ${insignia.name}.")
            if (!award.active) fail("You do not hold this ${insignia.name} anymore.")
            if (insignia.rules.transfer != Transfer.PASS) fail("${insignia.name} can not be passed on.")
            if (recipient == actor) fail("You already have it.")
            checkCanReceive(insignia, recipient)

            AwardRepository.end(award.id, AwardStatus.PASSED)
            val id = AwardRepository.insert(insignia.id, recipient, award.charges, parent = award, grantedBy = actor)
            AwardRepository.find(id)!! to insignia
        }
        ProfileSync.request(actor, recipient)
        Notifier.received(award, insignia, from = actor, how = "passed")
        return award
    }

    // REVOKE: revokes an insignia, what have you thought would it do
    suspend fun revoke(admin: String, awardId: Long) {
        if (!isAdmin(admin)) fail("Only admins can revoke insignia.")
        val (award, insignia) = DatabaseManager.transaction {
            val award = AwardRepository.find(awardId, lock = true) ?: fail("This award does not exist.")
            if (!award.active) fail("This award is not active.")
            AwardRepository.end(award.id, AwardStatus.REVOKED)
            award to InsigniaRepository.find(award.insigniaId)!!
        }
        ProfileSync.request(award.owner)
        Notifier.revoked(award, insignia, by = admin)
    }

    suspend fun setHidden(actor: String, awardId: Long, hidden: Boolean) {
        DatabaseManager.transaction {
            val award = ownActive(actor, awardId)
            val insignia = InsigniaRepository.find(award.insigniaId)!!
            if (hidden && !insignia.rules.hideable) fail("${insignia.name} can not be hidden. Pass it on to get rid of it.")
            AwardRepository.setHidden(award.id, hidden)
        }
        ProfileSync.request(actor)
    }

    // Admin: changes how many charges are left on an award
    suspend fun setCharges(admin: String, awardId: Long, charges: Int) {
        if (!isAdmin(admin)) fail("Only admins can change charges.")
        DatabaseManager.transaction {
            val award = AwardRepository.find(awardId, lock = true) ?: fail("This award does not exist.")
            val insignia = InsigniaRepository.find(award.insigniaId)!!
            if (insignia.rules.transfer != Transfer.BESTOW) fail("${insignia.name} has no charges.")
            if (charges !in 0..insignia.rules.maxCharges) fail("Charges have to be between 0 and ${insignia.rules.maxCharges}.")
            AwardRepository.setCharges(award.id, charges)
        }
    }

    // Admin: gives back a revoked award (someone miss clicked)
    suspend fun restore(admin: String, awardId: Long) {
        if (!isAdmin(admin)) fail("Only admins can restore insignia.")
        val owner = DatabaseManager.transaction {
            val award = AwardRepository.find(awardId, lock = true) ?: fail("This award does not exist.")
            if (award.status != AwardStatus.REVOKED) fail("Only revoked awards can be restored.")
            val insignia = InsigniaRepository.find(award.insigniaId)!!
            if (!insignia.rules.stackable && AwardRepository.holds(award.owner, insignia.id)) {
                fail("<@${award.owner}> already has ${insignia.name} again.")
            }
            AwardRepository.restore(award.id)
            award.owner
        }
        ProfileSync.request(owner)
    }

    // Admin: issues to several people, returns one line per person
    suspend fun issueMany(admin: String, insigniaId: String, recipients: List<String>, charges: Int): List<String> =
        recipients.distinct().map { recipient ->
            try {
                issue(admin, insigniaId, recipient, charges)
                "<@$recipient>: issued"
            } catch (e: InsigniaException) {
                "<@$recipient>: ${e.message}"
            }
        }

    // every award a person ever had, also passed and revoked ones (for admins)
    suspend fun history(owner: String): List<AwardWithInsignia> = DatabaseManager.transaction {
        val awards = AwardRepository.ofOwner(owner, activeOnly = false)
        val insignia = InsigniaRepository.byIds(awards.map { it.insigniaId }.toSet())
        awards.map { AwardWithInsignia(it, insignia.getValue(it.insigniaId)) }
    }

    // The active awards of a person with their insignia, oldest first
    suspend fun of(owner: String): List<AwardWithInsignia> = DatabaseManager.transaction {
        val awards = AwardRepository.ofOwner(owner)
        val insignia = InsigniaRepository.byIds(awards.map { it.insigniaId }.toSet())
        awards.map { AwardWithInsignia(it, insignia.getValue(it.insigniaId)) }
    }

    // The whole chain an award belongs to, so people can trace where it came from
    suspend fun chain(awardId: Long): Chain = DatabaseManager.transaction {
        val award = AwardRepository.find(awardId) ?: fail("This award does not exist.")
        Chain(InsigniaRepository.find(award.insigniaId)!!, AwardRepository.chain(award.chainRoot), focus = award.id)
    }

    private suspend fun ownActive(actor: String, awardId: Long): Award {
        val award = AwardRepository.find(awardId, lock = true)
        if (award == null || award.owner != actor || !award.active) fail("This is not one of your insignia.")
        return award
    }

    private suspend fun checkCanReceive(insignia: Insignia, recipient: String) {
        if (!recipient.matches(SLACK_USER_ID)) fail("`$recipient` is not a Slack user id.")
        if (recipient == insignia.slackUserId) fail("An insignia can not hold itself.")
        if (InsigniaRepository.findBySlackUser(recipient) != null) fail("Insignia accounts can not receive insignia.")
        if (!insignia.rules.stackable && AwardRepository.holds(recipient, insignia.id)) {
            fail("<@$recipient> already has ${insignia.name}.")
        }
    }

    val SLACK_USER_ID = Regex("(?<![A-Za-z0-9])[UW][A-Z0-9]{8,}(?![A-Za-z0-9])")
}

class Chain(val insignia: Insignia, val awards: List<Award>, val focus: Long) {
    val byId = awards.associateBy { it.id }
    val children = awards.filter { it.parentId != null }.groupBy { it.parentId!! }
    val root get() = awards.first { it.parentId == null }

    val lineage: List<Award>
        get() = generateSequence(byId[focus]) { it.parentId?.let(byId::get) }.toList().asReversed()
}
