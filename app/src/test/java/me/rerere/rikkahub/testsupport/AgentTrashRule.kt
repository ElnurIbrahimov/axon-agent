package me.rerere.rikkahub.testsupport

import me.rerere.rikkahub.data.ai.tools.local.AgentTrash
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Points the agent trash at a temp folder while a test runs: delete_file and batch_delete move
 * what they delete into it, and outside the app there is no files dir to derive it from.
 */
class AgentTrashRule : TemporaryFolder() {
    val trash: File get() = File(root, AgentTrash.DIR)

    override fun before() {
        super.before()
        AgentTrash.rootOverride = trash
    }

    override fun after() {
        AgentTrash.rootOverride = null
        super.after()
    }
}
