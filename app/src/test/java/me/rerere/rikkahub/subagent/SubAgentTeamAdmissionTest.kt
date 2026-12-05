package me.rerere.rikkahub.subagent

import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch 4 Team: a team goes through the same caps as a lone dispatch, but members past the cap
 * wait their turn (QUEUED) instead of being rejected, and a model on this phone or the home
 * network works on one run at a time.
 */
class SubAgentTeamAdmissionTest {

    private fun run(id: String, assistant: String = "A") = SubAgentRun(
        id = id,
        parentChatId = "chat",
        parentAssistantId = assistant,
        label = id,
        task = "t",
        modelId = null,
        tools = null,
        runInBackground = true,
        timeoutSeconds = 300,
        maxTrips = 12,
        status = SubAgentStatus.PENDING,
        startedAtMs = 1L,
        teamId = "team",
    )

    /** Admits [members] in order, as the engine's coordinator does in one pass. */
    private fun admitAll(
        members: List<Pair<String, String?>>,
        cap: Int,
        already: List<SubAgentTeam.ActiveSlot> = emptyList(),
    ): Pair<List<String>, List<String>> {
        val active = already.toMutableList()
        val running = mutableListOf<String>()
        val queued = mutableListOf<String>()
        members.forEach { (id, providerKey) ->
            when (SubAgentTeam.admission(active, "A", providerKey, cap)) {
                is SubAgentTeam.Admission.Admit -> {
                    active += SubAgentTeam.ActiveSlot("A", providerKey)
                    running += id
                }
                is SubAgentTeam.Admission.Wait -> queued += id
            }
        }
        return running to queued
    }

    @Test
    fun `five tasks at cap three give three running and two queued, none rejected`() {
        val (running, queued) = admitAll((1..5).map { "m$it" to "remote" }, cap = 3)
        assertEquals(listOf("m1", "m2", "m3"), running)
        assertEquals(listOf("m4", "m5"), queued)
        val wait = SubAgentTeam.admission(List(3) { SubAgentTeam.ActiveSlot("A", "remote") }, "A", "remote", 3)
        assertEquals(SubAgentTeam.Admission.Wait("assistant_cap_reached"), wait)
    }

    @Test
    fun `a local model gets one slot, a remote one only the caps`() {
        val local = "local:abc"
        val (running, queued) = admitAll(listOf("a" to local, "b" to local, "c" to "remote"), cap = 3)
        assertEquals(listOf("a", "c"), running)
        assertEquals(listOf("b"), queued)
        assertEquals(
            SubAgentTeam.Admission.Wait("provider_busy"),
            SubAgentTeam.admission(listOf(SubAgentTeam.ActiveSlot("B", local)), "A", local, 3),
        )
        assertEquals(1, SubAgentTeam.providerSlots(local))
        assertNull(SubAgentTeam.providerSlots("remote-id"))
    }

    @Test
    fun `the global cap holds across assistants`() {
        val full = List(SubAgentDefaults.GLOBAL_CONCURRENCY_CAP) { SubAgentTeam.ActiveSlot("other-$it", null) }
        assertEquals(SubAgentTeam.Admission.Wait("global_cap_reached"), SubAgentTeam.admission(full, "A", null, 3))
    }

    @Test
    fun `the slot key marks models on the phone or the home network as local`() {
        val lan = ProviderSetting.OpenAI(name = "LM Studio", baseUrl = "http://192.168.1.10:1234/v1")
        val cloud = ProviderSetting.OpenAI(name = "DeepSeek", baseUrl = "https://api.deepseek.com/v1")
        assertTrue(SubAgentTeam.providerSlotKey(lan)!!.startsWith("local:"))
        assertEquals(cloud.id.toString(), SubAgentTeam.providerSlotKey(cloud))
        assertNull(SubAgentTeam.providerSlotKey(null))
    }

    @Test
    fun `a queued member is listed and cancellable but holds no slot until admitted`() {
        val registry = SubAgentRegistry()
        registry.addPending(run("working"))
        registry.addQueued(run("waiting"))
        assertEquals(1, registry.activeCountForAssistant("A"))
        assertEquals(1, registry.globalActiveCount())
        assertEquals(listOf("working"), registry.activeRuns().map { it.id })
        assertEquals("both are listed as not finished", 2, registry.activeInTeam("team"))
        assertEquals(2, registry.list(activeOnly = true).size)

        registry.admit("waiting")
        assertEquals(2, registry.activeCountForAssistant("A"))
        assertEquals(setOf("working", "waiting"), registry.runsOfTeam("team").map { it.id }.toSet())
    }
}
