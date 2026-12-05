package me.rerere.rikkahub.data.documents

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * D8: a file Axon made shows as a chip under the reply (Open, Share, Save): every make_* result,
 * and write_text_file / zip_files results saved in Documents/Axon. Failed calls and files saved
 * elsewhere get no chip.
 */
class MadeFilesTest {

    private fun tool(name: String, input: String, output: String) = UIMessagePart.Tool(
        toolCallId = name + input.hashCode(),
        toolName = name,
        input = input,
        output = listOf(UIMessagePart.Text(output)),
    )

    @Test
    fun makeToolResultShowsChip() {
        val parts = listOf(
            UIMessagePart.Text("Here it is."),
            tool("make_document", """{"format":"pdf"}""", """{"path":"/storage/emulated/0/Documents/Axon/Hesabat.pdf","uri":"content://media/external_primary/file/24","mime":"application/pdf","bytes":120261}"""),
            tool("make_slides", """{}""", """{"error":"invalid_arguments","detail":"give 1 to 60 slides"}"""),
            tool("make_spreadsheet", """{}""", """{"path":"/storage/emulated/0/Documents/Axon/Büdcə.xlsx","mime":"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet","bytes":6767}"""),
            tool("write_text_file", """{"path":"/sdcard/Documents/Axon/notes.md","content":"x"}""", """{"success":true,"path":"/sdcard/Documents/Axon/notes.md","bytes_written":1}"""),
            tool("write_text_file", """{"path":"/sdcard/Download/other.md","content":"x"}""", """{"success":true,"path":"/sdcard/Download/other.md","bytes_written":1}"""),
            tool("zip_files", """{"sources":["/sdcard/Documents/Axon/notes.md"],"destination":"/sdcard/Documents/Axon/pack.zip"}""", """{"bytes_written":10,"entry_count":1}"""),
            tool("read_file", """{"path":"/sdcard/Documents/Axon/x.pdf"}""", """{"content":"x"}"""),
            // The same file twice is one chip.
            tool("make_document", """{"format":"pdf"}""", """{"path":"/storage/emulated/0/Documents/Axon/Hesabat.pdf","mime":"application/pdf","bytes":1}"""),
        )

        val made = madeFilesOf(parts)

        assertEquals(
            listOf(
                MadeFile("/storage/emulated/0/Documents/Axon/Hesabat.pdf", "application/pdf"),
                MadeFile("/storage/emulated/0/Documents/Axon/Büdcə.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
                MadeFile("/sdcard/Documents/Axon/notes.md", "text/markdown"),
                MadeFile("/sdcard/Documents/Axon/pack.zip", "application/zip"),
            ),
            made,
        )
        assertEquals("Hesabat.pdf", made.first().name)
    }

    @Test
    fun `a Documents Axon folder inside the app sandbox is not the shared one`() {
        // Fix round 1, m5: only the real shared Documents/Axon gets a chip for a plain text write.
        val parts = listOf(
            tool("write_text_file", "{}", """{"success":true,"path":"/data/user/0/excp.rikkahub/files/workspace/Documents/Axon/x.md"}"""),
            tool("write_text_file", "{}", """{"success":true,"path":"/sdcard/Download/Documents/Axon/y.md"}"""),
            tool("zip_files", """{"destination":"/storage/emulated/0/Android/data/x/Documents/Axon/p.zip"}""", """{"bytes_written":1}"""),
            tool("write_text_file", "{}", """{"success":true,"path":"/storage/emulated/0/Documents/Axon/ok.md"}"""),
        )
        assertEquals(listOf("/storage/emulated/0/Documents/Axon/ok.md"), madeFilesOf(parts).map { it.path })
    }

    @Test
    fun `a chip or the bot acts only on a file really in the Axon folders`() {
        val tmp = kotlin.io.path.createTempDirectory("made").toFile()
        val documents = java.io.File(tmp, "Documents/Axon").apply { mkdirs() }
        val other = java.io.File(tmp, "files/datastore").apply { mkdirs() }
        val roots = listOf(documents.canonicalPath.replace('\\', '/'))
        val inside = java.io.File(documents, "Plan.pdf").apply { writeText("x") }
        val outside = java.io.File(other, "settings.preferences_pb").apply { writeText("x") }

        assertEquals(inside.canonicalPath, madeFileOnDisk(inside.path, roots)?.canonicalPath)
        assertEquals(null, madeFileOnDisk(outside.path, roots))
        assertEquals(null, madeFileOnDisk(java.io.File(documents, "../../files/datastore/settings.preferences_pb").path, roots))
        assertEquals(null, madeFileOnDisk(java.io.File(documents, "gone.pdf").path, roots))
        assertEquals(null, madeFileOnDisk("relative.pdf", roots))
    }

    @Test
    fun `a call still waiting for approval shows nothing`() {
        val pending = UIMessagePart.Tool(toolCallId = "1", toolName = "make_document", input = "{}")
        assertEquals(emptyList<MadeFile>(), madeFilesOf(listOf(pending)))
    }

    @Test
    fun `made documents go back to his own Telegram chat only`() {
        val made = tool("make_document", """{"format":"docx"}""", """{"path":"/storage/emulated/0/Documents/Axon/Plan.docx","mime":"application/vnd.openxmlformats-officedocument.wordprocessingml.document","bytes":10}""")
        val note = tool("write_text_file", """{"path":"/sdcard/Documents/Axon/notes.md"}""", """{"success":true,"path":"/sdcard/Documents/Axon/notes.md"}""")
        val messages = listOf(me.rerere.ai.ui.UIMessage(role = me.rerere.ai.core.MessageRole.ASSISTANT, parts = listOf(made, note)))

        assertEquals(listOf("/storage/emulated/0/Documents/Axon/Plan.docx"), telegramMadeFiles(messages, chatId = 42, ownerChatId = 42).map { it.path })
        assertEquals(emptyList<MadeFile>(), telegramMadeFiles(messages, chatId = -100777, ownerChatId = 42))
        assertEquals(emptyList<MadeFile>(), telegramMadeFiles(messages, chatId = 42, ownerChatId = null))
    }
}
