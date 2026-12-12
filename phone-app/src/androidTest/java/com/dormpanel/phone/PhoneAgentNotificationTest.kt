package com.dormpanel.phone

import android.app.NotificationManager
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.agent.core.AgentEndpoint
import com.dormpanel.agent.core.AgentPairing
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class PhoneAgentNotificationTest {
    @Test
    fun persistedAuthoritativeCandidateIsDeliveredWithoutAnUpdateSubscriber(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val address = args.getString("agentUrl")
        assumeTrue("A live isolated Bridge is required", address != null)
        val endpoint = AgentEndpoint("notification-" + UUID.randomUUID(), checkNotNull(address),
            checkNotNull(args.getString("agentSha256")), checkNotNull(args.getString("agentHostId")))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.getSystemService(NotificationManager::class.java)
        assertTrue("Grant the isolated test package permission to post notifications", manager.areNotificationsEnabled())
        val owner = PhoneAgents(context)
        val repository = owner.repository
        val presentation = owner.presentation
        val previous = presentation.enabled
        val quiet = presentation.quiet
        val credential = AgentPairing.pair(endpoint, checkNotNull(args.getString("agentPairCode")), "phone-notification-test")
        withContext(Dispatchers.IO) { owner.credentials.write(endpoint.endpointId, credential) }
        try {
            repository.enable(endpoint)
            withTimeout(20_000) { repository.hosts.first { it[endpoint.endpointId]?.current == true } }
            println("PHONE_NOTIFICATION_SOURCE_READY")
            val alert = withTimeout(45_000) {
                repository.hosts.first { !it[endpoint.endpointId]?.notificationCandidates().isNullOrEmpty() }
            }.getValue(endpoint.endpointId).notificationCandidates().first()
            val tag = endpoint.endpointId + "|" + alert.id
            assertTrue(manager.activeNotifications.none { it.tag == tag })
            repository.disableAndJoin(endpoint.endpointId)
            repository.enable(endpoint)
            withTimeout(20_000) {
                repository.hosts.first { snapshot ->
                    snapshot[endpoint.endpointId]?.notificationCandidates()?.any { it.id == alert.id } == true
                }
            }
            withContext(Dispatchers.Main) {
                presentation.enabled = true
                presentation.quiet = false
                presentation.start()
            }
            withTimeout(15_000) {
                while (manager.activeNotifications.none { it.tag == tag }) delay(100)
                repository.hosts.first { it[endpoint.endpointId]?.snapshot?.pendingNotifications?.containsKey(alert.id) == false }
            }
            withContext(Dispatchers.Main) { presentation.quiet = true }
            println("PHONE_NOTIFICATION_QUIET_READY")
            val suppressed = withTimeout(45_000) {
                repository.hosts.first { state ->
                    state[endpoint.endpointId]?.snapshot?.alerts?.values?.any { it.id != alert.id } == true
                }
            }.getValue(endpoint.endpointId).snapshot!!.alerts.values.first { it.id != alert.id }
            withTimeout(15_000) {
                repository.hosts.first {
                    it[endpoint.endpointId]?.snapshot?.pendingNotifications?.containsKey(suppressed.id) == false
                }
            }
            assertTrue(manager.activeNotifications.none { it.tag == endpoint.endpointId + "|" + suppressed.id })
        } finally {
            repository.disableAndJoin(endpoint.endpointId)
            withContext(Dispatchers.Main) {
                presentation.stop()
                presentation.remove(endpoint.endpointId)
                presentation.enabled = previous
                presentation.quiet = quiet
            }
            withContext(Dispatchers.IO) {
                owner.credentials.write(endpoint.endpointId, null)
                owner.cache.removeEndpoint(endpoint.endpointId)
            }
            repository.close()
        }
    }
}
