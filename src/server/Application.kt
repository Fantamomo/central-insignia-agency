package com.fantamomo.slack.cia.server

import com.fantamomo.slack.cia.web.Assets.assetRoutes
import com.fantamomo.slack.cia.web.ImageProxy.imageRoutes
import com.fantamomo.slack.cia.web.SecurityHeaders
import com.fantamomo.slack.cia.web.adminRoutes
import com.fantamomo.slack.cia.web.authRoutes
import com.fantamomo.slack.cia.web.configureSessions
import com.fantamomo.slack.cia.web.devRoutes
import com.fantamomo.slack.cia.web.profileRoutes
import com.fantamomo.slack.cia.web.peopleApi
import com.fantamomo.slack.cia.web.userRoutes
import io.ktor.server.application.*
import io.ktor.server.routing.*

fun Application.module() {
    install(SecurityHeaders)
    configureSessions()
    configureOAuth()
    configureRouting()
    routing {
        assetRoutes()
        imageRoutes()
        authRoutes()
        devRoutes()
        profileRoutes()
        peopleApi()
        userRoutes()
        adminRoutes()
    }
}
