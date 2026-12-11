package com.fantamomo.slack.cia.slack

import com.fantamomo.slack.cia.data.Config
import com.fantamomo.slack.cia.data.SharedData
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory

object DummyAccounts {
    private val log = LoggerFactory.getLogger(DummyAccounts::class.java)

    // createAsAdmin, no we dont create a new admin user, we just create a new user with our admin rights
    suspend fun createAsAdmin(name: String, description: String, imageUrl: String): String {
        check('@' in Config.DUMMY_EMAIL) { "dummy.email is not configured" }

        val userName = "cia-" + name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(17)
        val email = Config.DUMMY_EMAIL.replace("@", "+$userName@")

        val body = buildJsonObject {
            putJsonArray("schemas") { add("urn:ietf:params:scim:schemas:core:2.0:User") }
            put("userName", userName)
            put("displayName", name)
            putJsonObject("name") {
                put("givenName", name.substringBefore(' '))
                put("familyName", name.substringAfter(' ', ""))
            }
            put("title", description)
            putJsonArray("emails") {
                addJsonObject {
                    put("value", email)
                    put("primary", true)
                }
            }
            putJsonArray("photos") {
                addJsonObject {
                    put("value", imageUrl)
                    put("type", "photo")
                }
            }
        }

        val response = SharedData.client.post("https://api.slack.com/scim/v2/Users") {
            bearerAuth(Config.SLACK_USER_TOKEN)
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        val text = response.bodyAsText()
        check(response.status.isSuccess()) { "SCIM ${response.status}: $text" }
        val userId = checkNotNull(SharedData.json.parseToJsonElement(text).jsonObject.string("id")) { "SCIM: no id in $text" }

        if (Config.SLACK_TEAM_ID.isNotBlank()) {
            try {
                slackApi("admin.users.assign", Config.SLACK_USER_TOKEN, "team_id" to Config.SLACK_TEAM_ID, "user_id" to userId)
            } catch (e: IllegalStateException) {
                // it may already be in the workspace
                if (e.message?.contains("user_already_team_member") != true) {
                    error("Account $userId was created, but could not be added to the workspace: ${e.message}")
                }
            }
        }
        return userId
    }

    @Volatile private var titleWorks = true
    @Volatile private var displayNameWorks = true

    suspend fun applyWithToken(userId: String, token: String, name: String, description: String, imageUrl: String): String? {
        setPhoto(token, imageUrl)
        slackApi("users.profile.set", token, "profile" to buildJsonObject { put("real_name", name) }.toString())

        var titleSet = false
        if (titleWorks) {
            slackApi("users.profile.set", token, "profile" to buildJsonObject { put("title", description) }.toString())
            // slack answers ok even when it ignored the title, so read it back
            titleSet = currentTitle(userId, token) == description
            if (!titleSet) {
                titleWorks = false
                log.error("Slack ignored the title of {}, probably managed through SCIM. Not trying again until restart.", userId)
            }
        }

        var displayNameSet = false
        if (displayNameWorks) {
            try {
                slackApi("users.profile.set", token, "profile" to buildJsonObject { put("display_name", name) }.toString())
                displayNameSet = true
            } catch (e: IllegalStateException) {
                if (e is CancellationException) {
                    currentCoroutineContext().ensureActive()
                }
                displayNameWorks = false
                log.error("Could not set the display name of {} ({}). Not trying again until restart.", userId, e.message)
            }
        }
        if (titleSet && displayNameSet) return null

        val missing = buildJsonObject {
            if (!titleSet) put("title", description)
            if (!displayNameSet) put("displayName", name)
        }
        if (!hasAdminScope()) {
            log.error("Can not set {} of {} through SCIM either: slack.user.token has no admin scope", missing.keys, userId)
            return "Could not set ${missing.keys.joinToString(" and ")}: the org manages them through SCIM, which needs the `admin` scope on slack.user.token."
        }
        try {
            scimPatch(userId, missing)
        } catch (e: IllegalStateException) {
            if (e is CancellationException) {
                currentCoroutineContext().ensureActive()
            }
            log.error("Could not set {} of {} through SCIM", missing.keys, userId, e)
            return "Could not set ${missing.keys.joinToString(" and ")}: ${e.message}"
        }
        return null
    }

    private suspend fun currentTitle(userId: String, token: String): String? =
        slackApi("users.profile.get", token, "user" to userId).getValue("profile").jsonObject.string("title")

    suspend fun editAsAdmin(userId: String, name: String, description: String, imageUrl: String) {
        scimPatch(userId, buildJsonObject {
            put("displayName", name)
            putJsonObject("name") {
                put("givenName", name.substringBefore(' '))
                put("familyName", name.substringAfter(' ', ""))
            }
            put("title", description)
            putJsonArray("photos") {
                addJsonObject {
                    put("value", imageUrl)
                    put("type", "photo")
                }
            }
        })
    }

    private suspend fun scimPatch(userId: String, attributes: JsonObject) {
        val body = buildJsonObject {
            putJsonArray("schemas") { add("urn:scim:schemas:core:1.0") }
            attributes.forEach { (key, value) -> put(key, value) }
        }
        val response = SharedData.client.patch("https://api.slack.com/scim/v1/Users/$userId") {
            bearerAuth(Config.SLACK_USER_TOKEN)
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        check(response.status.isSuccess()) { "SCIM ${response.status}: ${response.bodyAsText()}" }
    }
}
