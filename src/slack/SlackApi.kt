package com.fantamomo.slack.cia.slack

import com.fantamomo.slack.cia.data.Config
import com.fantamomo.slack.cia.data.SharedData
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

suspend fun slackApi(method: String, token: String?, vararg params: Pair<String, String>): JsonObject =
    SharedData.client.submitForm(
        url = "https://slack.com/api/$method",
        formParameters = parameters { params.forEach { (key, value) -> append(key, value) } },
    ) { if (token != null) bearerAuth(token) }.slackJson(method)

suspend fun setPhoto(token: String, imageUrl: String) {
    val image = SharedData.client.get(imageUrl)
    val type = image.contentType()
    check(image.status.isSuccess() && type?.contentType == "image") { "$imageUrl is not an image" }
    SharedData.client.submitFormWithBinaryData(
        url = "https://slack.com/api/users.setPhoto",
        formData = formData {
            append("image", image.bodyAsBytes(), Headers.build {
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
