package me.rerere.rikkahub.ui.pages.setting.locallm

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.rerere.llamacpp.LlamaCppCatalog
import me.rerere.llamacpp.LlamaCppLoadFacts
import me.rerere.llamacpp.SpeedTestResult
import me.rerere.locallm.LocalRuntimePreferences
import me.rerere.locallm.LocalRuntimePreferences.ContextCap
import me.rerere.rikkahub.ui.pages.setting.components.LlamaCppCatalogEntryCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Settings → Local → llama.cpp: each installed model's card says what it runs with and never makes
 * a number up; a capped model gets a banner; the switches and the install check do what they say.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LlamaCppSettingsPartsTest {

    @get:Rule
    val compose = createComposeRule()

    private val gib = 1024L * 1024 * 1024
    private val facts = LlamaCppLoadFacts(
        contextTokens = 16_384,
        residentBytes = 3L * gib,
        loaded = false,
        threads = 4,
        onFastCores = true,
        accelerator = "CPU",
    )
    private val speed = LocalRuntimePreferences.SpeedSample(
        prefillTokensPerSecond = 45.2,
        decodeTokensPerSecond = 8.1,
        fixedCostMs = 1_500,
        samples = 3,
    )

    private fun card(
        facts: LlamaCppLoadFacts? = this.facts,
        speed: LocalRuntimePreferences.SpeedSample? = this.speed,
        cap: ContextCap? = null,
        test: SettingLocalLlmViewModel.SpeedTestState? = null,
        otherRunning: Boolean = false,
        onTest: () -> Unit = {},
        onCancel: () -> Unit = {},
    ) = compose.setContent {
        MaterialTheme {
            LlamaCppModelDetails(
                facts = facts,
                speed = speed,
                cap = cap,
                deviceMemoryBytes = (7.3 * gib).toLong(),
                speedTest = test,
                otherTestRunning = otherRunning,
                onTestSpeed = onTest,
                onCancelSpeedTest = onCancel,
            )
        }
    }

    @Test
    fun `a model nothing is known about says so on every line, with no number made up`() {
        card(facts = null, speed = null)
        compose.onAllNodesWithText("Not measured yet").assertCountEquals(5)
    }

    @Test
    fun `a measured model shows its processor, context, memory, speeds and first word`() {
        card()
        compose.onNodeWithText("CPU · 4 threads on the fast cores").assertExists()
        compose.onNodeWithText("16,384 tokens").assertExists()
        compose.onNodeWithText("3.0 GB of the phone's 7.3 GB").assertExists()
        compose.onNodeWithText("reads 45.2 tokens/s · writes 8.1 tokens/s").assertExists()
        val (followUp, newChat) = llamaCppFirstWordMs(16_384, speed)!!
        compose.onNodeWithText("about ${(followUp + 500) / 1000} s in a chat · about ${(newChat + 500) / 1000} s in a new chat").assertExists()
        compose.onAllNodesWithText("Not measured yet").assertCountEquals(0)
    }

    @Test
    fun `threads Android places read as on all cores, and a loaded context says so`() {
        card(facts = facts.copy(onFastCores = false, accelerator = "CPU-unpinned", loaded = true), speed = null)
        compose.onNodeWithText("CPU · 4 threads on all cores").assertExists()
        compose.onNodeWithText("16,384 tokens, loaded now").assertExists()
        compose.onAllNodesWithText("Not measured yet").assertCountEquals(2)
    }

    @Test
    fun `a ceiling says how the load ended`() {
        card(cap = ContextCap(8_192, 16_384, 1_000, ContextCap.Cause.CRASH))
        compose.onNodeWithText("8,192 tokens, since the app crashed while it loaded").assertExists()
    }

    @Test
    fun `a running speed test can be stopped`() {
        var cancels = 0
        card(test = SettingLocalLlmViewModel.SpeedTestState.Running("a.gguf"), onCancel = { cancels++ })
        compose.onNodeWithText("Testing the speed…").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(1, cancels)
    }

    @Test
    fun `a speed test that did not run says why, and can be asked again`() {
        var tests = 0
        card(test = SettingLocalLlmViewModel.SpeedTestState.Busy("a.gguf"), onTest = { tests++ })
        compose.onNodeWithText("A chat is replying on this model. Try again when it is done.").assertExists()
        compose.onNodeWithText("Test speed").performClick()
        assertEquals(1, tests)
    }

    @Test
    fun `a finished test shows its speeds, and no second test starts while another model's runs`() {
        card(test = SettingLocalLlmViewModel.SpeedTestState.Done("a.gguf", SpeedTestResult(512, 51.2, 64, 8.0)), otherRunning = true)
        compose.onNodeWithText("Test: reads 51.2 tokens/s · writes 8.0 tokens/s").assertExists()
        compose.onNodeWithText("Test speed").assertIsNotEnabled()
    }

    @Test
    fun `the speed a card shows is the one kept for its processor and threads`() {
        val samples = mapOf(
            LocalRuntimePreferences.speedKey("a.gguf", "CPU", 4) to speed,
            LocalRuntimePreferences.speedKey("a.gguf", "CPU-unpinned", 4) to speed.copy(prefillTokensPerSecond = 20.0),
        )
        assertEquals(speed, llamaCppSpeedOf(samples, "a.gguf", facts))
        assertEquals(20.0, llamaCppSpeedOf(samples, "a.gguf", facts.copy(accelerator = "CPU-unpinned"))!!.prefillTokensPerSecond, 0.0)
        assertNull("another thread count was never measured", llamaCppSpeedOf(samples, "a.gguf", facts.copy(threads = 6)))
        assertNull(llamaCppSpeedOf(samples, "a.gguf", null))
        assertNull("no speed, no estimate", llamaCppFirstWordMs(16_384, null))
        assertNull("no context, no estimate", llamaCppFirstWordMs(null, speed))
    }

    @Test
    fun `a capped model's banner says what happened and clears the cap`() {
        var cleared = 0
        compose.setContent {
            MaterialTheme {
                LlamaCppCapBanner("spark.gguf", ContextCap(8_192, 16_384, 1_000, ContextCap.Cause.MEMORY), onClear = { cleared++ })
            }
        }
        compose.onNodeWithText(
            "Android stopped the app for memory while spark.gguf was loading with 16,384 tokens of context. It now loads with at most 8,192 tokens.",
        ).assertExists()
        compose.onNodeWithText("Clear the limit").performClick()
        assertEquals(1, cleared)
    }

    @Test
    fun `a model stopped at its smallest size says it is not loaded until Load anyway, which lifts the cap`() {
        var cleared = 0
        compose.setContent {
            MaterialTheme {
                LlamaCppCapBanner("spark.gguf", ContextCap(4_096, 4_096, 1_000, ContextCap.Cause.MEMORY, refusesLoad = true), onClear = { cleared++ })
            }
        }
        compose.onNodeWithText(
            "Android stopped the app for memory while spark.gguf was loading with 4,096 tokens of context, its smallest " +
                "size, so it is not loaded any more. Close other apps or pick a smaller model, then tap Load anyway.",
        ).assertExists()
        compose.onNodeWithText("Clear the limit").assertDoesNotExist()
        compose.onNodeWithText("Load anyway").performClick()
        assertEquals(1, cleared)
    }

    @Test
    fun `a model that crashed at its smallest size is told apart from one stopped for memory`() {
        compose.setContent {
            MaterialTheme {
                LlamaCppCapBanner("spark.gguf", ContextCap(4_096, 4_096, 1_000, ContextCap.Cause.CRASH, refusesLoad = true), onClear = {})
            }
        }
        compose.onNodeWithText(
            "The app crashed while spark.gguf was loading with 4,096 tokens of context, its smallest size, so it is not " +
                "loaded any more. Pick another model, or tap Load anyway to try it again.",
        ).assertExists()
    }

    @Test
    fun `a smallest-size ceiling an older build stored still only caps the size`() {
        compose.setContent {
            MaterialTheme {
                LlamaCppCapBanner("spark.gguf", ContextCap(4_096, 4_096, 1_000, ContextCap.Cause.MEMORY), onClear = {})
            }
        }
        compose.onNodeWithText(
            "Android stopped the app for memory while spark.gguf was loading with 4,096 tokens of context. It now loads with at most 4,096 tokens.",
        ).assertExists()
        compose.onNodeWithText("Clear the limit").assertExists()
    }

    @Test
    fun `the switches report the owner's choice and name the fast cores found`() {
        val changes = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                LlamaCppAdvancedSection(
                    pinThreads = true,
                    checkpoints = true,
                    fastCores = listOf(4, 5, 6, 7),
                    onPinThreads = { changes += "pin $it" },
                    onCheckpoints = { changes += "checkpoints $it" },
                    savedStarts = false,
                    onSavedStarts = { changes += "starts $it" },
                )
            }
        }
        compose.onNodeWithText("Fast cores found: 4, 5, 6, 7").assertExists()
        compose.onNodeWithText("Keep threads on the fast cores").assertExists()
        compose.onNodeWithText("Prompt checkpoints").assertExists()
        compose.onNodeWithText("Saved prompt starts").assertExists()
        compose.onAllNodesWithText("a model loaded now reloads at its next message", substring = true).assertCountEquals(2)
        compose.onNodeWithText("Takes up to 1 GB of storage. Off deletes them.", substring = true).assertExists()
        compose.onAllNodes(isToggleable())[2].performClick()
        assertEquals(listOf("starts true"), changes)
    }

    @Test
    fun `a phone whose core speeds cannot be read says the threads go on all cores`() {
        compose.setContent {
            MaterialTheme { LlamaCppAdvancedSection(true, true, emptyList(), {}, {}, true, {}) }
        }
        compose.onNodeWithText("This phone's core speeds can't be read, so the threads go on all cores either way.").assertExists()
    }

    private fun phoneWith(totalGib: Double, freeGib: Double) {
        val am = RuntimeEnvironment.getApplication().getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).setMemoryInfo(
            ActivityManager.MemoryInfo().apply {
                totalMem = (totalGib * gib).toLong()
                availMem = (freeGib * gib).toLong()
            },
        )
    }

    private fun catalogCard(onInstall: () -> Unit) = compose.setContent {
        MaterialTheme {
            LlamaCppCatalogEntryCard(
                entry = LlamaCppCatalog.ENTRIES.first { it.minMemGb == 8 },
                installed = false,
                downloadInProgress = false,
                onInstall = onInstall,
            )
        }
    }

    @Test
    fun `an 8 GB phone installs an 8 GB model without being asked, with little free right now`() {
        // 3 GB free would hold only 2.1 GB of file by the free-memory rule; the catalog sized
        // this 2.4 GB model for 8 GB phones, so its minimum decides.
        phoneWith(totalGib = 7.3, freeGib = 3.0)
        var installs = 0
        catalogCard { installs++ }
        compose.onNodeWithText("Install").performClick()
        assertEquals(1, installs)
    }

    @Test
    fun `a smaller phone is asked first and may install anyway`() {
        phoneWith(totalGib = 5.5, freeGib = 4.0)
        var installs = 0
        catalogCard { installs++ }
        compose.onNodeWithText("Install").performClick()
        assertEquals("asked, not installed", 0, installs)
        compose.onNodeWithText("This device may be too small for this model").assertExists()
        compose.onNodeWithText("this device reports 6 GB", substring = true).assertExists()
        compose.onNodeWithText("Install anyway").performClick()
        assertEquals(1, installs)
        assertTrue(compose.onAllNodesWithText("Install anyway").fetchSemanticsNodes().isEmpty())
    }
}
