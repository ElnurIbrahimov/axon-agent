package me.rerere.rikkahub.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 D7-01/D7-05 - two UI call sites did disk work on the main thread: copy-on-paste /
 * copy-on-pick in the composer, and workspace export in the message sheet. These pins keep the
 * dispatch in place (the behaviour is only visible as a stalled frame).
 */
class MainThreadIoPinsTest {

    @Test
    fun `composer file creation is dispatched to IO`() {
        val src = File("src/main/java/me/rerere/rikkahub/ui/components/ai/ChatInput.kt").readText().replace("\r\n", "\n")
        val dispatched = Regex(
            "withContext\\(Dispatchers\\.IO\\)\\s*\\{\\s*filesManager\\.createChat(FilesByContents|TextFile)",
        ).findAll(src).count()
        assertTrue(
            "both the image copy and the pasted-text file must run off the main thread",
            dispatched >= 2,
        )
        assertFalse(
            "no file creation may be called directly from the consume callback",
            src.contains("state.addImages(\n                                filesManager.createChatFilesByContents"),
        )
    }

    @Test
    fun `workspace export is dispatched to IO`() {
        val src = File(
            "src/main/java/me/rerere/rikkahub/ui/components/message/ChatMessageEditedFiles.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(
            "exportFile + FileProvider resolution must run inside withContext(Dispatchers.IO)",
            Regex(
                "val uri = withContext\\(Dispatchers\\.IO\\) \\{",
            ).containsMatchIn(src),
        )
    }

    @Test
    fun `the webview preview builds and stores its page on IO, and artifact share writes its file on IO`() {
        // The preview read its template and wrote the page on the main thread, on the tap.
        val pin = me.rerere.rikkahub.testsupport.SourcePin
        val message = pin.stripComments(pin.text("app/src/main/java/me/rerere/rikkahub/ui/components/message/ChatMessage.kt"))
        val preview = message.substringAfter("onWebViewPreview = {").substringBefore("onRemember =")
        val io = preview.indexOf("withContext(Dispatchers.IO)")
        assertTrue(preview, io >= 0)
        assertTrue(preview, preview.indexOf("buildMarkdownPreviewHtml(") > io && preview.indexOf("WebViewContentCache.store(") > io)
        assertTrue(preview, preview.indexOf("navController.navigate(") > preview.indexOf("WebViewContentCache.store("))
        // Share is suspend and writes on IO itself; the chooser starts from the caller's (main) thread.
        val artifact = pin.stripComments(pin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/artifact/ArtifactPage.kt"))
        val share = artifact.substringAfter("internal suspend fun shareArtifact(")
        assertTrue(share.take(200), artifact.contains("internal suspend fun shareArtifact("))
        assertTrue(share.take(900), share.indexOf("withContext(Dispatchers.IO)") in 0 until share.indexOf("file.writeText(content)"))
        assertFalse("callers no longer wrap it", artifact.contains("withContext(Dispatchers.IO) {\n                                shareArtifact("))
    }
}
