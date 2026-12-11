package com.fantamomo.slack.cia.slack

import com.fantamomo.slack.cia.data.Config
import com.fantamomo.slack.cia.data.SharedData
import com.fantamomo.slack.cia.web.ImageProxy
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A local test server (dev.login) must never change the real workspace: it only reads. Profile writes and messages
 * are skipped as if they worked, so the web UI can be tried out; anything else that writes is refused.
 */
private val READ_ONLY = setOf("users.profile.get", "users.info", "users.list", "auth.test", "openid.connect.token", "apps.connections.open")
private val SKIPPED_IN_DEV = setOf("users.profile.set", "chat.postMessage", "chat.postEphemeral", "views.publish", "views.open")
private val devLog = org.slf4j.LoggerFactory.getLogger("com.fantamomo.slack.cia.slack.DevMode")

private fun refuseInDev(method: String): JsonObject? {
    if (!Config.DEV_LOGIN || method in READ_ONLY) return null
    if (method in SKIPPED_IN_DEV) {
        devLog.info("dev.login: not sending {} to Slack", method)
        return JsonObject(mapOf("ok" to kotlinx.serialization.json.JsonPrimitive(true)))
    }
    error("dev.login: $method is not sent to Slack on a test server")
}

suspend fun slackApi(method: String, token: String?, vararg params: Pair<String, String>): JsonObject =
    refuseInDev(method) ?: SharedData.client.submitForm(
        url = "https://slack.com/api/$method",
        formParameters = parameters { params.forEach { (key, value) -> append(key, value) } },
    ) { if (token != null) bearerAuth(token) }.slackJson(method)

suspend fun setPhoto(token: String, imageUrl: String) {
    refuseInDev("users.setPhoto")
    // the same checks as for the website: public https hosts only, and only real pictures
    val image = try {
        ImageProxy.fetch(imageUrl)
    } catch (e: ImageProxy.ImageException) {
        error("$imageUrl is not a usable image: ${e.message}")
    }
    val type = image.type
    SharedData.client.submitFormWithBinaryData(
        url = "https://slack.com/api/users.setPhoto",
        formData = formData {
            append("image", image.bytes, Headers.build {
                append(HttpHeaders.ContentType, type.toString())
                append(HttpHeaders.ContentDisposition, "filename=\"image.${type.contentSubtype}\"")
            })
        },
    ) { bearerAuth(token) }.slackJson("users.setPhoto")
}

suspend fun adminTokenScopes(): Set<String> {
    if (Config.SLACK_USER_TOKEN.isBlank()) return emptySet()
    val response = SharedData.client.post("https://slack.com/api/auth.test") { bearerAuth(Config.SLACK_USER_TOKEN) }
    response.slackJson("auth.test (slack.user.token)")
    return response.headers["x-oauth-scopes"].orEmpty().split(",").map { it.trim() }.toSet()
}

suspend fun hasAdminScope(): Boolean = "admin" in adminTokenScopes()

private suspend fun HttpResponse.slackJson(method: String): JsonObject {
    val json = SharedData.json.parseToJsonElement(bodyAsText()).jsonObject
    check(json["ok"]?.jsonPrimitive?.boolean == true) { "$method: ${json.string("error")}" + json.string("needed")?.let { ", needs scope $it" }.orEmpty() }
    return json
}
