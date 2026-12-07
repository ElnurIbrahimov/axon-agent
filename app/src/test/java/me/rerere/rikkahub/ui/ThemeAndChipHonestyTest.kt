package me.rerere.rikkahub.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 D7-02/D7-03/D7-07 - three UI honesty fixes that are only visible as behaviour, so they
 * are pinned at the source: a switch the platform cannot honour, diff colours that ignored the
 * app's own theme choice, and a chip with a dead click handler.
 */
class ThemeAndChipHonestyTest {

    @Test
    fun `dynamic colour is gated on API 31`() {
        val src = File("src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingThemePage.kt")
            .readText().replace("\r\n", "\n")
        assertTrue(
            "the Material You switch must use the shared capability policy",
            src.contains("enabled = availability.supported"),
        )
        val policy = File("src/main/java/me/rerere/rikkahub/ui/theme/ThemeAvailability.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "the shared policy must gate on API 31",
            policy.contains("sdkInt >= 31"),
        )
        val theme = File("src/main/java/me/rerere/rikkahub/ui/theme/Theme.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "the resolver must use the effective state, not the raw preference",
            theme.contains("availability.active"),
        )
    }

    @Test
    fun `diff colours follow the app mode`() {
        val src = File("src/main/java/me/rerere/rikkahub/ui/components/richtext/DiffView.kt")
            .readText().replace("\r\n", "\n")
        assertTrue(src.contains("LocalDarkMode.current"))
        assertFalse(
            "the system theme contradicts the in-app Light/Dark switch",
            src.contains("isSystemInDarkTheme"),
        )
    }

    @Test
    fun `a tag chip does something when tapped`() {
        val src = File("src/main/java/me/rerere/rikkahub/ui/components/ui/TagList.kt").readText().replace("\r\n", "\n")
        assertFalse(
            "an empty onClick makes a tap look accepted",
            src.contains("InputChip(onClick = {}"),
        )
        assertTrue(
            "tapping the chip body removes the tag",
            src.contains("onClick = { onValueChange(value.filter { it != tag.id }, tags) }"),
        )
    }

    @Test
    fun `chat width policy bounds before it fills and is shared`() {
        val layout = File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatLayout.kt").readText().replace("\r\n", "\n")
        val implementation = layout.substringAfter("internal fun Modifier.chatColumnWidth(): Modifier =")
        assertTrue(
            "widthIn must precede fillMaxWidth in the modifier chain",
            implementation.indexOf("widthIn(") < implementation.indexOf("fillMaxWidth()"),
        )
        assertTrue(
            "transcript uses the shared policy",
            File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatList.kt")
                .readText().replace("\r\n", "\n").contains("chatColumnWidth()"),
        )
        assertTrue(
            "composer uses the shared policy",
            File("src/main/java/me/rerere/rikkahub/ui/components/ai/ChatInput.kt")
                .readText().replace("\r\n", "\n").contains("chatColumnWidth()"),
        )
    }

    @Test
    fun `reasoning and branch controls expose accessibility state`() {
        val reasoning = File("src/main/java/me/rerere/rikkahub/ui/components/ai/ReasoningPicker.kt").readText().replace("\r\n", "\n")
        assertTrue(reasoning.contains("contentDescription = if (onlyIcon)"))
        assertTrue(reasoning.contains("stateDescription = reasoningLevel.label()"))
        val branch = File("src/main/java/me/rerere/rikkahub/ui/components/message/ChatMessageBranch.kt").readText().replace("\r\n", "\n")
        assertTrue(branch.contains("enabled = enabled && node.selectIndex > 0"))
        assertTrue(branch.contains("enabled = enabled && node.selectIndex < node.messages.lastIndex"))
    }

    @Test
    fun `the composer's thinking picker says it applies to every chat with the assistant, the room's does not`() {
        // The composer's picker writes the assistant's level (every chat with it); the room's
        // writes the room's own config, so it carries no such line.
        val picker = me.rerere.rikkahub.testsupport.SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/components/ai/ReasoningPicker.kt")
        assertTrue(me.rerere.rikkahub.testsupport.SourcePin.contains(picker, "scopeNote: String? = null,"))
        val input = me.rerere.rikkahub.testsupport.SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/components/ai/ChatInput.kt")
        val composerCall = input.substringAfter("ComposerPicker.Reasoning -> ReasoningPicker(").substringBefore("\n        )")
        assertTrue(composerCall, me.rerere.rikkahub.testsupport.SourcePin.contains(composerCall, "scopeNote = stringResource(R.string.reasoning_picker_scope_assistant),"))
        // The room's pickers live with its other parts of the chat page.
        val host = me.rerere.rikkahub.testsupport.SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/room/RoomChatHost.kt")
        val roomCall = host.substringAfter("if (room.showReasoning.value) {").substringBefore("\n    }\n")
        assertTrue(roomCall, roomCall.contains("ReasoningPicker("))
        assertTrue(roomCall, roomCall.contains("vm.setRoomReasoning(level)"))
        assertFalse(roomCall, roomCall.contains("scopeNote"))
    }
}
