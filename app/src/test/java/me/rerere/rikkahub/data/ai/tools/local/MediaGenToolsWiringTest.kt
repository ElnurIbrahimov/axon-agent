package me.rerere.rikkahub.data.ai.tools.local

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wiring source-scan for the media generation tools: registration under the
 * MediaGeneration option, gallery persistence via GeneratedMediaStore, and the approval
 * defaults. The execute bodies need a live provider, so the contracts are pinned by
 * source scan (same pattern as RunJsEnabledSkillsWiringTest).
 */
class MediaGenToolsWiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found from ${System.getProperty("user.dir")}")
    }

    // The option, its stored name and the tools it brings (image, edit, video, status, music):
    // LocalToolsWiringTest, on the real tools.

    @Test
    fun `tools persist through the shared media store`() {
        val gen = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/tools/local/GenerateImageTool.kt").readText().replace("\r\n", "\n")
        val edit = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/tools/local/EditImageTool.kt").readText().replace("\r\n", "\n")

        assertTrue("generate must save via GeneratedMediaStore", gen.contains("GeneratedMediaStore.saveImageToStorage"))
        assertTrue("generate must mark the type", gen.contains("TYPE_IMAGE_GENERATION"))
        assertTrue("edit must save via GeneratedMediaStore", edit.contains("GeneratedMediaStore.saveImageToStorage"))
        assertTrue("edit must mark the type", edit.contains("TYPE_IMAGE_EDIT"))
        assertTrue("edit must validate source paths", edit.contains("PathSafetyGuard.check(path)"))
    }

    @Test
    fun `approval defaults gate the money-spending tools`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/tools/ToolApprovalDefaults.kt").readText().replace("\r\n", "\n")
        assertTrue("generate_image must require approval", src.contains("\"generate_image\","))
        assertTrue("edit_image must require approval", src.contains("\"edit_image\","))
        assertTrue("generate_video must require approval", src.contains("\"generate_video\","))
    }

    @Test
    fun `the video tool's description doesn't contradict itself`() {
        // X6: it said "this tool covers image/video inputs; pass only a prompt here" in one breath.
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/tools/local/GenerateVideoTool.kt").readText().replace("\r\n", "\n")
        assertTrue("the contradictory note is gone", !src.contains("pass only a prompt here"))
        assertTrue("it says what it takes", src.contains("Takes a text prompt"))
    }

    @Test
    fun `video pipeline persists through the shared gallery`() {
        val repo = repoFile("app/src/main/java/me/rerere/rikkahub/videogen/VideoGenRepository.kt").readText().replace("\r\n", "\n")
        assertTrue("repo must save videos to the gallery", repo.contains("GenMediaEntity.TYPE_VIDEO_GENERATION"))
        assertTrue("repo must guard the download scheme", repo.contains("https://"))
        assertTrue("repo must enqueue the poll worker", repo.contains("VideoGenPollWorker.enqueue(context, entity.id)"))
    }

    @Test
    fun `the assistant tools page exposes the media generation option toggle`() {
        // ten-lens 2026-10-12 (R2 F1) - the whole family was unreachable: no UI ever added
        // LocalToolOption.MediaGeneration, so the tools, spend ledger and approval tiers were
        // dead weight. The option toggle now lives on the assistant's local-tools page.
        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/assistant/detail/AssistantLocalToolPage.kt").readText().replace("\r\n", "\n")
        assertTrue("media generation toggle row must exist", page.contains("LocalToolOption.MediaGeneration"))
        assertTrue(
            "the toggle must write through the shared toggle helper",
            page.contains("toggleLocalTool(LocalToolOption.MediaGeneration"),
        )
    }
}
