package com.fantamomo.slack.cia.slack

import com.fantamomo.slack.cia.data.Config
import com.fantamomo.slack.cia.data.SharedData
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

// every member of the workspace, kept in memory so the web UI can suggest people by name
object Directory {
    private val log = LoggerFactory.getLogger(Directory::class.java)

    class Entry(val id: String, val name: String, val realName: String, val handle: String, val imageUrl: String?) {
        internal val keys = listOf(name, realName, handle).filter { it.isNotBlank() }.map { it.lowercase() }.distinct()
    }

    @Volatile private var entries: List<Entry> = emptyList()
    @Volatile private var byId: Map<String, Entry> = emptyMap()

    @Volatile var ready = false
        private set

    fun start(scope: CoroutineScope) = scope.launch {
        while (isActive) {
            val ok = try {
                refresh()
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error("Could not load the member list, name suggestions will not work: {}", e.message)
                false
            }
            delay(if (ok) 6.hours else 15.minutes)
        }
    }

    fun find(id: String): Entry? = byId[id]

    fun search(query: String, limit: Int, exclude: Set<String> = emptySet()): List<Entry> {
        val q = query.trim().removePrefix("@").lowercase()
        if (q.isEmpty()) return emptyList()
        return entries.asSequence()
            .filter { it.id !in exclude }
            .mapNotNull { entry -> score(entry, q)?.let { entry to it } }
            .sortedWith(compareBy({ it.second }, { it.first.name.length }, { it.first.name.lowercase() }))
            .take(limit)
            .map { it.first }
            .toList()
    }

    // everyone whose name, real name or handle is exactly [text] (ignoring case and a leading @, and now it is no longer exact)
    fun exact(text: String): List<Entry> {
        val q = text.trim().removePrefix("@").lowercase()
        if (q.isEmpty()) return emptyList()
        return entries.filter { q in it.keys }
    }

    private fun score(entry: Entry, q: String): Int? {
        var best: Int? = null
        for (key in entry.keys) {
            val s = when {
                key == q -> 0
                key.startsWith(q) -> 1
                key.split(' ', '.', '-', '_').any { it.startsWith(q) } -> 2
                q.length >= 3 && q in key -> 3
                else -> continue
            }
            if (best == null || s < best) best = s
        }
        return best
    }

    private suspend fun refresh() {
        val tokens = listOf(Config.SLACK_BOT_TOKEN, Config.SLACK_USER_TOKEN).filter { it.isNotBlank() }
        if (tokens.isEmpty()) error("neither slack.bot.token nor slack.user.token is set")
        var lastError: Exception? = null
        for (token in tokens) {
            try {
                val loaded = load(token)
                entries = loaded
                byId = loaded.associateBy { it.id }
                ready = true
                log.info("Loaded {} members for name suggestions", loaded.size)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError!!
    }

    private suspend fun load(token: String): List<Entry> {
        val result = ArrayList<Entry>()
        var cursor = ""
        do {
            val response = SharedData.client.submitForm(
                url = "https://slack.com/api/users.list",
                formParameters = parameters {
                    append("limit", "200")
                    if (cursor.isNotEmpty()) append("cursor", cursor)
                    if (Config.SLACK_TEAM_ID.isNotBlank()) append("team_id", Config.SLACK_TEAM_ID)
                },
            ) { bearerAuth(token) }
            if (response.status == HttpStatusCode.TooManyRequests) {
                delay((response.headers["Retry-After"]?.toLongOrNull() ?: 30).coerceIn(1, 300).seconds)
                continue
            }
            val json = SharedData.json.parseToJsonElement(response.bodyAsText()).jsonObject
            check(json["ok"]?.jsonPrimitive?.booleanOrNull == true) {
                "users.list: ${json.string("error")}" + json.string("needed")?.let { ", needs scope $it" }.orEmpty()
            }
            json["members"]?.jsonArray?.forEach { member -> member.jsonObject.toEntry()?.let(result::add) }
            cursor = json["response_metadata"]?.jsonObject?.string("next_cursor").orEmpty()
            delay(500.milliseconds)
        } while (cursor.isNotEmpty())
        return result
    }

    private fun JsonObject.toEntry(): Entry? {
        val id = string("id") ?: return null
        if (bool("deleted") || bool("is_bot") || id == "USLACKBOT") return null
        val profile = this["profile"]?.jsonObject ?: return null
        val handle = string("name").orEmpty()
        val realName = profile.string("real_name")?.takeIf { it.isNotBlank() } ?: string("real_name").orEmpty()
        val display = profile.string("display_name")?.takeIf { it.isNotBlank() } ?: realName.ifBlank { handle }
        return Entry(id, display, realName, handle, profile.string("image_48")?.takeIf { it.startsWith("https://") })
    }

    private fun JsonObject.bool(key: String) = this[key]?.jsonPrimitive?.booleanOrNull == true
}
