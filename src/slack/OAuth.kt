package com.fantamomo.slack.cia.slack

import com.fantamomo.slack.cia.data.Config
import com.fantamomo.slack.cia.db.SlackTokensTable
import com.fantamomo.slack.cia.manager.DatabaseManager
import io.ktor.http.*
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.serialization.json.jsonObject
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.upsert
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

object OAuth {
    private val redirectUri get() = Config.PUBLIC_URL.trimEnd('/') + "/slack/oauth/callback"

    private class Pending(val created: Instant, val onSignIn: suspend (userId: String, token: String) -> String)

    // sign-in links work for an hour; older ones are dropped whenever a new one is made
    private val pending = ConcurrentHashMap<String, Pending>()

    fun link(onSignIn: suspend (userId: String, token: String) -> String): String {
        check(listOf(Config.SLACK_CLIENT_ID, Config.SLACK_CLIENT_SECRET, Config.PUBLIC_URL).none { it.isBlank() }) {
            "slack.client.id, slack.client.secret and public.url have to be configured"
        }
        val now = Clock.System.now()
        pending.entries.removeIf { now - it.value.created > 1.hours }
        val state = UUID.randomUUID().toString()
        pending[state] = Pending(now, onSignIn)
        return URLBuilder("https://slack.com/oauth/v2/authorize").apply {
            parameters.append("client_id", Config.SLACK_CLIENT_ID)
            parameters.append("user_scope", "users.profile:read,users.profile:write")
            parameters.append("redirect_uri", redirectUri)
            parameters.append("state", state)
        }.buildString()
    }

    suspend fun callback(code: String?, state: String?): String {
        val onSignIn = state?.let { pending[it] }?.takeIf { Clock.System.now() - it.created <= 1.hours }?.onSignIn
            ?: error("This link is not valid anymore")
        val response = slackApi(
            "oauth.v2.access", null,
            "client_id" to Config.SLACK_CLIENT_ID,
            "client_secret" to Config.SLACK_CLIENT_SECRET,
            "code" to (code ?: error("Sign in was cancelled")),
            "redirect_uri" to redirectUri,
        )
        val user = response.getValue("authed_user").jsonObject
        val result = onSignIn(user.string("id")!!, user.string("access_token")!!)
        pending.remove(state)
        return result
    }

    suspend fun saveToken(userId: String, token: String) = DatabaseManager.transaction {
        SlackTokensTable.upsert {
            it[id] = userId
            it[SlackTokensTable.token] = token
        }
        Unit
    }

    suspend fun token(userId: String): String? = DatabaseManager.transaction {
        SlackTokensTable.selectAll().where { SlackTokensTable.id eq userId }.firstOrNull()?.get(SlackTokensTable.token)
    }
}
