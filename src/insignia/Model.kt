package com.fantamomo.slack.cia.insignia

import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * What an insignia can do. Stored as JSON on the insignia.
 *
 * To add a new property: add a field **with a default value** here, handle it in [AwardService],
 * and add it to the admin form. Existing insignia get the default, no migration needed.
 */
@Serializable
data class InsigniaRules(
    /** How holders can give it to someone else. */
    val transfer: Transfer = Transfer.NONE,
    /** BESTOW only: the most charges an admin may issue it with. */
    val maxCharges: Int = 0,
    /** Whether holders may hide it from their profile. False for troll insignia that have to be passed on. */
    val hideable: Boolean = true,
    /** Whether others can see how many charges are left. The holder always can. */
    val chargesPublic: Boolean = false,
    /** Whether one person may hold it more than once. */
    val stackable: Boolean = false,
) {
    init {
        require(maxCharges in 0..MAX_CHARGES_LIMIT) { "Max charges has to be between 0 and $MAX_CHARGES_LIMIT." }
        require(transfer != Transfer.BESTOW || maxCharges >= 1) { "A bestowable insignia needs at least 1 max charge." }
    }

    companion object {
        const val MAX_CHARGES_LIMIT = 10

        val default = InsigniaRules()

        /** Ready-made rule sets for the admin UI. */
        val presets = linkedMapOf(
            "standard" to default,
            "star" to InsigniaRules(transfer = Transfer.BESTOW, maxCharges = 3),
            "hot-potato" to InsigniaRules(transfer = Transfer.PASS, hideable = false),
        )
    }
}

enum class Transfer(val label: String, val explanation: String) {
    // an award
    NONE("Not transferable", "Only admins can issue it."),
    // for something called stars
    BESTOW(
        "Bestow (chain)",
        "Holders with charges can bestow it once: theirs drops to 0 charges, the next person gets one with one charge less.",
    ),
    // for toll items
    PASS("Pass on", "Holders can give it away: it moves to the next person and they lose it."),
}

enum class AwardStatus {
    // held right now
    ACTIVE,

    // was passed on to someone else (PASS insignia)
    PASSED,

    // taken away by an admin (miss click, or ...)
    REVOKED,
}

data class Insignia(
    val id: String,
    val name: String,
    val description: String,
    val imageUrl: String,
    val slackUserId: String?,
    val rules: InsigniaRules,
    val archived: Boolean,
    val createdAt: Instant,
)

data class Award(
    val id: Long,
    val insigniaId: String,
    val owner: String,
    val status: AwardStatus,
    val charges: Int,
    val parentId: Long?,
    val rootId: Long?,
    val grantedBy: String,
    val grantedAt: Instant,
    val endedAt: Instant?,
    val hidden: Boolean,
) {
    val chainRoot: Long get() = rootId ?: id
    val active: Boolean get() = status == AwardStatus.ACTIVE
}

data class AwardWithInsignia(val award: Award, val insignia: Insignia)

// a rule was broken (and we throw and exception, because we not), the message is shown to the person as it is
class InsigniaException(message: String) : RuntimeException(message)

fun fail(message: String): Nothing = throw InsigniaException(message)
