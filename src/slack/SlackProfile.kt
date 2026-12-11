package com.fantamomo.slack.cia.slack

import com.fantamomo.slack.cia.data.Config
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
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

    private val lookups = Semaphore(8)

    suspend fun people(ids: Collection<String>): Map<String, Person> = coroutineScope {
        ids.distinct().map { id -> async { lookups.withPermit { id to person(id) } } }.awaitAll().toMap()
    }

    suspend fun exists(id: String): Boolean = try {
        slackApi("users.profile.get", adminToken(), "user" to id)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: IllegalStateException) {
        false
    }

    private fun adminToken() = Config.SLACK_USER_TOKEN.ifBlank { error("slack.user.token is not configured") }
}
