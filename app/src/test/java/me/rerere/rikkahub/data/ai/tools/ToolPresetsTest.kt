package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolPresetsTest {
    private val allOptions: Set<LocalToolOption> =
        LocalToolOption::class.sealedSubclasses.mapNotNull { it.objectInstance }.toSet()

    @Test
    fun `the presets nest, each one strictly larger than the one before`() {
        for (hasNfc in listOf(true, false)) {
            val basic = ToolPreset.Basic.options(hasNfc)
            val phone = ToolPreset.PhoneControl.options(hasNfc)
            val everything = ToolPreset.Everything.options(hasNfc)
            assertTrue(phone.containsAll(basic))
            assertTrue(everything.containsAll(phone))
            assertTrue(phone.size > basic.size)
            assertTrue(everything.size > phone.size)
        }
    }

    @Test
    fun `Everything covers every option except the hidden ones`() {
        assertEquals(allOptions - HIDDEN_TOOL_OPTIONS, ToolPreset.Everything.options(hasNfc = true))
        assertEquals(
            allOptions - HIDDEN_TOOL_OPTIONS - LocalToolOption.Nfc,
            ToolPreset.Everything.options(hasNfc = false),
        )
    }

    @Test
    fun `no preset turns on a hidden option`() {
        for (preset in ToolPreset.entries) {
            assertTrue(preset.options(hasNfc = true).none { it in HIDDEN_TOOL_OPTIONS })
        }
    }

    @Test
    fun `Basic is the built-in and output switches`() {
        assertEquals(
            setOf(
                LocalToolOption.JavascriptEngine,
                LocalToolOption.TimeInfo,
                LocalToolOption.Weather,
                LocalToolOption.Clipboard,
                LocalToolOption.Tts,
                LocalToolOption.AskUser,
                LocalToolOption.Toast,
                LocalToolOption.Notification,
                LocalToolOption.Share,
            ),
            ToolPreset.Basic.options(hasNfc = true),
        )
    }

    @Test
    fun `Phone control drives the phone but leaves the powerful tools to Everything`() {
        val phone = ToolPreset.PhoneControl.options(hasNfc = true)
        listOf(
            LocalToolOption.ScreenAutomation,
            LocalToolOption.AppLauncher,
            LocalToolOption.SystemIntents,
            LocalToolOption.Files,
            LocalToolOption.Browser,
            LocalToolOption.CronJobs,
            LocalToolOption.Contacts,
            LocalToolOption.MediaPlayer,
        ).forEach { assertTrue("$it belongs to Phone control", it in phone) }
        listOf(
            LocalToolOption.Termux,
            LocalToolOption.Shizuku,
            LocalToolOption.Ssh,
            LocalToolOption.TelegramBot,
            LocalToolOption.McpControl,
            LocalToolOption.SkillImport,
            LocalToolOption.JsSkills,
            LocalToolOption.Workflows,
            LocalToolOption.SubAgents,
            LocalToolOption.SmsSend,
            LocalToolOption.Keystore,
            LocalToolOption.MediaGeneration,
        ).forEach { assertFalse("$it is only in Everything", it in phone) }
    }

    @Test
    fun `the switches of a preset read as that preset, in any order and with hidden entries`() {
        for (hasNfc in listOf(true, false)) {
            for (preset in ToolPreset.entries) {
                val saved = listOf(LocalToolOption.Study) + preset.options(hasNfc).reversed()
                assertEquals(preset, matchToolPreset(saved, hasNfc))
            }
        }
    }

    @Test
    fun `a hand-picked mix reads as Custom`() {
        val basic = ToolPreset.Basic.options(hasNfc = true)
        assertNull(matchToolPreset(basic - LocalToolOption.Toast, hasNfc = true))
        assertNull(matchToolPreset(basic + LocalToolOption.Termux, hasNfc = true))
        assertNull(matchToolPreset(emptyList(), hasNfc = true))
        assertNull(matchToolPreset(Assistant().localTools, hasNfc = true))
    }

    @Test
    fun `NFC only counts on a phone with the chip`() {
        val everythingWithoutNfc = ToolPreset.Everything.options(hasNfc = true) - LocalToolOption.Nfc
        assertNull(matchToolPreset(everythingWithoutNfc, hasNfc = true))
        assertEquals(ToolPreset.Everything, matchToolPreset(everythingWithoutNfc, hasNfc = false))
        val basicWithNfc = ToolPreset.Basic.options(hasNfc = false) + LocalToolOption.Nfc
        assertEquals(ToolPreset.Basic, matchToolPreset(basicWithNfc, hasNfc = false))
    }

    @Test
    fun `applying a preset changes only the switches and keeps every other field`() {
        val before = Assistant(
            name = "Sam",
            systemPrompt = "You help Dana plan the week.",
            toolSearchEnabled = false,
            localTools = listOf(LocalToolOption.Study, LocalToolOption.Termux, LocalToolOption.Toast),
        )

        val after = applyToolPreset(before, ToolPreset.Basic, hasNfc = true)

        assertEquals(ToolPreset.Basic.options(hasNfc = true) + LocalToolOption.Study, after.localTools.toSet())
        assertEquals(after.localTools.size, after.localTools.distinct().size)
        assertFalse("Basic leaves Tool search as it was", after.toolSearchEnabled)
        assertEquals(before, after.copy(localTools = before.localTools))
    }

    @Test
    fun `Phone control and Everything switch Tool search on, Basic never switches it off`() {
        val off = Assistant(name = "Leonie", toolSearchEnabled = false)
        assertTrue(applyToolPreset(off, ToolPreset.PhoneControl, hasNfc = true).toolSearchEnabled)
        assertTrue(applyToolPreset(off, ToolPreset.Everything, hasNfc = true).toolSearchEnabled)
        val on = Assistant(name = "Leonie", toolSearchEnabled = true)
        assertTrue(applyToolPreset(on, ToolPreset.Basic, hasNfc = true).toolSearchEnabled)
    }

    @Test
    fun `a preset applied then read back is the same preset`() {
        for (hasNfc in listOf(true, false)) {
            for (preset in ToolPreset.entries) {
                val applied = applyToolPreset(Assistant(name = "Sam"), preset, hasNfc)
                assertEquals(preset, matchToolPreset(applied.localTools, hasNfc))
            }
        }
    }

    @Test
    fun `on a phone without NFC a saved NFC entry is left alone`() {
        val before = Assistant(localTools = listOf(LocalToolOption.Nfc, LocalToolOption.Termux))

        val after = applyToolPreset(before, ToolPreset.Basic, hasNfc = false)

        assertTrue(LocalToolOption.Nfc in after.localTools)
        assertFalse(LocalToolOption.Termux in after.localTools)
    }
}
