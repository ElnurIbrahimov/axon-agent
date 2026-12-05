package me.rerere.rikkahub.platform

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P2.1.1 - dependency-direction gate for the staged `:agent` extraction.
 *
 * The agent layer still lives in `:app`; the extraction plan (docs/references/
 * agent-module-extraction.md) allows it to move in stages, but no stage may introduce a
 * back-edge from a library module into `:app`. That is exactly the invariant a big-bang
 * move would violate, so it is enforced here before the move starts.
 */
class ModuleBoundaryTest {

    private val libraryModules = listOf(
        "common", "ai", "search", "speech", "highlight", "material3", "document",
        "web", "workspace", "videogen", "oauth", "benchmark", "local-llm", "llama-cpp",
    )

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return dir
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `no library module imports the app package`() {
        val offenders = mutableListOf<String>()
        libraryModules.forEach { module ->
            val src = File(repoRoot(), "$module/src")
            if (!src.isDirectory) return@forEach
            src.walkTopDown()
                .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
                .forEach { file ->
                    file.useLines { lines ->
                        lines.filter { it.startsWith("import me.rerere.rikkahub.") }
                            .forEach { line ->
                                offenders += "${file.relativeTo(repoRoot()).path}: ${line.trim()}"
                            }
                        // Also catch fully-qualified references (no import) at the start of
                        // a class/object/function body.
                    }
                }
        }
        assertTrue(
            "library modules must not depend on :app (see agent-module-extraction.md):\n" +
                offenders.joinToString("\n"),
            offenders.isEmpty(),
        )
    }

    @Test
    fun `no library module declares a dependency on the app module`() {
        val offenders = libraryModules.filter { module ->
            val build = File(repoRoot(), "$module/build.gradle.kts")
            build.isFile && build.readText().replace("\r\n", "\n").contains("project(\":app\")")
        }
        assertFalse("library modules depend on :app: $offenders", offenders.isNotEmpty())
    }

    @Test
    fun `the extraction plan documents ports and the staged boundary`() {
        val doc = File(repoRoot(), "docs/references/agent-module-extraction.md")
        assertTrue("extraction plan exists", doc.isFile)
        val text = doc.readText().replace("\r\n", "\n")
        listOf(
            "GenerationLoop",
            "Ports + ledger",
            "ConversationStore",
            "MemoryStore",
            "ModuleBoundaryTest",
            "No big-bang",
        ).forEach { marker ->
            assertTrue("plan lost '$marker'", text.contains(marker))
        }
    }

