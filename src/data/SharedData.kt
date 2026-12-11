package com.fantamomo.slack.cia.data

import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import kotlinx.serialization.json.Json

object SharedData {
    val client = HttpClient(OkHttp) {
        engine {
            config {
                followRedirects(true)
            }
        }
    }

    val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }
}