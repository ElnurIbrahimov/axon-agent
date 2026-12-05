package me.rerere.rikkahub.costguards

import me.rerere.rikkahub.costguards.TokenBudgetTracker.BudgetStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BudgetAlertStateStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `set and read back, survives reinit`() {
        val file = folder.newFile("budget_alerts.json")
        BudgetAlertStateStore.init(file)
        BudgetAlertStateStore.set("conv-1", BudgetStatus.WARN)

        assertEquals(BudgetStatus.WARN, BudgetAlertStateStore.lastAnnounced("conv-1"))

        // Simulate a process restart: re-init from the same file.
        BudgetAlertStateStore.init(file)
        assertEquals(BudgetStatus.WARN, BudgetAlertStateStore.lastAnnounced("conv-1"))
    }

    @Test
    fun `clear removes the entry and persists`() {
        val file = folder.newFile("budget_alerts.json")
        BudgetAlertStateStore.init(file)
        BudgetAlertStateStore.set("conv-1", BudgetStatus.OVER_HARD)
        BudgetAlertStateStore.clear("conv-1")

        assertNull(BudgetAlertStateStore.lastAnnounced("conv-1"))
        BudgetAlertStateStore.init(file)
        assertNull(BudgetAlertStateStore.lastAnnounced("conv-1"))
    }

    @Test
    fun `corrupt file boots empty instead of crashing`() {
        val file = folder.newFile("budget_alerts.json")
        file.writeText("{not json", Charsets.UTF_8)
        BudgetAlertStateStore.init(file)

        assertNull(BudgetAlertStateStore.lastAnnounced("anything"))
        BudgetAlertStateStore.set("conv-1", BudgetStatus.WARN)
        assertEquals(BudgetStatus.WARN, BudgetAlertStateStore.lastAnnounced("conv-1"))
    }

    @Test
    fun `unknown level name decodes to null`() {
        val file = folder.newFile("budget_alerts.json")
        BudgetAlertStateStore.init(file)
        file.writeText("""{"conv-1":"SOMETHING_ELSE"}""", Charsets.UTF_8)
        BudgetAlertStateStore.init(file)

        assertNull(BudgetAlertStateStore.lastAnnounced("conv-1"))
    }
}
