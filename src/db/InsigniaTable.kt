package com.fantamomo.slack.cia.db

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.timestamp

// the insignia that exist
object InsigniaTable : Table("insignia") {
    val id = varchar("id", 64)
    val name = varchar("name", 80)
    val description = text("description")
    val imageUrl = text("image_url")

    val slackUserId = varchar("slack_user_id", 20).nullable().uniqueIndex()

    val rules = text("rules")

    val archived = bool("archived").default(false)
    val createdAt = timestamp("created_at")

    override val primaryKey = PrimaryKey(id)
}
