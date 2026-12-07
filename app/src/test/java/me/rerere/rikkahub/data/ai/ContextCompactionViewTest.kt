package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ShellRisk
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationCompaction
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.uuid.Uuid

class ContextCompactionViewTest {
    @Test
    fun `compacted view preserves original nodes and replaces only model prefix`() {
        val nodes = listOf("one", "two", "three", "four").map { text ->
            MessageNode(messages = listOf(UIMessage.user(text)))
        }
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = nodes,
        )
        val compaction = ConversationCompaction(
            conversationId = conversation.id,
            summary = "summary of one and two",
            tailStartNodeId = nodes[2].id,
            sourceEndNodeId = nodes[1].id,
            summaryModelId = Uuid.random(),
            isAuto = true,
            sourceTokenEstimate = 100,
            createdAt = Instant.now(),
        )

        val view = ContextCompactionView.build(conversation, compaction)

        assertEquals(listOf("summary of one and two", "three", "four"), view.messages.map { it.toText().removePrefix(ContextCompactionView.SUMMARY_HEADER) })
        assertEquals(4, conversation.messageNodes.size)
        conversation.messageNodes.zip(nodes).forEach { (actual, original) ->
            assertSame(original, actual)
        }
    }

    private val standupMessage = UIMessage(
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text("Morning standup.\n\nOverdue: Call the dentist")),
        appOrigin = me.rerere.rikkahub.room.RoomDaily.STANDUP_ORIGIN,
    )

    /**
     * Wave 6 (Important 2): a room's summary is made without the app's standup rounds (the standup
     * and the members' replies to it), so a room later bridged to someone else holds none of his day.
     */
    @Test
    fun `a bridged room's summary input leaves out standups and their replies`() {
        val messages = listOf(
            UIMessage.user("plan the week"), UIMessage.assistant("On it."),
            standupMessage, UIMessage.assistant("Morning! Don't forget the dentist."), UIMessage.assistant("And the invoice."),
            UIMessage.user("book the flights"), UIMessage.assistant("Booked."),
        )
        val room = Conversation(
            assistantId = Uuid.random(), roomMode = me.rerere.rikkahub.room.RoomMode.OPEN_FLOOR,
            messageNodes = messages.map { MessageNode(messages = listOf(it)) },
        )
        // A room bridged to someone else's chat: no standup rounds in its summary.
        val input = me.rerere.rikkahub.service.chat.roomSummaryInput(messages, room, bridged = true).map { it.toText() }
        assertEquals(listOf("plan the week", "On it.", "book the flights", "Booked."), input)
        // A later slice that starts after the standup still leaves its replies out.
        val slice = me.rerere.rikkahub.service.chat.roomSummaryInput(messages.subList(4, 7), room, bridged = true).map { it.toText() }
        assertEquals(listOf("book the flights", "Booked."), slice)
        // Wave 8 (ruling 3): his own room keeps its standup context in its summary.
        assertEquals("his own room keeps them", messages.size, me.rerere.rikkahub.service.chat.roomSummaryInput(messages, room, bridged = false).size)
        val plain = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())
        assertEquals("a 1:1 chat is summarised as it is", messages.size, me.rerere.rikkahub.service.chat.roomSummaryInput(messages, plain, bridged = true).size)
    }

    /**
     * Wave 6 (Important 2): a summary already stored over a standup is left out of someone else's
     * turn in a bridged room; the kept tail still goes. A summary over no standup stays.
     */
    @Test
    fun `a stored summary over a standup is left out of others' turns`() {
        val nodes = listOf(UIMessage.user("plan the week"), standupMessage, UIMessage.assistant("Don't forget the dentist."), UIMessage.user("what's on today?"))
            .map { MessageNode(messages = listOf(it)) }
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = nodes)
        val compaction = ConversationCompaction(
            conversationId = conversation.id, summary = "He has a dentist call overdue.", tailStartNodeId = nodes[3].id,
            sourceEndNodeId = nodes[2].id, summaryModelId = Uuid.random(), isAuto = true, sourceTokenEstimate = 100, createdAt = Instant.now(),
        )
        val view = ContextCompactionView.build(conversation, compaction)
        val theirs = ContextCompactionView.withoutStandupSummary(view.messages, view, conversation).map { it.toText() }
        assertEquals(listOf("what's on today?"), theirs)

        val clean = Conversation(assistantId = Uuid.random(), messageNodes = listOf(UIMessage.user("plan the week"), UIMessage.assistant("ok"), UIMessage.user("next")).map { MessageNode(messages = listOf(it)) })
        val cleanView = ContextCompactionView.build(clean, compaction.copy(conversationId = clean.id, tailStartNodeId = clean.messageNodes[2].id, sourceEndNodeId = clean.messageNodes[1].id))
        assertEquals(cleanView.messages, ContextCompactionView.withoutStandupSummary(cleanView.messages, cleanView, clean))
    }

    @Test
    fun `stale boundary falls back to complete original context`() {
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(MessageNode(messages = listOf(UIMessage.user("original")))),
        )
        val stale = ConversationCompaction(
            conversationId = conversation.id,
            summary = "stale summary",
            tailStartNodeId = Uuid.random(),
            sourceEndNodeId = Uuid.random(),
            summaryModelId = Uuid.random(),
            isAuto = true,
            sourceTokenEstimate = 100,
            createdAt = Instant.now(),
        )

        val view = ContextCompactionView.build(conversation, stale)

        assertEquals(listOf("original"), view.messages.map { it.toText().removePrefix(ContextCompactionView.SUMMARY_HEADER) })
        assertEquals(null, view.compaction)
    }

    @Test
    fun `generation result appends reply without persisting synthetic summary`() {
        val nodes = listOf("one", "two", "three", "four").map { text ->
            MessageNode(messages = listOf(UIMessage.user(text)))
        }
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = nodes,
        )
        val view = ContextCompactionView.build(
            conversation = conversation,
            compaction = ConversationCompaction(
                conversationId = conversation.id,
                summary = "summary of one and two",
                tailStartNodeId = nodes[2].id,
                sourceEndNodeId = nodes[1].id,
                summaryModelId = Uuid.random(),
                isAuto = false,
                sourceTokenEstimate = 100,
                createdAt = Instant.now(),
            ),
        )
        val reply = UIMessage.assistant("answer")

        val merged = ContextCompactionView.mergeGeneratedMessages(
            conversation = conversation,
            generatedMessages = view.messages + reply,
            inputSize = view.messages.size,
        )

        assertEquals(listOf("one", "two", "three", "four", "answer"), merged.currentMessages.map { it.toText() })
        nodes.forEachIndexed { index, original -> assertSame(original, merged.messageNodes[index]) }
    }

    @Test
    fun `generation result can update raw tail without touching compacted prefix`() {
        val nodes = listOf("one", "two", "three").map { text ->
            MessageNode(messages = listOf(UIMessage.user(text)))
        }
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = nodes,
        )
        val view = ContextCompactionView.build(
            conversation = conversation,
            compaction = ConversationCompaction(
                conversationId = conversation.id,
                summary = "summary",
                tailStartNodeId = nodes[2].id,
                sourceEndNodeId = nodes[1].id,
                summaryModelId = Uuid.random(),
                isAuto = true,
                sourceTokenEstimate = 100,
                createdAt = Instant.now(),
            ),
        )
        val updatedTail = nodes[2].currentMessage.copy(parts = listOf(me.rerere.ai.ui.UIMessagePart.Text("updated three")))

        val merged = ContextCompactionView.mergeGeneratedMessages(
            conversation = conversation,
            generatedMessages = listOf(view.messages.first(), updatedTail),
            inputSize = view.messages.size,
        )

        assertEquals(listOf("one", "two", "updated three"), merged.currentMessages.map { it.toText() })
        assertSame(nodes[0], merged.messageNodes[0])
        assertSame(nodes[1], merged.messageNodes[1])
    }

    @Test
    fun `message boundary compaction keeps all 55 raw tool results after summary`() {
        val userNode = MessageNode(messages = listOf(UIMessage.user("research")))
        val tools = (1..55).map { index ->
            UIMessagePart.Tool(
                toolCallId = "call-$index",
                toolName = "search-$index",
                input = "query-$index",
                output = listOf(UIMessagePart.Text("result-$index")),
            )
        }
        val toolNode = MessageNode(
            messages = listOf(UIMessage(role = me.rerere.ai.core.MessageRole.ASSISTANT, parts = tools))
        )
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(userNode, toolNode),
        )
        val report = ContextCompactionPlanner.rawContextRetentionReport(
            listOf(toolNode.currentMessage)
        )
        val compaction = ConversationCompaction(
            conversationId = conversation.id,
            summary = "summary of research request\n\n$report",
            tailStartNodeId = toolNode.id,
            sourceEndNodeId = userNode.id,
            summaryModelId = Uuid.random(),
            isAuto = true,
            sourceTokenEstimate = 10_000,
            createdAt = Instant.now(),
        )

        val view = ContextCompactionView.build(conversation, compaction)
        val retainedTools = view.messages
            .flatMap { it.parts }
            .filterIsInstance<UIMessagePart.Tool>()

        assertEquals(55, retainedTools.size)
        (1..55).forEach { index ->
            val retained = retainedTools.single { it.toolCallId == "call-$index" }
            assertEquals("result-$index", (retained.output.single() as UIMessagePart.Text).text)
        }
        assertTrue(view.messages.first().toText().contains("completed_tool_calls=55"))
    }

    @Test
    fun `build falls back to sourceEndIndex plus one when tailStartNodeId is missing`() {
        val nodes = listOf("one", "two", "three").map { text ->
            MessageNode(messages = listOf(UIMessage.user(text)))
        }
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = nodes,
        )
        val compaction = ConversationCompaction(
            conversationId = conversation.id,
            summary = "summary of one",
            tailStartNodeId = Uuid.random(), // not present in the conversation
            sourceEndNodeId = nodes[0].id,
            summaryModelId = Uuid.random(),
            isAuto = true,
            sourceTokenEstimate = 100,
            createdAt = Instant.now(),
        )

        val view = ContextCompactionView.build(conversation, compaction)

        assertEquals(compaction, view.compaction)
        assertEquals(1, view.rawTailStartIndex)
        assertEquals(listOf("summary of one", "two", "three"), view.messages.map { it.toText().removePrefix(ContextCompactionView.SUMMARY_HEADER) })
    }

    @Test
    fun `compactedPrefixUnchanged is true for mutations confined to the raw tail`() {
        val nodes = listOf("one", "two", "three").map { text ->
            MessageNode(messages = listOf(UIMessage.user(text)))
        }
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = nodes,
        )
        val compaction = ConversationCompaction(
            conversationId = conversation.id,
            summary = "summary",
            tailStartNodeId = nodes[1].id,
            sourceEndNodeId = nodes[0].id,
            summaryModelId = Uuid.random(),
            isAuto = true,
            sourceTokenEstimate = 100,
            createdAt = Instant.now(),
        )

        // tail node edited: a new selected message on nodes[1]
        val tailEdited = nodes.toMutableList().apply {
            this[1] = nodes[1].copy(
                messages = nodes[1].messages + UIMessage.user("two edited"),
                selectIndex = 1,
            )
        }
        assertTrue(ContextCompactionView.compactedPrefixUnchanged(compaction, nodes, tailEdited))

        // tail node deleted
        val tailDeleted = listOf(nodes[0], nodes[2])
        assertTrue(ContextCompactionView.compactedPrefixUnchanged(compaction, nodes, tailDeleted))

        // nodes appended
        val appended = nodes + MessageNode(messages = listOf(UIMessage.user("four")))
        assertTrue(ContextCompactionView.compactedPrefixUnchanged(compaction, nodes, appended))
    }

    @Test
    fun `buildForRange clips the tail and keeps the summary at index 0`() {
        val nodes = listOf("one", "two", "three", "four", "five").map { text ->
            MessageNode(messages = listOf(UIMessage.user(text)))
        }
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = nodes,
        )
        val compaction = ConversationCompaction(
            conversationId = conversation.id,
            summary = "summary of one and two",
            tailStartNodeId = nodes[2].id,
            sourceEndNodeId = nodes[1].id,
            summaryModelId = Uuid.random(),
            isAuto = true,
            sourceTokenEstimate = 100,
            createdAt = Instant.now(),
        )

        // Regenerating node index 3 ("four"): the range should stop before it.
        val view = ContextCompactionView.buildForRange(conversation, compaction, endExclusive = 3)

        assertEquals(2, view!!.rawTailStartIndex)
        assertEquals(listOf("summary of one and two", "three"), view.messages.map { it.toText().removePrefix(ContextCompactionView.SUMMARY_HEADER) })
    }

    @Test
    fun `buildForRange returns null when the compaction does not resolve`() {
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(MessageNode(messages = listOf(UIMessage.user("original")))),
        )
        val stale = ConversationCompaction(
            conversationId = conversation.id,
            summary = "stale summary",
            tailStartNodeId = Uuid.random(),
            sourceEndNodeId = Uuid.random(),
            summaryModelId = Uuid.random(),
            isAuto = true,
            sourceTokenEstimate = 100,
            createdAt = Instant.now(),
        )

        assertEquals(null, ContextCompactionView.buildForRange(conversation, stale, endExclusive = 1))
        assertEquals(null, ContextCompactionView.buildForRange(conversation, null, endExclusive = 1))
    }

    @Test
    fun `buildForRange returns null when endExclusive is inside the compacted prefix`() {
        val nodes = listOf("one", "two", "three", "four").map { text ->
            MessageNode(messages = listOf(UIMessage.user(text)))
        }
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = nodes,
        )
        val compaction = ConversationCompaction(
            conversationId = conversation.id,
            summary = "summary of one and two",
            tailStartNodeId = nodes[2].id,
            sourceEndNodeId = nodes[1].id,
            summaryModelId = Uuid.random(),
            isAuto = true,
            sourceTokenEstimate = 100,
            createdAt = Instant.now(),
        )

        // endExclusive = 1 lands inside the compacted prefix (rawTailStartIndex is 2).
        assertEquals(null, ContextCompactionView.buildForRange(conversation, compaction, endExclusive = 1))
    }

    @Test
    fun `merging a regenerate result adds the reply as a variant of the boundary node`() {
        val nodes = listOf("one", "two", "three", "four", "five").map { text ->
            MessageNode(messages = listOf(UIMessage.user(text)))
        }
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = nodes,
        )
        val compaction = ConversationCompaction(
            conversationId = conversation.id,
            summary = "summary of one and two",
            tailStartNodeId = nodes[2].id,
            sourceEndNodeId = nodes[1].id,
            summaryModelId = Uuid.random(),
            isAuto = true,
            sourceTokenEstimate = 100,
            createdAt = Instant.now(),
        )
        // endExclusive = 3 regenerates node 3 ("four"): context is [summary, three].
        val view = ContextCompactionView.buildForRange(conversation, compaction, endExclusive = 3)!!
        val reply = UIMessage.assistant("regenerated four")

        val merged = ContextCompactionView.mergeGeneratedMessages(
            conversation = conversation,
            generatedMessages = view.messages + reply,
            inputSize = view.messages.size,
            versionOfNodeId = nodes[3].id,
        )

        // The regenerated reply lands as a new variant on node 3, not appended at the end.
        assertEquals(5, merged.messageNodes.size)
        val regeneratedNode = merged.messageNodes[3]
        assertEquals(listOf("four", "regenerated four"), regeneratedNode.messages.map { it.toText() })
        assertEquals(1, regeneratedNode.selectIndex)
        // The context node and the node after are untouched.
        assertSame(nodes[2], merged.messageNodes[2])
        assertSame(nodes[4], merged.messageNodes[4])
        // The synthetic summary never becomes a node.
        assertTrue(merged.messageNodes.none { node -> node.messages.any { it.id == view.messages.first().id } })
    }

    @Test
    fun `two build calls on the same compaction produce identical summary message identity`() {
        val nodes = listOf("one", "two", "three").map { text ->
            MessageNode(messages = listOf(UIMessage.user(text)))
        }
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = nodes,
        )
        val compaction = ConversationCompaction(
            conversationId = conversation.id,
            summary = "summary",
            tailStartNodeId = nodes[1].id,
            sourceEndNodeId = nodes[0].id,
            summaryModelId = Uuid.random(),
            isAuto = true,
            sourceTokenEstimate = 100,
            createdAt = Instant.now(),
        )

        val first = ContextCompactionView.build(conversation, compaction).messages.first()
        val second = ContextCompactionView.build(conversation, compaction).messages.first()

        assertEquals(first.id, second.id)
        assertEquals(first.createdAt, second.createdAt)
    }

    @Test
    fun `entire-context compaction keeps the latest request word for word after a synthetic summary`() {
        val request = "Rename every file in /docs to kebab-case and keep the extensions."
        val nodes = listOf(
            UIMessage.user("earlier question"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = "call-1",
                        toolName = "list_files",
                        input = "{}",
                        output = listOf(UIMessagePart.Text("a.md b.md")),
                    ),
                ),
            ),
            UIMessage.user(request),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = "call-2",
                        toolName = "rename_file",
                        input = "{\"from\":\"a.md\"}",
                        output = listOf(UIMessagePart.Text("x".repeat(4_000))),
                    ),
                ),
            ),
        ).map { it.toMessageNode() }
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = nodes)

        // The same steps the controller takes for a context-limit retry: no tool calls kept,
        // a tight tail budget, then the boundary stored as source end / tail start node ids.
        val boundary = ContextCompactionPlanner.automaticTailStartIndex(
            messages = conversation.currentMessages,
            rawTailStartIndex = 0,
            keepRecentToolCalls = 0,
            maxTailTokens = 1,
        )
        val compaction = ConversationCompaction(
            conversationId = conversation.id,
            summary = "summary",
            tailStartNodeId = nodes.getOrNull(boundary)?.id,
            sourceEndNodeId = nodes[boundary - 1].id,
            summaryModelId = Uuid.random(),
            isAuto = true,
            sourceTokenEstimate = 100,
            createdAt = Instant.now(),
        )

        val view = ContextCompactionView.build(conversation, compaction)

        assertTrue(view.messages.first().isSynthetic)
        // The summary reads as the app's notes.
        assertEquals(ContextCompactionView.SUMMARY_HEADER + "summary", view.messages.first().toText())
        val realUser = view.messages.single { it.role == MessageRole.USER && !it.isSynthetic }
        assertEquals(request, realUser.toText())
    }

    @Test
    fun `compactedPrefixUnchanged is false when the compacted prefix itself changes`() {
        val nodes = listOf("zero", "one", "two", "three").map { text ->
            MessageNode(messages = listOf(UIMessage.user(text)))
        }
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = nodes,
        )
        val compaction = ConversationCompaction(
            conversationId = conversation.id,
            summary = "summary",
            tailStartNodeId = nodes[2].id,
            sourceEndNodeId = nodes[1].id,
            summaryModelId = Uuid.random(),
            isAuto = true,
            sourceTokenEstimate = 100,
            createdAt = Instant.now(),
        )

        // prefix node's selected message changes (source-end node itself)
        val prefixEdited = nodes.toMutableList().apply {
            this[1] = nodes[1].copy(
                messages = nodes[1].messages + UIMessage.user("one edited"),
                selectIndex = 1,
            )
        }
        assertFalse(ContextCompactionView.compactedPrefixUnchanged(compaction, nodes, prefixEdited))

        // a prefix node other than the source-end node is deleted
        val prefixDeleted = listOf(nodes[0], nodes[1], nodes[2], nodes[3]).filterNot { it.id == nodes[0].id }
        assertFalse(ContextCompactionView.compactedPrefixUnchanged(compaction, nodes, prefixDeleted))

        // source-end node absent from after
        val sourceEndGone = listOf(nodes[0], nodes[2], nodes[3])
        assertFalse(ContextCompactionView.compactedPrefixUnchanged(compaction, nodes, sourceEndGone))
    }

    @Test
    fun `mergeGeneratedMessages matches the old nested-scan algorithm on a large history`() {
        val nodeCount = 3000
        val tailSize = 300
        val nodes = (0 until nodeCount).map { i ->
            MessageNode(messages = listOf(UIMessage.user("node-$i")))
        }
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = nodes,
        )
        val tailStartIndex = nodeCount - tailSize
        val compaction = ConversationCompaction(
            conversationId = conversation.id,
            summary = "summary of large history",
            tailStartNodeId = nodes[tailStartIndex].id,
            sourceEndNodeId = nodes[tailStartIndex - 1].id,
            summaryModelId = Uuid.random(),
            isAuto = true,
            sourceTokenEstimate = 100_000,
            createdAt = Instant.now(),
        )
        val view = ContextCompactionView.build(conversation, compaction)
        assertEquals(tailSize + 1, view.messages.size)

        // Update case: a few tail messages come back with different content but the same id.
        val updateGenerated = view.messages.mapIndexed { index, message ->
            if (index == 1 || index == tailSize / 2 || index == tailSize) {
                message.copy(parts = listOf(UIMessagePart.Text(message.toText() + " updated")))
            } else {
                message
            }
        }
        assertMergeMatchesOldAlgorithm(conversation, view, updateGenerated)

        // Append case: the unchanged tail plus a brand new assistant reply.
        val appendGenerated = view.messages + UIMessage.assistant("brand new reply")
        assertMergeMatchesOldAlgorithm(conversation, view, appendGenerated)

        // Regenerate-boundary case: regenerate a node in the middle of the tail.
        val regenerateEndExclusive = tailStartIndex + tailSize / 2
        val regenerateView = ContextCompactionView.buildForRange(conversation, compaction, regenerateEndExclusive)!!
        val regenerateGenerated = regenerateView.messages + UIMessage.assistant("regenerated reply")
        assertMergeMatchesOldAlgorithm(conversation, regenerateView, regenerateGenerated, nodes[regenerateEndExclusive].id)
    }

    private fun assertMergeMatchesOldAlgorithm(
        conversation: Conversation,
        view: CompactedMessageView,
        generatedMessages: List<UIMessage>,
        versionOfNodeId: Uuid? = null,
    ) {
        val expected = oldMergeGeneratedMessages(conversation, view, generatedMessages)
        val actual = ContextCompactionView.mergeGeneratedMessages(conversation, generatedMessages, view.messages.size, versionOfNodeId)
        // Compare messages + selectIndex per node, not MessageNode.id: a freshly appended node's
        // id is Uuid.random() (see toMessageNode()), so two independently computed appends -
        // even from the exact same algorithm - never share an id. That randomness is orthogonal
        // to whether the merge logic itself is equivalent.
        assertEquals(
            expected.messageNodes.map { it.messages to it.selectIndex },
            actual.messageNodes.map { it.messages to it.selectIndex },
        )
    }

    /**
     * Reference copy of the nested per-message scan `mergeGeneratedMessages` used before issue
     * #109's HashMap lookup, which placed a new message by its place in the list. On a list that
     * lines up with the chat the by-id write-back must give the same chat.
     */
    private fun oldMergeGeneratedMessages(
        conversation: Conversation,
        view: CompactedMessageView,
        generatedMessages: List<UIMessage>,
    ): Conversation {
        val inputSize = view.messages.size
        val nodes = conversation.messageNodes.toMutableList()
        generatedMessages.forEachIndexed { index, message ->
            val nodeIndex = nodes.indexOfFirst { node ->
                node.messages.any { it.id == message.id }
            }
            if (nodeIndex >= 0) {
                val node = nodes[nodeIndex]
                val messageIndex = node.messages.indexOfFirst { it.id == message.id }
                val replacement = ContextCompactionPresentation.preserveDisplayTools(
                    previous = node.messages[messageIndex],
                    replacement = message,
                )
                if (node.messages[messageIndex] != replacement) {
                    nodes[nodeIndex] = node.copy(
                        messages = node.messages.toMutableList().apply {
                            this[messageIndex] = replacement
                        },
                    )
                }
            } else if (index >= inputSize) {
                val boundaryNodeIndex = view.rawTailStartIndex + index - 1
                if (boundaryNodeIndex <= nodes.lastIndex) {
                    val node = nodes[boundaryNodeIndex]
                    val newMessages = node.messages + message
                    nodes[boundaryNodeIndex] = node.copy(
                        messages = newMessages,
                        selectIndex = newMessages.lastIndex,
                    )
                } else {
                    nodes += message.toMessageNode()
                }
            }
        }

        return conversation.copy(messageNodes = nodes)
    }

    @Test
    fun `a request folded into the summary comes back after it, as stored`() {
        val request = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("book the flight")))
        val work = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("searching")))
        val tail = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("still going"))))
        assertEquals(listOf(request), ContextCompactionView.latestRequestIfCompacted(listOf(request, work), tail))
        // A tail that has its own request needs nothing.
        assertEquals(emptyList<UIMessage>(), ContextCompactionView.latestRequestIfCompacted(listOf(request), listOf(request)))
    }

    /** A page read whose call started at [startedAt], with his "I trust this chat" at [trustedAt] when given. */
    private fun pageRead(startedAt: Long, trustedAt: Long? = null) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(
            UIMessagePart.Tool(
                toolCallId = "page$startedAt", toolName = "web_fetch", input = "{}",
                output = listOf(UIMessagePart.Text("text Dana")), executionStartedAt = startedAt,
            ),
        ),
        annotations = listOfNotNull(trustedAt?.let { UIMessageAnnotation.OutsideTextCleared(it) }),
    )

    /** [prefix] compacted into a summary, with his request "text Dana" kept as the tail. */
    private fun compacted(vararg prefix: UIMessage): Pair<Conversation, CompactedMessageView> {
        val nodes = (prefix.toList() + UIMessage.user("text Dana")).map { it.toMessageNode() }
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = nodes)
        val compaction = ConversationCompaction(
            conversationId = conversation.id, summary = "earlier", tailStartNodeId = nodes.last().id,
            sourceEndNodeId = nodes[nodes.lastIndex - 1].id, summaryModelId = Uuid.random(), isAuto = true,
            sourceTokenEstimate = 100, createdAt = Instant.now(),
        )
        return conversation to ContextCompactionView.build(conversation, compaction)
    }

    @Test
    fun `a summary of uncleared outside text keeps the caution, a clean one carries his mark`() {
        val (_, clean) = compacted(UIMessage.user("hi"), UIMessage.assistant("hello"))
        assertEquals("nothing outside: a mark from before any tap", listOf(UIMessageAnnotation.OutsideTextCleared(0L)), clean.messages.first().annotations)
        assertNull(ShellRisk.untrustedSourceInChat(clean.messages))

        val (_, outside) = compacted(UIMessage.user("read that page"), pageRead(startedAt = 1_000L))
        assertTrue(outside.messages.first().annotations.isEmpty())
        assertEquals("summary", ShellRisk.untrustedSourceInChat(outside.messages))

        val (conversation, trusted) = compacted(UIMessage.user("read that page"), pageRead(startedAt = 1_000L, trustedAt = 2_000L))
        assertEquals("his newest tap carries over", listOf(UIMessageAnnotation.OutsideTextCleared(2_000L)), trusted.messages.first().annotations)
        assertNull(ShellRisk.untrustedSourceInChat(trusted.messages))
        assertEquals("a page read after the tap still counts", "web_fetch", ShellRisk.untrustedSourceInChat(trusted.messages + pageRead(startedAt = 3_000L)))
        // Regenerating in the tail keeps the same summary, mark included.
        val regenerate = ContextCompactionView.buildForRange(conversation, trusted.compaction, conversation.messageNodes.size)!!
        assertEquals(trusted.messages.first().annotations, regenerate.messages.first().annotations)
    }
}
