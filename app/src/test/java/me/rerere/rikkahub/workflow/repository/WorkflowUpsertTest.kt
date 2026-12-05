package me.rerere.rikkahub.workflow.repository

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowAction
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import me.rerere.rikkahub.workflow.model.WorkflowJson
import me.rerere.rikkahub.workflow.model.WorkflowRunStatus
import me.rerere.rikkahub.workflow.tools.workflowUpdateTool
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The on/off switch writes only the row's column; the definition JSON kept `enabled: true`, so
 * the next edit (the editor, or workflow_update) wrote it back and the workflow came on again.
 * An edit now keeps the row's switch, and readers take the switch from the row.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WorkflowUpsertTest {

    private lateinit var db: AppDatabase
    private lateinit var repository: WorkflowRepository

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = WorkflowRepository(db.workflowDao(), db.workflowRunDao())
    }

    @After
    fun tearDown() = db.close()

    private fun definition(enabled: Boolean, name: String = "Morning", createdAtMs: Long = 100L) = WorkflowDefinition(
        id = "wf",
        name = name,
        enabled = enabled,
        trigger = TriggerSpec.Manual,
        actions = listOf(WorkflowAction(tool = "wait", args = JsonObject(emptyMap()))),
        createdAtMs = createdAtMs,
        updatedAtMs = createdAtMs,
    )

    @Test
    fun `a workflow turned off stays off after an edit`() = runBlocking<Unit> {
        repository.upsert(definition(enabled = true))
        repository.recordFire("wf", firedAtMs = 300L, status = WorkflowRunStatus.SUCCESS, durationMs = 5L, errorMessage = null)
        repository.setEnabled("wf", false)

        // The edit still carries the JSON's old `enabled: true`.
        repository.upsert(definition(enabled = true, name = "Morning briefing", createdAtMs = 999L))

        val loaded = repository.getById("wf")!!
        assertFalse("the switch he turned off stays off", loaded.entity.enabled)
        assertFalse("readers see the row's switch", loaded.definition.enabled)
        assertFalse("and the stored JSON agrees", WorkflowJson.parseStored(loaded.entity.definitionJson)!!.enabled)
        assertEquals("the edit itself lands", "Morning briefing", loaded.entity.name)
        assertEquals("creation time is kept", 100L, loaded.entity.createdAtMs)
        assertEquals("run stats are kept", 300L, loaded.entity.lastRunAtMs)
        assertTrue("no enabled workflow fires it", repository.listEnabled().isEmpty())
        assertFalse(repository.observeAll().first().single().definition.enabled)
    }

    @Test
    fun `a new workflow takes its own switch`() = runBlocking<Unit> {
        repository.upsert(definition(enabled = false))

        assertFalse(repository.getById("wf")!!.entity.enabled)
    }

    private suspend fun update(definition: WorkflowDefinition): JsonObject {
        val tool = workflowUpdateTool(repository, knownToolNamesProvider = { emptyList() })
        val request = buildJsonObject { put("definition", Json.parseToJsonElement(WorkflowJson.encode(definition))) }
        return Json.parseToJsonElement((tool.execute(request).single() as UIMessagePart.Text).text).jsonObject
    }

    @Test
    fun `workflow_update says when it left the switch alone`() = runBlocking<Unit> {
        repository.upsert(definition(enabled = true))
        repository.setEnabled("wf", false)

        // The model meant to turn it on with an edit; the reply must not let it think it did.
        val reply = update(definition(enabled = true, name = "Renamed"))
        assertEquals(Json.parseToJsonElement("false"), reply["enabled"])
        assertEquals(Json.parseToJsonElement("\"on/off unchanged; use workflow_set_enabled\""), reply["note"])

        val agreeing = update(definition(enabled = false, name = "Renamed again"))
        assertNull("no note when the request agrees with the row", agreeing["note"])
    }
}
