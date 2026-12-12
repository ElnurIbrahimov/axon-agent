package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import android.content.pm.PackageInfo
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.pebbletemplates.pebble.PebbleEngine
import javax.crypto.KeyGenerator
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.data.model.Assistant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * whisper_status before Termux can run anything: what the real tool reports for the assistant's
 * Termux switch and whether the Termux app is installed. Its shell probes (whisper-cli, the model)
 * need a live Termux and run only on the phone; here Termux is absent or not yet allowed, so the
 * report must list every step that is still missing and never claim it is ready.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WhisperStatusToolTest {

    private class Memory : DataStore<Preferences> {
        val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(state.value).also { state.value = it }
    }

    private val app: Application = RuntimeEnvironment.getApplication()
    private val scope = AppScope()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Before
    fun setUp() {
        startKoin { modules(module { single { PebbleEngine.Builder().build() } }) }
    }

    @After
    fun tearDown() {
        scope.cancel()
        stopKoin()
    }

    /** The report the real tool returns for an assistant with or without its Termux switch. */
    private fun status(termuxSwitchOn: Boolean): JsonObject {
        val store = SettingsStore(app, scope, Memory(), SecretKeyProvider { key })
        val assistant = Assistant(localTools = if (termuxSwitchOn) listOf(LocalToolOption.Termux) else emptyList())
        store.settingsFlow.value = Settings(assistantId = assistant.id, assistants = listOf(assistant))
        val parts = runBlocking { whisperStatusTool(app, store).execute(JsonObject(emptyMap())) }
        return Json.parseToJsonElement((parts.single() as UIMessagePart.Text).text).jsonObject
    }

    private fun JsonObject.flag(name: String) = getValue(name).jsonPrimitive.boolean
    private fun JsonObject.missing() = getValue("missing_steps").jsonArray.map { it.jsonPrimitive.content }

    private fun installTermux() {
        shadowOf(app.packageManager).installPackage(PackageInfo().apply { packageName = "com.termux" })
    }

    @Test fun `switch off and no Termux app lists every step`() {
        val report = status(termuxSwitchOn = false)
        assertFalse(report.flag("termux_enabled_in_assistant"))
        assertFalse(report.flag("termux_app_installed"))
        assertFalse(report.flag("ready_to_transcribe"))
        assertEquals(listOf("enable_termux_toggle", "install_termux", "install_whisper", "download_model"), report.missing())
        assertEquals(JsonNull, report["whisper_cli_path"])
        assertEquals(JsonNull, report["model_path"])
    }

    @Test fun `switch on without the Termux app asks for the app, whisper and a model`() {
        val report = status(termuxSwitchOn = true)
        assertTrue(report.flag("termux_enabled_in_assistant"))
        assertFalse(report.flag("termux_app_installed"))
        assertFalse(report.flag("ready_to_transcribe"))
        assertEquals(listOf("install_termux", "install_whisper", "download_model"), report.missing())
    }

    @Test fun `Termux installed but not allowed to run commands is not ready and probes nothing`() {
        installTermux()
        val report = status(termuxSwitchOn = true)
        assertTrue(report.flag("termux_app_installed"))
        assertFalse("no whisper-cli is claimed without a probe", report.flag("whisper_cli_installed"))
        assertFalse(report.flag("model_present"))
        assertFalse(report.flag("ready_to_transcribe"))
        assertEquals(listOf("install_whisper", "download_model"), report.missing())
    }

    @Test fun `the report carries both install commands, the model one for the tiny model`() {
        val commands = status(termuxSwitchOn = false).getValue("install_commands").jsonObject
        assertTrue(commands.getValue("build_whisper_from_source").jsonPrimitive.content.contains("whisper.cpp"))
        assertTrue(commands.getValue("download_tiny_model").jsonPrimitive.content.endsWith("/ggml-tiny.bin"))
    }
}
