package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.service.CronJobScheduler
import me.rerere.rikkahub.testsupport.TestWorkManager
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
import kotlin.uuid.Uuid

/** schedule_job and edit_job declare the options they really take, and his Telegram chat gets its answers there. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScheduleJobSchemaTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: AppDatabase
    private lateinit var repo: ScheduledJobRepository

    @Before
    fun setUp() {
        TestWorkManager.init(context)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        repo = ScheduledJobRepository(db.scheduledJobDao(), db.pinnedGrantDao())
    }

    @After
    fun tearDown() {
        db.close()
        TestWorkManager.shutdown(context)
    }

    private fun schedule(invocationContext: ToolInvocationContext? = null) = scheduleJobTool(
        repo,
        CronJobScheduler(context, repo),
        currentAssistantId = { "a1" },
        knownToolNamesProvider = { emptyList() },
        invocationContext = invocationContext,
    )

    private fun Tool.properties(): JsonObject = (parameters() as InputSchema.Obj).properties

    private fun JsonObject.enumOf(name: String): List<String> =
        (getValue(name).jsonObject.getValue("enum") as JsonArray).map { it.jsonPrimitive.content }

    @Test
    fun scheduleJobDeclaresAskPolicyAndDeliverTo() {
        val props = schedule().properties()
        assertEquals(listOf("ask", "deny"), props.enumOf("ask_policy"))
        assertEquals(listOf("app", "telegram"), props.enumOf("deliver_to"))

        val description = schedule().description
        assertFalse("its example needs a read pin, not 'just schedule it'", description.contains("summarize last hour of notifications"))
        assertTrue(description, description.contains("deliver_to"))

        val stored = runBlocking {
            val reply = execTool(
                schedule(),
                """{"name":"n","mode":"llm","prompt":"p","schedule_type":"cron","cron_expression":"@daily","ask_policy":"ask","deliver_to":"telegram"}""",
            )
            val id = Json.parseToJsonElement(reply).jsonObject.getValue("job").jsonObject.getValue("id").jsonPrimitive.content
            repo.getById(id)!!
        }
        assertEquals("ask", stored.askPolicy)
        assertEquals("telegram", stored.deliverTo)
    }

    @Test
    fun telegramCallerDefaultsDeliverToTelegram() {
        val telegramChat = Uuid.random()
        HeadlessConversations.markOwnerChannel(telegramChat)
        try {
            val fromTelegram = ToolInvocationContext(
                callerAssistantId = "a1",
                callerConversationId = telegramChat.toString(),
                isHeadless = true,
                isOwnerChannel = true,
            )
            val args = """{"name":"n","mode":"llm","prompt":"p","schedule_type":"cron","cron_expression":"@daily"}"""
            val jobs = runBlocking {
                execTool(schedule(fromTelegram), args)
                execTool(schedule(ToolInvocationContext(callerAssistantId = "a1")), args)
                execTool(schedule(fromTelegram), args.replace("}", ""","deliver_to":"app"}"""))
                repo.getAll()
            }
            assertEquals(listOf("telegram", null, null), jobs.sortedBy { it.createdAtMs }.map { it.deliverTo })
        } finally {
            HeadlessConversations.unmark(telegramChat)
        }
    }

    @Test
    fun telegramTextsNoLongerPromiseFullToolAccess() {
        val card = me.rerere.rikkahub.service.planApprovalCard("schedule_job", """{"name":"n","prompt":"p"}""").html
        assertFalse(card, card.contains("full tool access"))
        assertTrue(card, card.contains("pin"))
        assertEquals(
            "For a job that should reach him here, create it with deliver_to='telegram'; the app sends the job's answer to this chat. " +
                "Never call telegram_send_message inside a job.",
            me.rerere.rikkahub.service.TELEGRAM_JOB_DELIVERY_RULE,
        )
    }

    @Test
    fun editJobDeclaresAskPolicyAndActions() {
        val props = editJobTool(repo, CronJobScheduler(context, repo)).properties()
        assertEquals(listOf("ask", "deny"), props.enumOf("ask_policy"))
        assertEquals(listOf("app", "telegram"), props.enumOf("deliver_to"))
        assertEquals("array", props.getValue("actions").jsonObject.getValue("type").jsonPrimitive.content)
        val description = editJobTool(repo, CronJobScheduler(context, repo)).description
        assertTrue(
            "it says what keeps pins: a rename, description or tag change (not the brief tag), or a pause",
            description.contains("A rename, a description or tag change (other than the brief tag), or a pause keeps them"),
        )

        val edited = applyJobEdit(
            me.rerere.rikkahub.data.db.entity.ScheduledJobEntity(
                id = "j", name = "n", assistantId = "a1", scheduleType = "cron", cronExpression = "@daily",
                createdAtMs = 1L, deliverTo = "telegram",
            ),
            Json.parseToJsonElement("""{"deliver_to":"app"}""").jsonObject,
        )
        assertNull(edited.deliverTo)
    }
}
