package me.rerere.rikkahub.data.ai.research

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** improve-10 M49 - the live research progress bus behind the running chat card. */
class ResearchProgressBusTest {

    @Test
    fun `report and clear round-trip per conversation`() {
        ResearchProgressBus.report("conv-1", "decomposing", 1_000L)
        ResearchProgressBus.report("conv-1", "reading 4 sources", 1_000L)
        ResearchProgressBus.report("conv-2", "synthesizing", 2_000L)

        val entries = ResearchProgressBus.entries.value
        assertEquals("reading 4 sources", entries["conv-1"]?.stage)
        assertEquals(1_000L, entries["conv-1"]?.startedAtMs)
        assertEquals("synthesizing", entries["conv-2"]?.stage)

        ResearchProgressBus.clear("conv-1")
        assertNull(ResearchProgressBus.entries.value["conv-1"])
        assertEquals("synthesizing", ResearchProgressBus.entries.value["conv-2"]?.stage)
        ResearchProgressBus.clear("conv-2")
        assertNull(ResearchProgressBus.entries.value["conv-2"])
    }
}
