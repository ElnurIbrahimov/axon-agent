package me.rerere.rikkahub.service

import java.io.File
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M36 - parked cron approvals: detection, wiring, schema pins. */
class CronApprovalParkingTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun conversationWith(parts: List<UIMessagePart>): Conversation {
        val node = MessageNode(
            messages = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = parts)),
        )
        return Conversation.ofId(kotlin.uuid.Uuid.random(), messages = listOf(node))
    }

    @Test
    fun `blocked tool detection finds the refused call`() {
        val refused = UIMessagePart.Tool(
            toolCallId = "tc1",
            toolName = "termux_run_command",
            input = """{"command":"ls"}""",
            output = listOf(
                UIMessagePart.Text(
                    """{"error":"This tool cannot run in an unattended run (cron / sub-agent / workflow) because it needs a live approval channel."}""",
                ),
            ),
        )
        val benign = UIMessagePart.Tool(
            toolCallId = "tc0",
            toolName = "web_search",
            input = """{"query":"x"}""",
            output = listOf(UIMessagePart.Text("results")),
        )
        val found = blockedToolFromConversation(conversationWith(listOf(benign, refused)))
        assertEquals("termux_run_command", found?.toolName)
        assertEquals("""{"command":"ls"}""", found?.argsJson)

        assertNull(blockedToolFromConversation(conversationWith(listOf(benign))))
    }

    @Test
    fun `an approved refusal does not park the resumed run again`() {
        // The resumed run's transcript still holds the refusal the owner just approved, and the
        // scan read the whole conversation, so every approved run parked again: approve, park,
        // approve, park, forever.
        fun assistant(vararg parts: UIMessagePart) = MessageNode(messages = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())))
        fun user(text: String) = MessageNode(messages = listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)))))
        val refused = UIMessagePart.Tool(
            toolCallId = "tc1",
            toolName = "termux_run_command",
            input = """{"command":"ls"}""",
            output = listOf(UIMessagePart.Text("""{"error":"This tool cannot run in an unattended run (cron)."}""")),
        )
        val ran = refused.copy(toolCallId = "tc2", output = listOf(UIMessagePart.Text("file-a\nfile-b")))
        val resumed = Conversation.ofId(
            kotlin.uuid.Uuid.random(),
            messages = listOf(
                user("Run the nightly listing"),
                assistant(refused),
                user("[Approval granted] The user approved the `termux_run_command` tool."),
                assistant(ran, UIMessagePart.Text("Done.")),
            ),
        )
        assertNull(blockedToolFromConversation(resumed))

        // A different tool refused after the approval still parks.
        val refusedAgain = refused.copy(toolCallId = "tc3", toolName = "ssh_exec", input = """{"cmd":"x"}""")
        val again = resumed.copy(messageNodes = resumed.messageNodes + assistant(refusedAgain))
        assertEquals("ssh_exec", blockedToolFromConversation(again)?.toolName)
    }

    @Test
    fun `park machinery is wired end to end`() {
        val entity = repoFile("app/src/main/java/me/rerere/rikkahub/data/db/entity/ScheduledJobEntity.kt").readText().replace("\r\n", "\n")
        assertTrue(entity.contains("val askPolicy: String? = null"))

        val worker = repoFile("app/src/main/java/me/rerere/rikkahub/service/CronJobWorker.kt").readText().replace("\r\n", "\n")
        assertTrue(worker.contains("awaiting_approval"))
        assertTrue(worker.contains("KEY_APPROVAL_RESUME"))
        assertTrue(worker.contains("blockedToolFromConversation"))
        assertTrue(worker.contains("postCronApprovalNotification"))

        val chat = repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatToolAutoApproval.kt").readText().replace("\r\n", "\n")
        assertTrue(chat.contains("HeadlessConversations\n                        .toolGranted") || chat.contains(".toolGranted("))

        val scheduler = repoFile("app/src/main/java/me/rerere/rikkahub/service/CronJobScheduler.kt").readText().replace("\r\n", "\n")
        assertTrue(scheduler.contains("triggerApprovalResume"))

        val db = repoFile("app/src/main/java/me/rerere/rikkahub/data/db/AppDatabase.kt").readText().replace("\r\n", "\n")
        assertTrue(db.contains("CronApprovalEntity::class"))
        assertTrue(db.contains("cronApprovalDao()"))
        assertTrue(db.contains("AutoMigration(from = 50, to = 51)"))

        val schema = repoFile("app/schemas/me.rerere.rikkahub.data.db.AppDatabase/53.json")
        assertTrue(schema.exists())
        assertTrue(schema.readText().replace("\r\n", "\n").contains("cron_approvals"))

        val manifest = repoFile("app/src/main/AndroidManifest.xml").readText().replace("\r\n", "\n")
        assertTrue(manifest.contains("CronApprovalReceiver"))
    }

    @Test
    fun `a telegram job's answer is sent by the app and recorded in the delivery column`() {
        val worker = repoFile("app/src/main/java/me/rerere/rikkahub/service/CronJobWorker.kt").readText().replace("\r\n", "\n")
        // deliversToOwnerTelegram: a successful run of a deliver_to=telegram job (BriefEmailPinTest).
        val gate = worker.indexOf("if (me.rerere.rikkahub.data.telegram.deliversToOwnerTelegram(job, finalOutcome))")
        assertTrue("only a finished, successful run delivers", gate >= 0)
        // The block ends at the brace that closes the gate's own line, whatever its indentation.
        val indent = worker.substring(worker.lastIndexOf('\n', gate) + 1, gate)
        val block = worker.substring(gate, worker.indexOf("\n$indent}\n", gate))
        assertTrue(block.contains("ownerDelivery.deliver(job.name"))
        assertTrue("the result goes in the delivery column, never the outcome", block.contains("jobRunDao.setDelivery(runRowId, delivery)"))
        assertTrue(!block.contains("outcome ="))
        assertTrue(
            "a delivery problem is recorded as failed, never thrown into the finished run",
            block.contains("catch (e: Exception)") && block.contains("TelegramOwnerDelivery.FAILED"),
        )
        assertTrue("a sealed run never parks", worker.contains("parksOnBlock(job.askPolicy, job.mode, sealedRun)"))
        // Every LLM fire (natural, manual, RUN_JOB) gives its run the job's pins through the one
        // grant step ExternalJobRunnerTest.runJobByIdUsesPins drives.
        val runLlm = worker.substring(worker.indexOf("private suspend fun runLlm("))
        assertTrue(runLlm.contains("sealedRun = grantJobPins(conv.id, job) { validPins(it)"))
    }

    /** Wave 2 (denied park): the Deny tap closes the park's run and ledger rows (closeDeniedPark). */
    @Test
    fun `a deny tap closes the park`() {
        val support = repoFile("app/src/main/java/me/rerere/rikkahub/service/CronApprovalSupport.kt").readText().replace("\r\n", "\n")
        val deny = support.substringAfter("if (!approve) {").substringBefore("return@launch")
        assertTrue(deny, deny.contains("closeDeniedPark("))
        // Wave 4: a park with no runId (filed before parks carried it) is closed too.
        assertTrue(deny, deny.contains("parkedRunIdOf(approval, runRepo, namedElsewhere)"))
        // Wave 8: an approved park whose resume is still pending holds its run too.
        assertTrue(deny, deny.contains("approvalDao.approvedForJob(approval.jobId)"))
        assertTrue(deny, deny.contains("postCronFailureNotification("))
    }

    @Test
    fun `lock-screen taps cannot approve and the chip is redacted (deep-20 C09)`() {
        val support = repoFile("app/src/main/java/me/rerere/rikkahub/service/CronApprovalSupport.kt").readText().replace("\r\n", "\n")
        assertTrue(support.contains("isKeyguardLocked"))
        assertTrue(support.contains("setPublicVersion"))
        assertTrue(support.contains("notification_locked_hidden"))
    }

    // 2026-10-22 ten-lens L06-6 - a parked row had no expiry at all.
    @Test
    fun `parked approvals expire after 24 hours and the worker sweeps them`() {
        val dao = repoFile(
            "app/src/main/java/me/rerere/rikkahub/data/db/dao/CronApprovalDao.kt",
        ).readText().replace("\r\n", "\n")
        assertEquals("a 24h answer window", 24L * 60L * 60L * 1_000L, APPROVAL_TTL_MS)
        assertTrue("only parked rows expire", dao.contains("WHERE status = 'parked' AND createdAtMs < :cutoffMs"))
        assertTrue("they are retired, not deleted", dao.contains("SET status = 'expired'"))
        val worker = repoFile(
            "app/src/main/java/me/rerere/rikkahub/service/CronJobWorker.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue("the worker sweeps on entry", worker.contains("expireStaleApprovals(cronApprovalDao)"))
    }
}
