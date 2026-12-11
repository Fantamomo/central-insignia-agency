package com.fantamomo.slack.cia.insignia

import com.fantamomo.slack.cia.data.SharedData
import com.fantamomo.slack.cia.db.AwardsTable
import com.fantamomo.slack.cia.db.InsigniaTable
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.update
import kotlin.time.Clock

// Database access.
// Every function has to be called inside `DatabaseManager.transaction { }`, if not it will throw,
object InsigniaRepository {

    suspend fun all(includeArchived: Boolean = true): List<Insignia> =
        InsigniaTable.selectAll()
            .apply { if (!includeArchived) where { InsigniaTable.archived eq false } }
            .orderBy(InsigniaTable.createdAt to SortOrder.ASC)
            .map { it.toInsignia() }
            .toList()

    suspend fun find(id: String): Insignia? =
        InsigniaTable.selectAll()
            .where { InsigniaTable.id eq id }
            .firstOrNull()
            ?.toInsignia()

    suspend fun findBySlackUser(slackUserId: String): Insignia? =
        InsigniaTable.selectAll()
            .where { InsigniaTable.slackUserId eq slackUserId }
            .firstOrNull()
            ?.toInsignia()

    suspend fun byIds(ids: Collection<String>): Map<String, Insignia> =
        if (ids.isEmpty()) emptyMap()
        else InsigniaTable.selectAll()
            .where { InsigniaTable.id inList ids }
            .map { it.toInsignia() }
            .toList()
            .associateBy { it.id }

    suspend fun insert(id: String, name: String, description: String, imageUrl: String, rules: InsigniaRules) {
        InsigniaTable.insert {
            it[InsigniaTable.id] = id
            it[InsigniaTable.name] = name
            it[InsigniaTable.description] = description
            it[InsigniaTable.imageUrl] = imageUrl
            it[InsigniaTable.rules] = SharedData.json.encodeToString(rules)
            it[createdAt] = Clock.System.now()
        }
    }

    suspend fun update(
        id: String,
        name: String,
        description: String,
        imageUrl: String,
        rules: InsigniaRules,
        archived: Boolean,
    ) {
        InsigniaTable.update({ InsigniaTable.id eq id }) {
            it[InsigniaTable.name] = name
            it[InsigniaTable.description] = description
            it[InsigniaTable.imageUrl] = imageUrl
            it[InsigniaTable.rules] = SharedData.json.encodeToString(rules)
            it[InsigniaTable.archived] = archived
        }
    }

    suspend fun linkSlackUser(id: String, slackUserId: String?) {
        InsigniaTable.update({ InsigniaTable.id eq id }) {
            it[InsigniaTable.slackUserId] = slackUserId
        }
    }

    suspend fun delete(id: String) {
        InsigniaTable.deleteWhere { InsigniaTable.id eq id }
    }

    private fun ResultRow.toInsignia() = Insignia(
        id = this[InsigniaTable.id],
        name = this[InsigniaTable.name],
        description = this[InsigniaTable.description],
        imageUrl = this[InsigniaTable.imageUrl],
        slackUserId = this[InsigniaTable.slackUserId],
        rules = SharedData.json.decodeFromString(this[InsigniaTable.rules]),
        archived = this[InsigniaTable.archived],
        createdAt = this[InsigniaTable.createdAt],
    )
}

object AwardRepository {

    suspend fun find(id: Long, lock: Boolean = false): Award? =
        AwardsTable.selectAll()
            .where { AwardsTable.id eq id }
            .apply { if (lock) forUpdate(ForUpdateOption.ForUpdate) }
            .firstOrNull()
            ?.toAward()

    // awards of a person, oldest first
    suspend fun ofOwner(owner: String, activeOnly: Boolean = true, lock: Boolean = false): List<Award> =
        AwardsTable.selectAll()
            .where {
                (AwardsTable.owner eq owner) and
                        (if (activeOnly) AwardsTable.status eq AwardStatus.ACTIVE else Op.TRUE)
            }
            .apply { if (lock) forUpdate(ForUpdateOption.ForUpdate) }
            .orderBy(AwardsTable.id to SortOrder.ASC)
            .map { it.toAward() }
            .toList()

