package com.fantamomo.slack.cia.insignia

import com.fantamomo.slack.cia.App
import com.fantamomo.slack.cia.data.Config
import com.fantamomo.slack.cia.manager.DatabaseManager
import com.fantamomo.slack.cia.slack.SlackProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

// the database is the ONLY source of truth
// the People profile field only shows it
// after every change the field of the people involved is rewritten from the database,
// because slack does not support just adding/removing one account (or it does and i missed it)
object ProfileSync {
    private val log = LoggerFactory.getLogger(ProfileSync::class.java)
    private val locks = ConcurrentHashMap<String, Mutex>()

    /** Which awards end up in the profile field: visible ones with a Slack account, oldest first, up to the limit. Slack sorts the field itself. */
    fun shown(awards: List<AwardWithInsignia>): List<AwardWithInsignia> =
        awards.filter { (award, insignia) -> award.active && insignia.slackUserId != null && (!award.hidden || !insignia.rules.hideable) }
            .distinctBy { it.insignia.slackUserId }
            .take(Config.PROFILE_LIMIT)

    fun request(vararg users: String) {
        for (user in users.distinct()) {
            // launched in the background, so this methode returns fast
            App.scope.launch {
                try {
                    sync(user)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.error("Could not sync the profile of {}", user, e)
                }
            }
        }
    }

    suspend fun sync(user: String) = locks.computeIfAbsent(user) { Mutex() }.withLock {
        // read inside the lock, so the last sync always writes the newest state
        val ids = shown(AwardService.of(user)).map { it.insignia.slackUserId!! }
        SlackProfile.setInsignia(user, ids)
        log.debug("Synced profile of {}: {}", user, ids)
    }

    // rewrites the field of everyone who holds something, returns how many failed
    // this is if someone changes the database directly, (btw it is NOT recommended)
    suspend fun syncAll(): Int {
        var failed = 0
        for (user in DatabaseManager.transaction { AwardRepository.owners() }) {
            try {
                sync(user)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed++
                log.error("Could not sync the profile of {}", user, e)
            }
        }
        return failed
    }
}
