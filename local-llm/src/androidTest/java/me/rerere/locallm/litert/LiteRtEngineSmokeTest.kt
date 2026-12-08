package me.rerere.locallm.litert

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Loads a real .litertlm model on the CPU backend and has it answer one prompt: the LiteRT-LM
 * native libraries load from this test APK, an engine initialises and a reply streams back.
 *
 * Skipped unless /data/local/tmp/axon-fixtures/litert.litertlm exists. tools/fetch-test-fixtures.sh
 * --push fills that directory on an emulator from the script's pinned fixture table, which has no
 * LiteRT model yet; once one is added there under the id "litert", the script pushes it to this
 * path and the nightly emulator job runs this test.
 */
@RunWith(AndroidJUnit4::class)
class LiteRtEngineSmokeTest {

    private val fixture = File("/data/local/tmp/axon-fixtures/litert.litertlm")

    // The same opt-in LiteRtRuntime builds its engine and conversation configs under.
    @OptIn(ExperimentalApi::class)
    @Test
    fun aCpuEngineAnswersAPrompt() {
        assumeTrue("LiteRT fixture not present at ${fixture.path}", fixture.exists())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val engine = Engine(
            EngineConfig(
                modelPath = fixture.absolutePath,
                backend = Backend.CPU(),
                visionBackend = null,
                audioBackend = null,
                // The prompt and a short reply fit many times over, and a small KV cache keeps
                // the test light on the emulator's memory.
                maxNumTokens = 512,
                // Without one the SDK writes its cache files next to the model, and this app
                // cannot write to /data/local/tmp.
                cacheDir = context.cacheDir.absolutePath,
            ),
        )
        try {
            engine.initialize()
            val conversation = engine.createConversation(
                ConversationConfig(
                    // topK 1 decodes greedily, so the reply is the same on every run.
                    samplerConfig = SamplerConfig(topK = 1, topP = 0.95, temperature = 1.0),
                    systemInstruction = null,
                    tools = emptyList(),
                    automaticToolCalling = false,
                ),
            )
            try {
                val reply = AtomicReference("")
                val failure = AtomicReference<Throwable?>(null)
                val finished = CountDownLatch(1)
                conversation.sendMessageAsync(
                    Contents.of(listOf(Content.Text("Say hello."))),
                    object : MessageCallback {
                        // Each message carries the whole reply so far, not just the newest piece.
                        override fun onMessage(message: Message) {
                            reply.set(message.toString())
                        }

                        override fun onDone() {
                            finished.countDown()
                        }

                        override fun onError(throwable: Throwable) {
                            failure.set(throwable)
                            finished.countDown()
                        }
                    },
                    emptyMap(),
                )
                val done = finished.await(120, TimeUnit.SECONDS)
                if (!done) {
                    // Stop the native generation before the conversation is closed under it.
                    runCatching { conversation.cancelProcess() }
                    finished.await(30, TimeUnit.SECONDS)
                }
                assertTrue("no reply within 120 s, got '${reply.get()}' so far", done)
                assertNull("generation failed", failure.get())
                assertTrue("expected a non-empty reply", reply.get().isNotBlank())
            } finally {
                conversation.close()
            }
        } finally {
            engine.close()
        }
    }
}