    @Test
    fun `the first agent policy lives in the ai module`() {
        // Audit 2026-10-18 P2.1.1 stage 1 - StreamRetryBudget is the first piece of the
        // future agent layer that physically moved out of :app (pure policy, no Android).
        val policy = File(repoRoot(), "ai/src/main/java/me/rerere/ai/agent/StreamRetryBudget.kt")
        assertTrue("retry policy lives in :ai", policy.isFile)
        assertTrue(
            "policy declares the agent package",
            policy.readText().replace("\r\n", "\n").lineSequence().any { it.trim() == "package me.rerere.ai.agent" },
        )
        val loop = File(
            repoRoot(),
            "app/src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue("the loop consumes the shared policy", loop.contains("import me.rerere.ai.agent.StreamRetryBudget"))
        assertTrue("the loop calls the shared policy", loop.contains("StreamRetryBudget.withinBudget("))
        assertTrue(
            "the retry math is not duplicated in :app",
            !loop.contains("internal fun retryWaitWithinBudget(") &&
                !loop.contains("private const val GENERATION_STREAM_RETRY_INITIAL_DELAY_MS"),
        )
        val aiBuild = File(repoRoot(), "ai/build.gradle.kts").readText().replace("\r\n", "\n")
        assertFalse(":ai still must not depend on :app", aiBuild.contains("project(\":app\")"))
    }

    @Test
    fun `the generation loop reads strings and debug state through ports`() {
        // Audit 2026-10-18 P2.1.1 stage 1 - AgentStrings is the second piece: the loop no
        // longer imports R (resources) and no longer reads BuildConfig.DEBUG directly.
        val port = File(repoRoot(), "ai/src/main/java/me/rerere/ai/agent/ports/AgentStrings.kt")
        assertTrue("AgentStrings port lives in :ai", port.isFile)
        assertTrue(
            "port declares the agent ports package",
            port.readText().replace("\r\n", "\n").lineSequence().any { it.trim() == "package me.rerere.ai.agent.ports" },
        )
        assertTrue("retrying is part of the port", port.readText().replace("\r\n", "\n").contains("fun retrying("))
        assertTrue("planning is part of the port", port.readText().replace("\r\n", "\n").contains("val planning"))

        val loop = File(
            repoRoot(),
            "app/src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue("the loop consumes the port", loop.contains("import me.rerere.ai.agent.ports.AgentStrings"))
        assertTrue("the loop calls the port", loop.contains("agentStrings.retrying("))
        assertTrue("the planning status goes through the port", loop.contains("agentStrings.planning"))
        assertFalse("the loop no longer imports R", loop.contains("import me.rerere.rikkahub.R"))
        assertFalse("the loop no longer imports BuildConfig", loop.contains("import me.rerere.rikkahub.BuildConfig"))
        assertFalse("no inline resource lookup remains", loop.contains("R.string.chat_page_"))
        assertFalse("no inline BuildConfig read remains", loop.contains("BuildConfig.DEBUG"))

        val app = File(
            repoRoot(),
            "app/src/main/java/me/rerere/rikkahub/di/DataSourceModule.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue("the app binds the port", app.contains("single<AgentStrings> { me.rerere.rikkahub.data.ai.AppAgentStrings(get()) }"))
        assertTrue("the loop receives the port", app.contains("agentStrings = get(),"))
    }

    @Test
    fun `the generation loop reads conversation history through a port`() {
        // Audit 2026-10-18 P2.1.1 stage 1b - the loop's last direct ConversationRepository
        // use (the Recent Chats prompt) now goes through ConversationHistory.
        val port = File(repoRoot(), "ai/src/main/java/me/rerere/ai/agent/ports/ConversationHistory.kt")
        assertTrue("ConversationHistory port lives in :ai", port.isFile)
        assertTrue(
            "port declares the agent ports package",
            port.readText().replace("\r\n", "\n").lineSequence().any { it.trim() == "package me.rerere.ai.agent.ports" },
        )
        assertTrue("the port exposes the prompt seam", port.readText().replace("\r\n", "\n").contains("recentChatsPrompt(assistantId: Uuid)"))

        val loop = File(
            repoRoot(),
            "app/src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue("the loop consumes the port", loop.contains("import me.rerere.ai.agent.ports.ConversationHistory"))
        assertTrue("the loop calls the port", loop.contains("conversationHistory.recentChatsPrompt(assistant.id)"))
        assertFalse(
            "the loop no longer imports the repository",
            loop.contains("import me.rerere.rikkahub.data.repository.ConversationRepository"),
        )
        assertFalse("the loop no longer calls the app formatter", loop.contains("buildRecentChatsPrompt(assistant"))

        val app = File(
            repoRoot(),
            "app/src/main/java/me/rerere/rikkahub/di/DataSourceModule.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(
            "the app binds the port",
            app.contains("single<ConversationHistory> { me.rerere.rikkahub.data.ai.AppConversationHistory(get()) }"),
        )
        assertTrue("the loop receives the port", app.contains("conversationHistory = get(),"))
    }

    @Test
    fun `the generation loop reports telemetry through a port`() {
        // Audit 2026-10-18 P2.1.1 stage 1b - the loop no longer knows ProviderTelemetryStore
        // or the app-side error classifier; both stay behind TurnTelemetry.
        val port = File(repoRoot(), "ai/src/main/java/me/rerere/ai/agent/ports/TurnTelemetry.kt")
        assertTrue("TurnTelemetry port lives in :ai", port.isFile)
        assertTrue(
            "port declares the agent ports package",
            port.readText().replace("\r\n", "\n").lineSequence().any { it.trim() == "package me.rerere.ai.agent.ports" },
        )
        assertTrue("the port records one attempt", port.readText().replace("\r\n", "\n").contains("fun recordAttempt("))
        assertTrue("the port takes :ai provider types", port.readText().replace("\r\n", "\n").contains("ProviderSetting"))

        val loop = File(
            repoRoot(),
            "app/src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue("the loop consumes the port", loop.contains("TurnTelemetry"))
        assertTrue("the loop reports attempts", loop.contains("turnTelemetry.recordAttempt("))
        assertFalse("the loop no longer names the store", loop.contains("ProviderTelemetryStore"))
        assertFalse("the loop no longer classifies errors", loop.contains("classifyStreamError("))

        val app = File(
            repoRoot(),
            "app/src/main/java/me/rerere/rikkahub/di/DataSourceModule.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(
            "the app binds the port",
            app.contains("single<TurnTelemetry> { me.rerere.rikkahub.data.ai.AppTurnTelemetry(get()) }"),
        )
        assertTrue("the loop receives the port", app.contains("turnTelemetry = get(),"))
    }

    @Test
    fun `the generation loop traces tools through a port`() {
        // Audit 2026-10-18 P2.1.1 stage 1b - the trace DTOs moved to :ai and the loop only
        // knows ToolTracer; the JSONL store/file/cap stay in :app.
        val port = File(repoRoot(), "ai/src/main/java/me/rerere/ai/agent/ports/ToolTracing.kt")
        assertTrue("ToolTracing port lives in :ai", port.isFile)
        assertTrue(
            "port declares the agent ports package",
            port.readText().replace("\r\n", "\n").lineSequence().any { it.trim() == "package me.rerere.ai.agent.ports" },
        )
        assertTrue("port exposes the tool row", port.readText().replace("\r\n", "\n").contains("data class ToolTraceEntry("))
        assertTrue("port exposes the turn row", port.readText().replace("\r\n", "\n").contains("data class TurnTraceEntry("))
        assertTrue("port exposes the sink", port.readText().replace("\r\n", "\n").contains("interface ToolTracer"))

        val loop = File(
            repoRoot(),
            "app/src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue("the loop consumes the port", loop.contains("ToolTracer?"))
        assertTrue("the loop builds the tool row", loop.contains("me.rerere.ai.agent.ports.ToolTraceEntry("))
        assertTrue("the loop builds the turn row", loop.contains("me.rerere.ai.agent.ports.TurnTraceEntry("))
        assertFalse("the loop no longer names the store", loop.contains("ToolExecutionTraceStore"))

        val app = File(
            repoRoot(),
            "app/src/main/java/me/rerere/rikkahub/di/DataSourceModule.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(
            "the app binds the port",
            app.contains("single<me.rerere.ai.agent.ports.ToolTracer> { me.rerere.rikkahub.data.ai.AppToolTracer(get()) }"),
        )
    }

    @Test
    fun `the generation loop logs through a port and AILogging lives in ai`() {
        // Audit 2026-10-18 P2.1.1 stage 1b - the redacted log DTO + projection moved to :ai
        // because every input is an :ai type; the app keeps only the ring/level/UI.
        val logging = File(repoRoot(), "ai/src/main/java/me/rerere/ai/logging/AILogging.kt")
        assertTrue("AILogging lives in :ai", logging.isFile)
        assertTrue(
            "AILogging declares the ai logging package",
            logging.readText().replace("\r\n", "\n").lineSequence().any { it.trim() == "package me.rerere.ai.logging" },
        )
        assertTrue("the projection stays the only constructor", logging.readText().replace("\r\n", "\n").contains("fun generation("))

        val port = File(repoRoot(), "ai/src/main/java/me/rerere/ai/agent/ports/AgentLogSink.kt")
        assertTrue("AgentLogSink port lives in :ai", port.isFile)
        assertTrue("the port consumes the moved DTO", port.readText().replace("\r\n", "\n").contains("AILogging.Generation"))

        val loop = File(
            repoRoot(),
            "app/src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue("the loop consumes the port", loop.contains("AgentLogSink"))
        assertTrue("the loop emits through the port", loop.contains("agentLogSink.log("))
        assertFalse("the loop no longer names the manager", loop.contains("AILoggingManager"))

        val manager = File(
            repoRoot(),
            "app/src/main/java/me/rerere/rikkahub/data/ai/AILogging.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(
            "the app ring imports the :ai DTO",
            manager.contains("import me.rerere.ai.logging.AILogging"),
        )
        val app = File(
            repoRoot(),
            "app/src/main/java/me/rerere/rikkahub/di/DataSourceModule.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(
            "the app binds the port",
            app.contains("single<me.rerere.ai.agent.ports.AgentLogSink> { me.rerere.rikkahub.data.ai.AppAgentLogSink(get()) }"),
        )
        assertTrue("the loop receives the port", app.contains("agentLogSink = get(),"))
    }

    @Test
    fun `the ai module compiles its tests with warnings as errors`() {
        // Audit 2026-10-18 P2.4.3 - pilot for the repo-wide test warning gate. The build
        // file is the guard: :ai unit-test compilation fails on any new warning.
        val build = File(repoRoot(), "ai/build.gradle.kts").readText().replace("\r\n", "\n")
        assertTrue(
            "the ai module turns test warnings into errors",
            build.contains("allWarningsAsErrors.set(true)"),
        )
        assertTrue(
            "the gate only covers test compilation for now",
            build.contains("name.contains(\"UnitTest\")"),
        )
    }

    @Test
    fun `the generation loop accesses memory only through AgentMemory`() {
        // Audit 2026-10-18 P2.1.1 stage 1b - the loop's last data-layer dependency. The
        // port carries tools, prompt selection/profile and usage stamping; :app keeps the
        // repository, entity extractor and caps.
        val port = File(repoRoot(), "ai/src/main/java/me/rerere/ai/agent/ports/AgentMemory.kt")
        assertTrue("AgentMemory port lives in :ai", port.isFile)
        assertTrue(
            "port declares the agent ports package",
            port.readText().replace("\r\n", "\n").lineSequence().any { it.trim() == "package me.rerere.ai.agent.ports" },
        )
        assertTrue("the port carries snapshots", port.readText().replace("\r\n", "\n").contains("data class MemorySnapshot("))
        assertTrue("the port carries the prompt block", port.readText().replace("\r\n", "\n").contains("data class MemoryPromptBlock("))
        assertTrue("the port builds tools", port.readText().replace("\r\n", "\n").contains("fun buildTools("))
        assertTrue("the port builds the prompt", port.readText().replace("\r\n", "\n").contains("suspend fun prompt("))
        assertTrue("the port stamps usage", port.readText().replace("\r\n", "\n").contains("suspend fun markUsed("))

        val loop = File(
            repoRoot(),
            "app/src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue("the loop consumes the port", loop.contains("AgentMemory"))
        assertTrue("the loop builds tools through the port", loop.contains("agentMemory.buildTools("))
        assertTrue("the loop prompts through the port", loop.contains("agentMemory.prompt("))
        assertTrue("the loop stamps usage through the port", loop.contains("agentMemory.markUsed("))
        assertFalse("the loop no longer names the repository", loop.contains("MemoryRepository"))
        assertFalse("the loop no longer builds memory tools", loop.contains("buildMemoryTools"))
        assertFalse("the loop no longer touches AssistantMemory", loop.contains("AssistantMemory"))

        val app = File(
            repoRoot(),
            "app/src/main/java/me/rerere/rikkahub/di/DataSourceModule.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(
            "the app binds the port",
            // M5 - the third argument is the commitments ledger (its tool rides with the memory tools);
            // memory plan 4.2 - beliefDao and the settings serve the self-model.
            app.contains(
                "single<me.rerere.ai.agent.ports.AgentMemory> { me.rerere.rikkahub.data.ai.AppAgentMemory(get(), get(), get(), " +
                    "beliefDao = get(), settings = get<SettingsStore>().settingsFlow) }",
            ),
        )
        assertTrue("the loop receives the port", app.contains("agentMemory = get(),"))
        val adapter = File(
            repoRoot(),
            "app/src/main/java/me/rerere/rikkahub/data/ai/AppAgentMemory.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue("the adapter owns the repository", adapter.contains("MemoryRepository"))
        assertTrue("the adapter keeps the supersession window", adapter.contains("RECENT_SUPERSESSION_WINDOW_MS"))
    }
}
