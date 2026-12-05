package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * audit/rooms P3 - a whole round, proven with a fake speaker.
 *
 * No ChatService, no Android, no network: [RoomRoundRunner] talks to the transcript only through
 * [RoomRoundRunner.Hooks], so the cases that are hard to reproduce on a device (a peer passing, a
 * user stopping mid-round, a planner that tries to wake the same member twice) are plain tests.
 */
class RoomRoundRunnerTest {

    private val host = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val coder = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val writer = Uuid.parse("cccccccc-0000-0000-0000-000000000003")

    /** A transcript a fake speaker appends to, exactly like the real one does. */
    private class FakeChat {
        val messages = mutableListOf<UIMessage>(
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("plan the release")))
        )
        val passes = mutableListOf<Uuid>()
        val failures = mutableListOf<Uuid>()

        fun reply(member: Uuid, text: String, tokens: Int = 0) {
            messages += UIMessage(
                role = MessageRole.ASSISTANT,
                parts = if (text.isEmpty()) emptyList() else listOf(UIMessagePart.Text(text)),
                speakerId = member,
                usage = if (tokens == 0) null else TokenUsage(totalTokens = tokens),
            )
        }

        fun hooks(
            isStopped: () -> Boolean = { false },
            nextWake: (suspend (List<Uuid>, RoomWake, List<UIMessage>) -> RoomWake?)? = null,
            /** audit/2026-10-29 3.6 - which wakes' model call fails; they produce no message. */
            failsWhen: (RoomWake) -> Boolean = { false },
            speak: suspend (RoomWake) -> Unit,
        ) = RoomRoundRunner.Hooks(
            speak = { wake ->
                speak(wake)
                !failsWhen(wake)
            },
            transcript = { messages.toList() },
            onPass = { wake ->
                passes += wake.member
                messages += RoomPass.marker(wake.member)
            },
            onFail = { wake ->
                failures += wake.member
                messages += RoomPass.failureMarker(wake.member)
            },
            isStopped = isStopped,
            nextWake = nextWake,
        )
    }

    private fun plan(vararg members: Uuid) = members.mapIndexed { index, member ->
        RoomWake(
            member = member,
            isLast = index == members.lastIndex,
            reason = if (member == host) WakeReason.HOST else WakeReason.MENTIONED,
        )
    }

    @Test
    fun `three speakers answer in order and every turn is recorded`() = runBlocking {
        val chat = FakeChat()
        val spoken = mutableListOf<Uuid>()
        val outcome = RoomRoundRunner().run(
            plan(host, coder, writer),
            chat.hooks(speak = { wake ->
                spoken += wake.member
                chat.reply(wake.member, "${wake.member} speaking")
            }),
        )

        assertEquals(listOf(host, coder, writer), spoken)
        assertEquals(listOf(host, coder, writer), outcome.spoke)
        assertTrue(outcome.passed.isEmpty())
        assertFalse(outcome.stopped)
        assertEquals(4, chat.messages.size)
        // One post per wake: no stray messages.
        assertEquals(3, chat.messages.count { it.role == MessageRole.ASSISTANT })
    }

    @Test
    fun `a host offered PASS because others are due passes with a note, and the next wake runs`() = runBlocking {
        val chat = FakeChat()
        val spoken = mutableListOf<Uuid>()
        val outcome = RoomRoundRunner().run(
            listOf(
                RoomWake(host, isLast = false, reason = WakeReason.HOST, othersDue = true),
                RoomWake(coder, isLast = true, reason = WakeReason.MENTIONED),
            ),
            chat.hooks(speak = { wake ->
                spoken += wake.member
                chat.reply(wake.member, if (wake.member == host) "PASS: the coder knows this better" else "Ship it Friday.")
            }),
        )

        assertEquals(listOf(host, coder), spoken)
        assertEquals(listOf(host), outcome.passed)
        assertEquals(listOf(coder), outcome.spoke)
    }

    @Test
    fun `a wake that says nothing records a pass instead of a blank turn`() = runBlocking {
        val chat = FakeChat()
        val outcome = RoomRoundRunner().run(
            plan(host, coder, writer),
            chat.hooks(speak = { wake ->
                // The researcher in this scenario has nothing to add.
                if (wake.member != writer) chat.reply(wake.member, "I have something")
            }),
        )

        assertEquals(listOf(host, coder), outcome.spoke)
        assertEquals(listOf(writer), outcome.passed)
        assertEquals(listOf(writer), chat.passes)
        val marker = chat.messages.last()
        assertTrue(RoomPass.isMarker(marker))
        assertEquals(writer, marker.speakerId)
    }

    @Test
    fun `the sentinel counts as silence but a one-word answer does not`() = runBlocking {
        // audit/2026-10-29 3.1 - `PASS.` used to be read as the marker, so a member that
        // answered "Pass." had its answer deleted. The token is now <silent/>.
        val chat = FakeChat()
        val outcome = RoomRoundRunner().run(
            plan(host, coder),
            chat.hooks(speak = { wake ->
                if (wake.member == coder) {
                    chat.reply(coder, RoomPass.SILENT_SENTINEL)
                } else {
                    chat.reply(host, "on it")
                }
            }),
        )

        assertEquals(listOf(host), outcome.spoke)
        assertEquals(listOf(coder), outcome.passed)

        val answered = FakeChat()
        val spoken = RoomRoundRunner().run(
            plan(host, coder),
            answered.hooks(speak = { wake ->
                if (wake.member == coder) answered.reply(coder, "Pass.") else answered.reply(host, "on it")
            }),
        )
        assertEquals("a real answer is a turn, not silence", listOf(host, coder), spoken.spoke)
        assertTrue(spoken.passed.isEmpty())
    }

    @Test
    fun `a user stop between wakes ends the round cleanly`() = runBlocking {
        val chat = FakeChat()
        var stopped = false
        val outcome = RoomRoundRunner().run(
            plan(host, coder, writer),
            chat.hooks(
                isStopped = { stopped },
                speak = { wake ->
                    chat.reply(wake.member, "speaking")
                    // The user hits Stop while the host's turn is still on screen.
                    if (wake.member == host) stopped = true
                },
            ),
        )

        assertTrue(outcome.stopped)
        assertEquals(listOf(host), outcome.spoke)
        assertEquals(2, chat.messages.size)
    }

    @Test
    fun `the cap holds even when the plan hands over more wakes`() = runBlocking {
        val chat = FakeChat()
        val outcome = RoomRoundRunner().run(
            plan(host, coder, writer, Uuid.parse("dddddddd-0000-0000-0000-000000000004")),
            chat.hooks(speak = { wake -> chat.reply(wake.member, "speaking") }),
        )

        assertEquals(RoomScheduler.MAX_WAKES_PER_ROUND, outcome.wakes.size)
        assertEquals(3, chat.messages.count { it.role == MessageRole.ASSISTANT })
    }

    @Test
    fun `a plan that repeats a member is ignored the second time`() = runBlocking {
        val chat = FakeChat()
        val outcome = RoomRoundRunner().run(
            plan(host, coder, coder),
            chat.hooks(speak = { wake -> chat.reply(wake.member, "speaking") }),
        )

        assertEquals(listOf(host, coder), outcome.wakes.map { it.member })
        assertEquals(2, chat.messages.count { it.role == MessageRole.ASSISTANT })
    }

    @Test
    fun `host invites extends by exactly one wake when the host names a colleague`() = runBlocking {
        val chat = FakeChat()
        val outcome = RoomRoundRunner().run(
            listOf(RoomWake(host, isLast = false, reason = WakeReason.HOST)),
            chat.hooks(
                speak = { wake ->
                    if (wake.member == host) chat.reply(host, "I'll plan. @Coder check the migrations.")
                    else chat.reply(wake.member, "on it")
                },
                nextWake = { spoken, last, _ ->
                    if (last.reason != WakeReason.HOST) null
                    else RoomScheduler.addressedBy(
                        speakerReply = chat.messages.last().toText(),
                        mode = RoomMode.HOST_INVITES,
                        speaker = last.member,
                        host = host,
                        participants = listOf(coder, writer),
                        names = mapOf(host to "Aura", coder to "Coder", writer to "Writer"),
                        alreadySpoken = spoken,
                    )
                },
            ),
        )

        assertEquals(listOf(host, coder), outcome.wakes.map { it.member })
        assertEquals(WakeReason.INVITED, outcome.wakes.last().reason)
        assertTrue(outcome.wakes.last().isLast)
    }

    @Test
    fun `a wake that parks a tool for approval ends the round`() = runBlocking {
        val chat = FakeChat()
        val outcome = RoomRoundRunner().run(
            plan(host, coder, writer),
            chat.hooks(speak = { wake ->
                if (wake.member == host) {
                    // The host asks for a tool the user has to approve.
                    chat.messages += UIMessage(
                        role = MessageRole.ASSISTANT,
                        speakerId = host,
                        parts = listOf(
                            UIMessagePart.Tool(
                                toolCallId = "c1",
                                toolName = "ssh_exec",
                                input = "{}",
                                approvalState = ToolApprovalState.Pending,
                            )
                        ),
                    )
                } else {
                    chat.reply(wake.member, "speaking")
                }
            }),
        )

        assertEquals(listOf(host), outcome.wakes.map { it.member })
        assertTrue(outcome.pendingApproval)
        assertFalse("a parked approval is not a user stop", outcome.stopped)
        assertEquals(1, outcome.spoke.size)
    }

    @Test
    fun `an extension that repeats a member is dropped`() = runBlocking {
        val chat = FakeChat()
        val outcome = RoomRoundRunner().run(
            listOf(RoomWake(host, isLast = false, reason = WakeReason.HOST)),
            chat.hooks(
                speak = { wake -> chat.reply(wake.member, "speaking") },
                // A buggy planner that asks for the host again must not create a loop.
                nextWake = { _, _, _ -> RoomWake(host, isLast = true, reason = WakeReason.INVITED) },
            ),
        )

        assertEquals(listOf(host), outcome.wakes.map { it.member })
        assertEquals(2, chat.messages.size)
    }
    @Test
    fun `a failed call is neither speech nor silence`() = runBlocking {
        // audit/2026-10-29 3.6 - a model error leaves the transcript unchanged, which is the
        // same shape as a silent wake. The old runner recorded it as a pass, so the round strip
        // said "1 passed" for a 500 and the member looked like it had chosen to say nothing.
        val chat = FakeChat()
        val outcome = RoomRoundRunner().run(
            plan(host, coder, writer),
            chat.hooks(
                failsWhen = { wake -> wake.member == coder },
                speak = { wake -> chat.reply(wake.member, "on it") },
            ),
        )

        assertEquals(listOf(host, writer), outcome.spoke)
        assertEquals(listOf(coder), outcome.failed)
        assertTrue("a failure is not a pass", outcome.passed.isEmpty())
        assertEquals(listOf(coder), chat.failures)
        // The round continues: one member's provider error does not cancel the others.
        assertEquals(3, outcome.wakes.size)
        assertTrue(chat.messages.any { RoomPass.isFailure(it) && it.speakerId == coder })
    }

    @Test
    fun `Pass with a full stop is silence only where the wake offered PASS`() = runBlocking {
        val chat = FakeChat()
        // coder was addressed by the owner (no PASS offered): "Pass." is its answer. writer was
        // woken because the floor was open (PASS offered): the same text is silence.
        val wakes = listOf(
            RoomWake(member = host, isLast = false, reason = WakeReason.HOST),
            RoomWake(member = coder, isLast = false, reason = WakeReason.MENTIONED),
            RoomWake(member = writer, isLast = true, reason = WakeReason.OPEN_FLOOR),
        )
        val outcome = RoomRoundRunner().run(
            wakes,
            chat.hooks(speak = { wake ->
                chat.reply(wake.member, if (wake.member == host) "on it" else "Pass.")
            }),
        )

        assertEquals(listOf(host, coder), outcome.spoke)
        assertEquals(listOf(writer), outcome.passed)
    }

    // ---- audit/2026-10-29 room-7: the token ceiling ----

    @Test
    fun `one token under the ceiling still allows the next wake`() = runBlocking {
        // Decisive against a counter that adds a turn twice: 2 * (cap - 1) would stop the round,
        // while the honest sum leaves 2 tokens of headroom for exactly one more wake.
        val chat = FakeChat()
        val spoken = mutableListOf<Uuid>()
        val outcome = RoomRoundRunner().run(
            plan(host, coder),
            chat.hooks(speak = { wake ->
                spoken += wake.member
                chat.reply(wake.member, "answer", tokens = RoomScheduler.MAX_ROUND_TOKENS - 1)
            }),
        )
        assertEquals(listOf(host, coder), spoken)
        assertTrue("the second wake pushes it over", outcome.budgetExhausted)
    }

    @Test
    fun `a wake that alone spends the whole budget ends the round`() = runBlocking {
        val chat = FakeChat()
        val spoken = mutableListOf<Uuid>()
        val outcome = RoomRoundRunner().run(
            plan(host, coder, writer),
            chat.hooks(speak = { wake ->
                spoken += wake.member
                chat.reply(wake.member, "answer", tokens = RoomScheduler.MAX_ROUND_TOKENS)
            }),
        )
        assertEquals("the ceiling is checked after each wake", listOf(host), spoken)
        assertTrue("the stop must be its own outcome", outcome.budgetExhausted)
        assertFalse("the user did not ask for this stop", outcome.stopped)
    }

    @Test
    fun `a round under the budget runs to the end`() = runBlocking {
        val chat = FakeChat()
        val spoken = mutableListOf<Uuid>()
        val outcome = RoomRoundRunner().run(
            plan(host, coder, writer),
            chat.hooks(speak = { wake ->
                spoken += wake.member
                chat.reply(wake.member, "answer", tokens = 100)
            }),
        )
        assertEquals(3, spoken.size)
        assertFalse(outcome.budgetExhausted)
    }

    @Test
    fun `a pass still counts against the budget`() = runBlocking {
        val chat = FakeChat()
        val spoken = mutableListOf<Uuid>()
        // The call that decides to pass is paid for, so silence is not free.
        val outcome = RoomRoundRunner().run(
            plan(host, coder, writer),
            chat.hooks(speak = { wake ->
                spoken += wake.member
                chat.reply(wake.member, "", tokens = RoomScheduler.MAX_ROUND_TOKENS + 1)
            }),
        )
        assertEquals("the round stops after the first silent turn", 1, spoken.size)
        assertTrue(outcome.budgetExhausted)
    }

}
