package com.fantamomo.slack.cia.db

import org.jetbrains.exposed.v1.core.Table

// user tokens of the dummy accounts which signed in through OAuth
// maybe unsecure and should be encrypted, but TODO: implement encryption
object SlackTokensTable : Table("slack_tokens") {
    val id = varchar("id", 20)
    val token = text("token")

    override val primaryKey = PrimaryKey(id)
}
