package com.fantamomo.slack.cia.slack

import com.fantamomo.slack.cia.data.Config
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

// reads and writes Slack profiles with the admin user token (`slack.user.token`)
object SlackProfile {
    private val log = LoggerFactory.getLogger(SlackProfile::class.java)

    suspend fun checkToken() {
        try {
            val missing = setOf("users.profile:read", "users.profile:write") - adminTokenScopes()
            if (missing.isEmpty()) log.info("slack.user.token can write the insignia profile field")
            else log.error("Profiles will NOT be updated: slack.user.token is missing {}", missing)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error("Profiles will NOT be updated: {}", e.message)
        }
        if (Config.USER_PROFILE_FIELD_ID.isBlank()) log.error("Profiles will NOT be updated: user.profile.field.id is not set")
    }

    suspend fun setInsignia(user: String, insigniaAccounts: List<String>) {
        check(Config.USER_PROFILE_FIELD_ID.isNotBlank()) { "user.profile.field.id is not configured" }
        val profile = buildJsonObject {
            putJsonObject("fields") {
                putJsonObject(Config.USER_PROFILE_FIELD_ID) {
                    put("value", insigniaAccounts.joinToString(","))
                    put("alt", "")
                }
            }
        }
        slackApi("users.profile.set", adminToken(), "user" to user, "profile" to profile.toString())
    }

    data class Person(val id: String, val name: String, val imageUrl: String?)

    private class Cached(val person: Person, val at: Instant)

    private val cache = ConcurrentHashMap<String, Cached>()

    suspend fun person(id: String): Person {
        DevPeople.person(id)?.let { return it }
        cache[id]?.takeIf { Clock.System.now() - it.at < 6.hours }?.let { return it.person }
        val person = try {
            val profile = slackApi("users.profile.get", adminToken(), "user" to id).getValue("profile").jsonObject
            Person(
                id = id,
                name = profile.string("display_name")?.takeIf { it.isNotBlank() } ?: profile.string("real_name") ?: id,
                imageUrl = profile.string("image_72"),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.debug("Could not look up {}: {}", id, e.message)
            return Person(id, id, null)
        }
        cache[id] = Cached(person, Clock.System.now())
        return person
    }

    /**
     * What the profile panel shows. Deliberately without email address and phone number: those are never read.
     * [timeZone] is an IANA id like Europe/Vienna.
     */
    data class Details(
        val id: String,
        val name: String,
        val realName: String?,
        val handle: String?,
        val title: String?,
        val pronouns: String?,
        val statusText: String?,
        val statusEmoji: String?,
        val imageUrl: String?,
        val bigImageUrl: String?,
        val timeZone: String?,
        val timeZoneLabel: String?,
        val deactivated: Boolean,
    )

    private class CachedDetails(val details: Details, val at: Instant)

    private val detailsCache = ConcurrentHashMap<String, CachedDetails>()

    /** The profile of [id], or null if there is no such member. */
    suspend fun details(id: String): Details? {
        DevPeople.details(id)?.let { return it }
        detailsCache[id]?.takeIf { Clock.System.now() - it.at < 10.minutes }?.let { return it.details }
        val profile = try {
            slackApi("users.profile.get", adminToken(), "user" to id).getValue("profile").jsonObject
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.debug("Could not look up {}: {}", id, e.message)
            return null
        }
        // users.info has the time zone; it needs users:read, which the bot token has for the member list
        val user = try {
            val token = Config.SLACK_BOT_TOKEN.ifBlank { adminToken() }
            slackApi("users.info", token, "user" to id)["user"]?.jsonObject
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.debug("users.info {} failed: {}", id, e.message)
            null
        }
        fun JsonObject.text(key: String) = string(key)?.trim()?.takeIf { it.isNotEmpty() }
        val realName = profile.text("real_name")
        val details = Details(
            id = id,
            name = profile.text("display_name") ?: realName ?: id,
            realName = realName,
            handle = user?.text("name"),
            title = profile.text("title"),
            pronouns = profile.text("pronouns"),
            statusText = profile.text("status_text"),
            statusEmoji = profile.text("status_emoji"),
            imageUrl = profile.text("image_72")?.takeIf { it.startsWith("https://") },
            bigImageUrl = (profile.text("image_512") ?: profile.text("image_192"))?.takeIf { it.startsWith("https://") },
            timeZone = user?.text("tz"),
            timeZoneLabel = user?.text("tz_label"),
            deactivated = user?.get("deleted")?.jsonPrimitive?.booleanOrNull == true,
        )
        detailsCache[id] = CachedDetails(details, Clock.System.now())
        return details
    }

    private val lookups = Semaphore(8)

    suspend fun people(ids: Collection<String>): Map<String, Person> = coroutineScope {
        ids.distinct().map { id -> async { lookups.withPermit { id to person(id) } } }.awaitAll().toMap()
    }

    suspend fun exists(id: String): Boolean = DevPeople.details(id) != null || try {
        slackApi("users.profile.get", adminToken(), "user" to id)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: IllegalStateException) {
        false
    }

    private fun adminToken() = Config.SLACK_USER_TOKEN.ifBlank { error("slack.user.token is not configured") }
}
