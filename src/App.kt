package com.fantamomo.slack.cia

import com.fantamomo.slack.cia.data.Config
import com.fantamomo.slack.cia.manager.DatabaseManager
import com.fantamomo.slack.cia.server.module
import com.fantamomo.slack.cia.slack.*
import com.fantamomo.slack.cia.utils.newChildScope
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import kotlinx.coroutines.*
import org.slf4j.Logger
import org.slf4j.LoggerFactory

object App {

    private val logger: Logger = LoggerFactory.getLogger(App::class.java)

    val scope = CoroutineScope(
        Dispatchers.Default +
                SupervisorJob() +
                CoroutineName("App") +
                CoroutineExceptionHandler { context, throwable ->
                    logger.error("Uncaught exception in coroutine scope ($context)", throwable)
                }
    )

    val router = SlackRouter(scope.newChildScope("slack-router"))

    suspend fun start() {
        Config.init()
        InsigniaCommand.register(router)
        AppHome.register(router)
        val job = scope.launch {
            run()
        }
        job.join()
    }

    private suspend fun run() = coroutineScope {
        val appToken = Config.SLACK_APP_TOKEN.takeIf { it.isNotBlank() }
        if (appToken == null && Config.SIGNING_SECRET.takeIf { it.isNotBlank() } == null) {
            logger.warn("Neither SLACK_APP_TOKEN nor SIGNING_SECRET is set: no Slack requests will be received")
        }

        logger.info("Starting Central Insignia Agency")
        DatabaseManager.init()
        SlackProfile.checkToken()
        Directory.start(this)

        launch { startServer() }
        if (appToken != null) {
            launch {
                SocketModeClient(appToken, router)
                    .run()
            }
        }
    }

    private suspend fun startServer() = withContext(CoroutineName("server")) {
        val server = embeddedServer(Netty, port = Config.PORT, host = Config.HOST) {
            module()
        }
        server.startSuspend(wait = true)
    }
}