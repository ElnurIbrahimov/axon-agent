package me.rerere.rikkahub.perf

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-20 C33 (L19) pins: QuickJS native load off the main-thread boot path (background
 * warm-up + idempotent first-use init), and BudgetAlertStateStore's lazy load (its JSON
 * read ran on the main thread during Application.onCreate).
 */
class PerfC33WiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun src(relative: String) = repoFile(relative).readText().replace("\r\n", "\n")

    @Test
    fun `quickjs loads off the boot path and self-inits on first use`() {
        val app = src("app/src/main/java/me/rerere/rikkahub/AxonApp.kt")
        assertTrue("no synchronous loader call remains", !app.contains("\n        QuickJSLoader.init()"))
        assertTrue("background warm-up", app.contains("runCatching { com.whl.quickjs.android.QuickJSLoader.init() }"))
        val localTools = src("app/src/main/java/me/rerere/rikkahub/data/ai/tools/LocalTools.kt")
        val init = localTools.indexOf("com.whl.quickjs.android.QuickJSLoader.init()")
        val create = localTools.indexOf("context = QuickJSContext.create()")
        assertTrue("init present", init > 0)
        assertTrue("init runs before the first context creation", create > init)
    }

    @Test
    fun `budget alert store loads lazily, not during init`() {
        val store = src("app/src/main/java/me/rerere/rikkahub/costguards/BudgetAlertStateStore.kt")
        val initBody = Regex("fun init\\b[\\s\\S]{0,220}?\\n    }").find(store)!!.value
        assertTrue("init only records the path now", !initBody.contains("load("))
        assertTrue(store.contains("private fun ensureLoaded()"))
        assertTrue("first access loads", Regex("ensureLoaded\\(\\)\\s+levels\\[conversationId\\]").containsMatchIn(store))
    }

    @Test
    fun `emoji picker resolves the asset off-main`() {
        val emoji = src("app/src/main/java/me/rerere/rikkahub/ui/components/ui/Emoji.kt")
        assertTrue(emoji.contains("produceState<EmojiData?>"))
        assertTrue(emoji.contains("Dispatchers.Default"))
        assertTrue("no synchronous Koin resolution in composition", !emoji.contains("koinInject<EmojiData>"))
        val utils = src("app/src/main/java/me/rerere/rikkahub/utils/EmojiUtils.kt")
        assertTrue("single-pass grouping", utils.contains("val buckets = LinkedHashMap<List<String>, MutableList<Emoji>>()"))
        assertTrue("category cache", utils.contains("variantsCache"))
    }
}