    suspend fun holds(owner: String, insigniaId: String): Boolean =
        AwardsTable.select(AwardsTable.id)
            .where {
                (AwardsTable.owner eq owner) and (AwardsTable.insigniaId eq insigniaId) and
                        (AwardsTable.status eq AwardStatus.ACTIVE)
            }
            .firstOrNull() != null

    // every award of a chain, ordered by id (so parents come before their children)
    suspend fun chain(rootId: Long): List<Award> =
        AwardsTable.selectAll()
            .where { (AwardsTable.id eq rootId) or (AwardsTable.rootId eq rootId) }
            .orderBy(AwardsTable.id to SortOrder.ASC)
            .map { it.toAward() }
            .toList()

    suspend fun ofInsignia(insigniaId: String, activeOnly: Boolean = true): List<Award> =
        AwardsTable.selectAll()
            .where {
                (AwardsTable.insigniaId eq insigniaId) and
                        (if (activeOnly) AwardsTable.status eq AwardStatus.ACTIVE else Op.TRUE)
            }
            .orderBy(AwardsTable.grantedAt to SortOrder.ASC)
            .map { it.toAward() }
            .toList()

    /** Active awards per insignia. */
    suspend fun activeCounts(): Map<String, Int> {
        val count = AwardsTable.id.count()
        return AwardsTable.select(AwardsTable.insigniaId, count)
            .where { AwardsTable.status eq AwardStatus.ACTIVE }
            .groupBy(AwardsTable.insigniaId)
            .map { it[AwardsTable.insigniaId] to it[count].toInt() }
            .toList()
            .toMap()
    }

    // whether the insignia was ever awarded, in any status
    suspend fun everAwarded(insigniaId: String): Boolean =
        AwardsTable.select(AwardsTable.id)
            .where { AwardsTable.insigniaId eq insigniaId }
            .limit(1)
            .firstOrNull() != null

    suspend fun recent(limit: Int): List<Award> =
        AwardsTable.selectAll()
            .orderBy(AwardsTable.id to SortOrder.DESC)
            .limit(limit)
            .map { it.toAward() }
            .toList()

    // everyone who holds at least one active award
    suspend fun owners(): List<String> =
        AwardsTable.select(AwardsTable.owner)
            .where { AwardsTable.status eq AwardStatus.ACTIVE }
            .withDistinct()
            .map { it[AwardsTable.owner] }
            .toList()

    suspend fun insert(
        insigniaId: String,
        owner: String,
        charges: Int,
        parent: Award?,
        grantedBy: String,
    ): Long =
        AwardsTable.insert {
            it[AwardsTable.insigniaId] = insigniaId
            it[AwardsTable.owner] = owner
            it[AwardsTable.charges] = charges
            it[parentId] = parent?.id
            it[rootId] = parent?.chainRoot
            it[AwardsTable.grantedBy] = grantedBy
            it[grantedAt] = Clock.System.now()
        }[AwardsTable.id]

    suspend fun setCharges(id: Long, charges: Int) {
        AwardsTable.update({ AwardsTable.id eq id }) {
            it[AwardsTable.charges] = charges
        }
    }

    suspend fun end(id: Long, status: AwardStatus) {
        AwardsTable.update({ AwardsTable.id eq id }) {
            it[AwardsTable.status] = status
            it[endedAt] = Clock.System.now()
        }
    }

    suspend fun restore(id: Long) {
        AwardsTable.update({ AwardsTable.id eq id }) {
            it[status] = AwardStatus.ACTIVE
            it[endedAt] = null
        }
    }

    suspend fun setHidden(id: Long, hidden: Boolean) {
        AwardsTable.update({ AwardsTable.id eq id }) { it[AwardsTable.hidden] = hidden }
    }

    private fun ResultRow.toAward() = Award(
        id = this[AwardsTable.id],
        insigniaId = this[AwardsTable.insigniaId],
        owner = this[AwardsTable.owner],
        status = this[AwardsTable.status],
        charges = this[AwardsTable.charges],
        parentId = this[AwardsTable.parentId],
        rootId = this[AwardsTable.rootId],
        grantedBy = this[AwardsTable.grantedBy],
        grantedAt = this[AwardsTable.grantedAt],
        endedAt = this[AwardsTable.endedAt],
        hidden = this[AwardsTable.hidden],
    )
}
