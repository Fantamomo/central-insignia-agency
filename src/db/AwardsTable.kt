package com.fantamomo.slack.cia.db

import com.fantamomo.slack.cia.insignia.AwardStatus
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.timestamp

// one insignia held by one person. rows are not deleted. a passed or revoked award stays with its status
object AwardsTable : Table("awards") {
    val id = long("id").autoIncrement()
    val insigniaId = varchar("insignia_id", 64).references(InsigniaTable.id)
    val owner = varchar("owner", 20).index()
    val status = enumerationByName<AwardStatus>("status", 16).default(AwardStatus.ACTIVE)

    val charges = integer("charges").default(0)

    val parentId = long("parent_id").references(id).nullable()

    val rootId = long("root_id").nullable().index()

    val grantedBy = varchar("granted_by", 20)
    val grantedAt = timestamp("granted_at")

    val endedAt = timestamp("ended_at").nullable()

    val hidden = bool("hidden").default(false)

    override val primaryKey = PrimaryKey(id)
}
