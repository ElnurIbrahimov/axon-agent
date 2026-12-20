package me.rerere.rikkahub.data.model

import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.subagent.SubAgentProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * B9b fix round 4, the request-time rule's edges ([requestHeadersOf]); the leak paths themselves run
 * end to end in CrewRequestHeadersScenarioTest.
 */
class CrewRequestHeadersTest {

    private val proxyModel = Uuid.random()
    private val cloudModel = Uuid.random()
    private val proxy = ProviderSetting.OpenAI(name = "Home proxy", models = listOf(Model(modelId = "proxy", id = proxyModel)))
    private val cloud = ProviderSetting.OpenAI(name = "Cloud", models = listOf(Model(modelId = "cloud", id = cloudModel)))

    private val key = CustomHeader("X-Proxy-Key", "proxy-key")

    private fun member(model: Uuid?, headers: List<CustomHeader> = emptyList()) =
        Assistant(name = "Scout", tags = listOf(CREW_MEMBERS_TAG_ID), chatModelId = model, customHeaders = headers)

    private fun leadOf(member: Assistant, model: Uuid?, headers: List<CustomHeader> = listOf(key)) =
        Assistant(name = "Lead", chatModelId = model, customHeaders = headers, subAgents = listOf(SubAgentProfile(name = "Scout", linkedAssistantId = member.id)))

    private fun settings(default: Uuid, vararg assistants: Assistant) =
        Settings(providers = listOf(proxy, cloud), chatModelId = default, assistants = assistants.toList())

    @Test
    fun `a lead with no model of its own counts on the app's default model as it is at the request`() {
        val scout = member(cloudModel)
        val lead = leadOf(scout, model = null)

        assertEquals("the default on the proxy: the lead is there", emptyList<CustomHeader>(), settings(proxyModel, lead, scout).requestHeadersOf(scout, cloud.id, delegated = true))
        assertEquals("the default moved to the cloud: so did the lead", listOf(key), settings(cloudModel, lead, scout).requestHeadersOf(scout, cloud.id, delegated = true))
    }

    @Test
    fun `a member's own header wins over its lead's of the same name, and an earlier lead over a later one`() {
        val mine = CustomHeader("x-proxy-key", "its-own-key")
        val scout = member(proxyModel, listOf(mine))
        val lead = leadOf(scout, proxyModel, listOf(key, CustomHeader("X-Trace", "on")))
        val copied = leadOf(scout, proxyModel, listOf(CustomHeader("X-Trace", "off"), CustomHeader("X-Region", "eu")))

        val sent = settings(proxyModel, lead, copied, scout).requestHeadersOf(scout, proxy.id, delegated = true)

        assertEquals(listOf(mine, CustomHeader("X-Trace", "on"), CustomHeader("X-Region", "eu")), sent)
    }

    @Test
    fun `an ordinary chat sends the assistant's own headers on any provider, a delegated run only on its own`() {
        val lead = Assistant(name = "Lead", chatModelId = proxyModel, customHeaders = listOf(key))
        val s = settings(proxyModel, lead)

        assertSame(lead.customHeaders, s.requestHeadersOf(lead, cloud.id, delegated = false))
        assertSame(lead.customHeaders, s.requestHeadersOf(lead, proxy.id, delegated = true))
        assertEquals(emptyList<CustomHeader>(), s.requestHeadersOf(lead, cloud.id, delegated = true))
    }
}
