package me.rerere.rikkahub.web

import java.io.File
import java.time.Instant
import kotlin.uuid.Uuid
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.Reaction
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.SplitPositionItem
import me.rerere.ai.ui.StepUsage
import me.rerere.ai.ui.TeamProofItem
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.CrewNotes
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.Folder
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.room.RoomConfig
import me.rerere.rikkahub.room.RoomKind
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomSpend
import me.rerere.rikkahub.room.TeamItem
import me.rerere.rikkahub.room.TeamPhase
import me.rerere.rikkahub.room.TeamTaskState
import me.rerere.rikkahub.service.MessageQueueState
import me.rerere.rikkahub.service.QueuedMessage
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.ConversationListInvalidateEvent
import me.rerere.rikkahub.web.dto.ConversationNodeUpdateEvent
import me.rerere.rikkahub.web.dto.ConversationSnapshotEvent
import me.rerere.rikkahub.web.dto.CrewListInvalidateEvent
import me.rerere.rikkahub.web.dto.DeviceConfirmationRequiredResponse
import me.rerere.rikkahub.web.dto.ErrorEvent
import me.rerere.rikkahub.web.dto.ErrorResponse
import me.rerere.rikkahub.web.dto.FolderDto
import me.rerere.rikkahub.web.dto.FolderListEvent
import me.rerere.rikkahub.web.dto.MessageSearchResultDto
import me.rerere.rikkahub.web.dto.PagedResult
import me.rerere.rikkahub.web.dto.ConversationListDto
import me.rerere.rikkahub.web.dto.UploadFilesResponseDto
import me.rerere.rikkahub.web.dto.UploadedFileDto
import me.rerere.rikkahub.web.dto.WebAuthTokenResponse
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.web.dto.toListDto
import me.rerere.rikkahub.web.dto.webCrew

/**
 * B8c WT2: the server side of the web contract. [ContractKitchenSink] builds every body the browser
 * reads with the real DTOs and [JsonInstant]; [WebContract] reads the committed fixtures
 * (`web-ui/test/fixtures/contract/`, which the web's own tests parse) and compares JSON.
 */
internal object WebContract {

    /**
     * Writes the fixtures instead of comparing: the environment variable `WEB_CONTRACT_WRITE=1`
     * (Gradle's test worker inherits the environment; a `-D` property would stay in the daemon).
     */
    val writing: Boolean
        get() = System.getenv("WEB_CONTRACT_WRITE") == "1"

    val dir: File by lazy {
        var at: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (at != null && !File(at, "web-ui/package.json").exists()) at = at.parentFile
        File(checkNotNull(at) { "web-ui/ not found above ${System.getProperty("user.dir")}" }, "web-ui/test/fixtures/contract")
    }

    fun file(name: String) = File(dir, name)

    fun read(name: String): JsonElement = JsonInstant.parseToJsonElement(file(name).readText())

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    private val pretty = kotlinx.serialization.json.Json {
        prettyPrint = true
        prettyPrintIndent = "  "
    }

    fun write(name: String, element: JsonElement) {
        dir.mkdirs()
        file(name).writeText(pretty.encodeToString(JsonElement.serializer(), element) + "\n")
    }

    /**
     * Where [actual] differs from [expected], or null when they are the same JSON. Numbers are
     * compared by value (1 and 1.0 are one number; a double's last digits may differ).
     */
    fun difference(expected: JsonElement, actual: JsonElement, path: String = "$"): String? = when {
        expected is JsonObject && actual is JsonObject -> {
            val keys = expected.keys + actual.keys
            keys.firstNotNullOfOrNull { key ->
                val left = expected[key]
                val right = actual[key]
                when {
                    left == null -> "$path.$key: not in the fixture"
                    right == null -> "$path.$key: missing"
                    else -> difference(left, right, "$path.$key")
                }
            }
        }
        expected is JsonArray && actual is JsonArray ->
            if (expected.size != actual.size) {
                "$path: ${actual.size} items, the fixture has ${expected.size}"
            } else {
                expected.indices.firstNotNullOfOrNull { difference(expected[it], actual[it], "$path[$it]") }
            }
        expected is JsonPrimitive && actual is JsonPrimitive -> when {
            expected is JsonNull || actual is JsonNull -> if (expected == actual) null else "$path: $actual, the fixture has $expected"
            expected.isString != actual.isString -> "$path: $actual, the fixture has $expected"
            expected.isString -> if (expected.content == actual.content) null else "$path: $actual, the fixture has $expected"
            else -> {
                val left = expected.content.toBigDecimalOrNull()
                val right = actual.content.toBigDecimalOrNull()
                val same = if (left != null && right != null) {
                    left.compareTo(right) == 0 || kotlin.math.abs(left.toDouble() - right.toDouble()) <= 1e-12 * maxOf(1.0, kotlin.math.abs(left.toDouble()))
                } else {
                    expected.content == actual.content
                }
                if (same) null else "$path: $actual, the fixture has $expected"
            }
        }
        else -> "$path: $actual, the fixture has $expected"
    }

    /**
     * Where a live body's shape differs from its fixture's, or null (WT5: ids and times vary, the
     * shape may not). An object has exactly the fixture's keys. An array element is checked against
     * all the fixture's elements at once (of the same `type`, for a part, annotation or approval
     * state): their keys, and for each key the first value that is not null. A value null on either
     * side after that is not compared further.
     */
    fun shapeDifference(fixture: JsonElement, live: JsonElement, path: String = "$"): String? = when {
        fixture is JsonNull || live is JsonNull -> null
        fixture is JsonObject && live is JsonObject -> {
            val missing = fixture.keys - live.keys
            val extra = live.keys - fixture.keys
            when {
                missing.isNotEmpty() -> "$path: missing $missing"
                extra.isNotEmpty() -> "$path: not in the fixture $extra"
                else -> live.keys.firstNotNullOfOrNull { shapeDifference(fixture.getValue(it), live.getValue(it), "$path.$it") }
            }
        }
        fixture is JsonArray && live is JsonArray -> {
            if (fixture.isEmpty()) {
                null
            } else {
                live.withIndex().firstNotNullOfOrNull { (index, element) ->
                    val type = typeOf(element)
                    val same = if (type == null) fixture.toList() else fixture.filter { typeOf(it) == type }
                    if (same.isEmpty()) "$path[$index]: type $type is not in the fixture" else shapeDifference(merged(same), element, "$path[$index]")
                }
            }
        }
        fixture is JsonPrimitive && live is JsonPrimitive ->
            if (fixture.isString == live.isString) null else "$path: $live, the fixture has $fixture"
        else -> "$path: $live, the fixture has $fixture"
    }

    private fun typeOf(element: JsonElement): String? = ((element as? JsonObject)?.get("type") as? JsonPrimitive)?.content

    /** Fixture elements as one: every key any of them has, each with its first value that is not null. */
    private fun merged(elements: List<JsonElement>): JsonElement {
        val objects = elements.filterIsInstance<JsonObject>()
        if (objects.size != elements.size) return elements.firstOrNull { it !is JsonNull } ?: elements.first()
        val keys = objects.flatMap { it.keys }.distinct()
        return JsonObject(
            keys.associateWith { key ->
                val values = objects.mapNotNull { it[key] }
                val nonNull = values.filter { it !is JsonNull }
                when {
                    nonNull.isEmpty() -> JsonNull
                    nonNull.all { it is JsonArray } -> JsonArray(nonNull.flatMap { it as JsonArray })
                    nonNull.all { it is JsonObject } -> merged(nonNull)
                    else -> nonNull.first()
                }
            },
        )
    }
}

/** Every body the web companion reads, built from fixed values with the real DTOs. */
@Suppress("DEPRECATION")
internal object ContractKitchenSink {

    private fun id(prefix: String, n: Int): Uuid = Uuid.parse("$prefix-0000-4000-8000-" + n.toString().padStart(12, '0'))

    val LEAD = Assistant(
        id = id("a0000000", 1), name = "Lead", avatar = Avatar.Emoji("🧭"), roomRole = "Plans and checks",
        subAgents = listOf(SubAgentProfile(id = id("50000000", 1), name = "Rex", description = "Finds sources", linkedAssistantId = id("a0000000", 2))),
    )
    val REX = Assistant(id = id("a0000000", 2), name = "Rex", avatar = Avatar.Emoji("🦖"), roomRole = "Finds sources", tags = listOf(CREW_MEMBERS_TAG_ID))
    val VERA = Assistant(
        id = id("a0000000", 3), name = "Vera", avatar = Avatar.Image("file:///data/user/0/app/files/avatars/vera.png"),
        roomRole = "Checks facts", tags = listOf(CREW_MEMBERS_TAG_ID),
    )

    /** A crew member taken out of the crew chat: its old message keeps its face. */
    val JUNO = Assistant(id = id("a0000000", 5), name = "Juno", avatar = Avatar.Emoji("🦉"), roomRole = "Knows the roads", tags = listOf(CREW_MEMBERS_TAG_ID))
    val GONE = id("a0000000", 9)
    val MODEL = Model(id = id("d0000000", 1), modelId = "kitchen-model", pricePromptPerToken = 0.000001, priceCompletionPerToken = 0.000002)
    val SETTINGS = Settings(assistantId = LEAD.id, assistants = listOf(LEAD, REX, VERA, JUNO))
    const val TODAY = "2026-12-01"

    val CHAT = id("c0000000", 1)
    val CREW_CHAT = id("c0000000", 2)
    val SMALL_CHAT = id("c0000000", 3)
    val FOLDER = id("f0000000", 1)

    private fun at(minute: Int) = LocalDateTime(2026, 12, 1, 10, minute, 5)
    private fun instant(minute: Int) = kotlin.time.Instant.parse("2026-12-01T10:${minute.toString().padStart(2, '0')}:05Z")
    /** The same moment as [instant] (2026-12-01T10:mm:05Z), in epoch milliseconds. */
    private fun millis(minute: Int) = 1_796_119_200_000L + minute * 60_000L + 5_000L
    private fun msg(n: Int, role: MessageRole, parts: List<UIMessagePart>, minute: Int = n) =
        UIMessage(id = id("e0000000", n), role = role, parts = parts, createdAt = at(minute))
    private fun node(n: Int, vararg messages: UIMessage, selectIndex: Int = 0, favorite: Boolean = false) =
        MessageNode(id = id("b0000000", n), messages = messages.toList(), selectIndex = selectIndex, isFavorite = favorite)
    private fun text(value: String) = UIMessagePart.Text(value)

    private val task = TeamTaskState(
        id = "task-1", goal = "Plan the trip", lead = LEAD.id.toString(), phase = TeamPhase.RUNNING, turnsUsed = 1, helpers = true,
        items = linkedMapOf(
            "i1" to TeamItem(assignee = REX.id.toString(), kind = TeamItem.KIND_READ, goal = "Find flights", runId = "run-1"),
            "i2" to TeamItem(assignee = LEAD.id.toString(), kind = TeamItem.KIND_ACT, goal = "Book it"),
        ),
    )
    private val board = listOf(
        RoomTaskEntity(id = "i1", conversationId = CHAT.toString(), title = "Find flights", status = "claimed", ownerMember = REX.id.toString(), runId = "run-1", createdAtMs = 1, updatedAtMs = 2),
        RoomTaskEntity(id = "i2", conversationId = CHAT.toString(), title = "Book it", status = "open", createdAtMs = 1, updatedAtMs = 2),
    )

    /** A 1:1 chat with a lead: every part and annotation kind but the crew chat's, a crew task, a queue. */
    val chat: Conversation by lazy {
        val asked = msg(1, MessageRole.USER, listOf(
            text("Plan the trip to Gabala"),
            UIMessagePart.Image(url = "file:///data/user/0/app/files/upload/map.png"),
            UIMessagePart.Video(url = "file:///data/user/0/app/files/upload/clip.mp4"),
            UIMessagePart.Audio(url = "file:///data/user/0/app/files/upload/note.m4a"),
            UIMessagePart.Document(url = "file:///data/user/0/app/files/upload/notes.txt", fileName = "notes.txt", mime = "text/plain"),
        )).copy(researchDepth = "deep")
        val job = msg(2, MessageRole.USER, listOf(text("[System] run the morning job"))).copy(appOrigin = "scheduled_job")
        val reply = msg(3, MessageRole.ASSISTANT, listOf(
            UIMessagePart.Reasoning(reasoning = "Trains or flights?", createdAt = instant(3), finishedAt = instant(4)),
            UIMessagePart.Tool(
                toolCallId = "call-search", toolName = "search_web", input = """{"query":"gabala"}""",
                output = listOf(text("""{"items":[{"id":"1","url":"https://example.com/gabala"}]}""")), executionStartedAt = millis(3),
            ),
            UIMessagePart.ServerTool(
                toolCallId = "srv-1", toolName = "web_search",
                input = buildJsonObject { put("q", "gabala") }, output = buildJsonObject { put("ok", true) }, status = ServerToolStatus.COMPLETED,
            ),
            UIMessagePart.Tool(toolCallId = "call-fetch", toolName = "web_fetch", input = """{"url":"https://example.com"}""", approvalState = ToolApprovalState.Pending),
            UIMessagePart.Tool(toolCallId = "call-delete", toolName = "calendar_delete_event", input = "{}", approvalState = ToolApprovalState.Denied(reason = "Not now")),
            UIMessagePart.Tool(toolCallId = "call-ask", toolName = "ask_user", input = """{"question":"Train?"}""", approvalState = ToolApprovalState.Answered("Yes")),
            text("Take the morning train [citation](1)."),
        )).copy(
            annotations = listOf(
                UIMessageAnnotation.UrlCitation(title = "Gabala guide", url = "https://example.com/gabala"),
                UIMessageAnnotation.RecalledMemory(ids = listOf(1, 2), count = 2, signals = listOf("1:SEM:hi:0.9")),
                UIMessageAnnotation.Plan(steps = listOf("Look", "Book"), statuses = listOf("done", "running")),
                UIMessageAnnotation.Reflection(gaveUp = false, note = "Try the train first"),
                UIMessageAnnotation.Steer(text = "use the blue one", partIndex = 1, atMs = 5),
                UIMessageAnnotation.OutsideTextCleared(atMs = 7),
            ),
            finishedAt = at(4), modelId = MODEL.id, finishReason = "stop", translation = "Prenez le train du matin.",
            usage = TokenUsage(
                promptTokens = 1_000, completionTokens = 50, cachedTokens = 800, totalTokens = 1_050, cacheWriteTokens = 120,
                cost = 0.0123, lastRequestPromptTokens = 700, reasoningTokens = 10,
            ),
            stepUsages = listOf(StepUsage(prompt = 1_000, cached = 800, completion = 50, miss = "idle")),
        )
        val bridged = msg(5, MessageRole.USER, listOf(text("Sounds good"))).copy(annotations = listOf(UIMessageAnnotation.Sender(name = "Sam")))
        val truncated = msg(6, MessageRole.ASSISTANT, listOf(text("The train leaves at"))).copy(
            modelId = MODEL.id, stopReason = "truncated", finishReason = "length",
            usage = TokenUsage(promptTokens = 1_000, completionTokens = 500, totalTokens = 1_500),
        )
        val firstTry = msg(7, MessageRole.ASSISTANT, listOf(text("First try")))
        val stopped = msg(8, MessageRole.ASSISTANT, listOf(text("Booking..."))).copy(stopReason = "cancelled")
        val helpersNote = msg(9, MessageRole.USER, listOf(
            UIMessagePart.SubAgentResult(runId = "run-1", label = "Rex", status = "SUCCEEDED", result = "Two trains a day", requester = LEAD.id.toString()),
        )).copy(appOrigin = CrewNotes.CREW_RESULTS_ORIGIN)
        val helperFailed = msg(10, MessageRole.USER, listOf(
            UIMessagePart.SubAgentResult(runId = "run-2", label = "Rex", status = "FAILED", error = "Timed out"),
        ))
        val old = msg(11, MessageRole.ASSISTANT, listOf(
            UIMessagePart.Search,
            UIMessagePart.ToolCall(toolCallId = "old-1", toolName = "calc", arguments = "{}"),
            UIMessagePart.ToolResult(toolCallId = "old-1", toolName = "calc", content = JsonPrimitive("4"), arguments = JsonObject(emptyMap())),
        ))
        val answer = msg(12, MessageRole.ASSISTANT, listOf(text("Rex found two trains a day; booking is next."))).copy(
            annotations = listOf(
                UIMessageAnnotation.TeamReport(
                    taskId = "task-1", goal = "Plan the trip",
                    proofs = listOf(
                        TeamProofItem(ref = "i1", title = "Find flights", by = "Rex", verdict = "verified", tools = listOf("search_web")),
                        TeamProofItem(ref = "i2", title = "Book it", verdict = "not_done"),
                    ),
                ),
            ),
        )
        Conversation(
            id = CHAT, assistantId = LEAD.id, title = "Trip to Gabala",
            messageNodes = listOf(
                node(1, asked), node(2, job), node(3, reply), node(5, bridged), node(6, truncated),
                node(7, firstTry, stopped, selectIndex = 1, favorite = true),
                node(9, helpersNote), node(10, helperFailed), node(11, old), node(12, answer),
            ),
            chatSuggestions = listOf("Book the 9:00 train"), isPinned = true, folderId = FOLDER,
            createAt = Instant.ofEpochMilli(millis(0)), updateAt = Instant.ofEpochMilli(millis(12)),
            chatModelId = MODEL.id, memoryEnabled = false, roomConfig = RoomConfig(teamTask = task),
        )
    }

    private val queue = MessageQueueState(messages = listOf(QueuedMessage(id = id("90000000", 1), parts = listOf(text("Then book the hotel")))))

    /** A crew chat: speakers, a reply and a whisper, a folded near-copy, reactions, a split, a pass, a crew note. */
    val crewChat: Conversation by lazy {
        fun said(n: Int, speaker: Uuid, value: String, vararg annotations: UIMessageAnnotation) =
            msg(n, MessageRole.ASSISTANT, listOf(text(value))).copy(speakerId = speaker, annotations = annotations.toList())
        val m2 = id("e0000000", 22)
        val m4 = id("e0000000", 24)
        Conversation(
            id = CREW_CHAT, assistantId = LEAD.id, title = "Weekend plans",
            messageNodes = listOf(
                node(20, said(20, JUNO.id, "I'd pick the mountains.")),
                node(21, msg(21, MessageRole.USER, listOf(text("@Rex where should we go?"))).copy(
                    annotations = listOf(
                        UIMessageAnnotation.RoomTurn(reason = "reply", addressedBy = REX.id.toString()),
                        // A member that passed: kept for the members' history, never drawn.
                        UIMessageAnnotation.Reactions(listOf(Reaction(emoji = "", from = VERA.id.toString(), kind = "pass"))),
                    ),
                )),
                node(22, said(22, REX.id, "Gabala, by train.",
                    UIMessageAnnotation.RoomTurn(reason = "addressed", addressedBy = LEAD.id.toString()),
                    UIMessageAnnotation.Reactions(listOf(
                        Reaction(emoji = "👍", from = VERA.id.toString(), kind = "dup", messageId = id("e0000000", 23).toString()),
                        Reaction(emoji = "🎉", from = LEAD.id.toString()),
                        // His thanks: the emoji alone, no face.
                        Reaction(emoji = "❤️", from = "owner", kind = "ack"),
                    )),
                )),
                node(23, said(23, VERA.id, "The train to Gabala, yes.",
                    UIMessageAnnotation.RoomTurn(reason = "duplicate", target = m2.toString(), blind = true),
                )),
                node(24, said(24, VERA.id, "Or fly: it is faster.",
                    UIMessageAnnotation.RoomTurn(reason = "chime", changedFrom = "Take the train", changeBy = REX.id.toString()),
                    UIMessageAnnotation.RoomSplit(positions = listOf(
                        SplitPositionItem(member = REX.id.toString(), gist = "Train", messageId = m2.toString()),
                        SplitPositionItem(member = VERA.id.toString(), gist = "Fly", messageId = m4.toString()),
                    )),
                )),
                node(25, msg(25, MessageRole.USER, listOf(text("Vera, keep it short")))
                    .copy(annotations = listOf(UIMessageAnnotation.RoomTurn(reason = "whisper", addressedBy = VERA.id.toString())))),
                node(26, said(26, VERA.id, "Fly at 9.", UIMessageAnnotation.RoomTurn(reason = "whisper"))),
                node(27, UIMessage(id = id("e0000000", 27), role = MessageRole.ASSISTANT, parts = emptyList(), createdAt = at(27), speakerId = REX.id, stopReason = "room_passed")),
                node(28, msg(28, MessageRole.USER, listOf(text("Crew task: the plan, in the crew's words"))).copy(appOrigin = CrewNotes.CREW_CUE_ORIGIN)),
                node(29, said(29, GONE, "An old line from a former member.")),
            ),
            createAt = Instant.ofEpochMilli(millis(20)), updateAt = Instant.ofEpochMilli(millis(29)),
            participants = listOf(REX.id, VERA.id, GONE), roomHostId = LEAD.id, roomMode = RoomMode.MENTION,
            roomConfig = RoomConfig(kind = RoomKind.SOCIAL, spend = RoomSpend(day = TODAY, usd = 0.25, tokens = 1_200)),
        )
    }

    private val small: Conversation by lazy {
        Conversation(
            id = SMALL_CHAT, assistantId = id("a0000000", 4), title = "Hello",
            messageNodes = listOf(node(31, msg(31, MessageRole.USER, listOf(text("hi")))), node(32, msg(32, MessageRole.ASSISTANT, listOf(text("Hello!"))))),
            createAt = Instant.ofEpochMilli(millis(30)), updateAt = Instant.ofEpochMilli(millis(32)),
        )
    }

    private val modelFor: (Uuid?) -> Model? = { id -> MODEL.takeIf { it.id == id } }

    private inline fun <reified T> json(value: T): JsonElement = JsonInstant.encodeToJsonElement(value)

    /** File name -> its JSON. */
    fun fixtures(): Map<String, JsonElement> {
        val folder = Folder(id = FOLDER, assistantId = LEAD.id, name = "Travel", sortIndex = 1, createAt = Instant.ofEpochMilli(millis(0)))
        val smallDto = small.toDto(isGenerating = true)
        val updatedNode = node(32, msg(32, MessageRole.ASSISTANT, listOf(text("Hello! How can I help?")))).toDto()
        return linkedMapOf(
            "conversation.json" to json(chat.toDto(isGenerating = true, queue = queue, modelFor = modelFor, crew = webCrew(chat, SETTINGS, board, TODAY))),
            "crew-chat.json" to json(crewChat.toDto(crew = webCrew(crewChat, SETTINGS, emptyList(), TODAY))),
            "events.json" to JsonObject(
                mapOf(
                    "snapshot" to json(ConversationSnapshotEvent(seq = 1, conversation = smallDto, serverTime = millis(32))),
                    "node_update" to json(
                        ConversationNodeUpdateEvent(
                            seq = 2, conversationId = SMALL_CHAT.toString(), nodeId = updatedNode.id, nodeIndex = 1, node = updatedNode,
                            updateAt = millis(33), isGenerating = false, serverTime = millis(33),
                        ),
                    ),
                    "error" to json(ErrorEvent(message = "The provider refused the request")),
                ),
            ),
            "lists.json" to JsonObject(
                mapOf(
                    "paged" to json(PagedResult(items = listOf(chat.toListDto(isGenerating = true)), nextOffset = 30)),
                    "crew" to JsonInstant.encodeToJsonElement(ListSerializer(ConversationListDto.serializer()), listOf(crewChat.toListDto())),
                    "folders" to JsonInstant.encodeToJsonElement(ListSerializer(FolderDto.serializer()), listOf(folder.toDto())),
                    "folderEvent" to json(FolderListEvent(assistantId = LEAD.id.toString(), folders = listOf(folder.toDto()))),
                    "search" to JsonInstant.encodeToJsonElement(
                        ListSerializer(MessageSearchResultDto.serializer()),
                        listOf(
                            MessageSearchResultDto(
                                nodeId = id("b0000000", 3).toString(), messageId = id("e0000000", 3).toString(), conversationId = CHAT.toString(),
                                title = "Trip to Gabala", updateAt = millis(12), snippet = "Take the morning [train]",
                            ),
                        ),
                    ),
                    "invalidate" to json(ConversationListInvalidateEvent(assistantId = LEAD.id.toString(), timestamp = millis(40))),
                    "crewInvalidate" to json(CrewListInvalidateEvent(timestamp = millis(40))),
                ),
            ),
            "responses.json" to JsonObject(
                mapOf(
                    "token" to json(WebAuthTokenResponse(token = "header.payload.signature", expiresAt = millis(60))),
                    "accepted" to status("accepted"),
                    "deviceConfirmation" to json(
                        DeviceConfirmationRequiredResponse(
                            error = "Device confirmation required on your phone", code = 428, confirmationId = "confirm-1", action = "Delete conversation",
                        ),
                    ),
                    "generationInProgress" to errorBody("generation_in_progress"),
                    "notPending" to errorBody("not_pending"),
                    "approveInApp" to errorBody("approve_in_app"),
                    "noChatGrant" to errorBody("no_chat_grant"),
                    "noCrewTask" to errorBody("no_crew_task"),
                    "ended" to status("ended"),
                    "deleted" to status("deleted"),
                    "upload" to json(
                        UploadFilesResponseDto(
                            files = listOf(
                                UploadedFileDto(id = 7, url = "/api/files/id/7", fileName = "note.txt", mime = "text/plain", size = 12),
                            ),
                        ),
                    ),
                    "updated" to status("updated"),
                    "error" to json(ErrorResponse(error = "Conversation not found", code = 404)),
                ),
            ),
            "constants.json" to JsonObject(
                mapOf(
                    "crewMembersTagId" to JsonPrimitive(CREW_MEMBERS_TAG_ID.toString()),
                    "partTypes" to JsonArray(partTypes().map(::JsonPrimitive)),
                    "annotationTypes" to JsonArray(annotationTypes().map(::JsonPrimitive)),
                ),
            ),
        )
    }

    /** The routes' small bodies are `mapOf(...)`s: encoded the same way here. */
    private fun mapBody(key: String, value: String): JsonElement =
        JsonInstant.encodeToJsonElement(MapSerializer(String.serializer(), String.serializer()), mapOf(key to value))

    private fun status(value: String) = mapBody("status", value)
    private fun errorBody(value: String) = mapBody("error", value)

    /** Every message part the server can send (the sealed class's serial names), sorted. */
    fun partTypes(): List<String> = sealedNames(UIMessagePart.serializer().descriptor)

    /** Every annotation the server can send, sorted. */
    fun annotationTypes(): List<String> = sealedNames(UIMessageAnnotation.serializer().descriptor)

    private fun sealedNames(descriptor: kotlinx.serialization.descriptors.SerialDescriptor): List<String> {
        val subclasses = descriptor.getElementDescriptor(1)
        return (0 until subclasses.elementsCount).map { subclasses.getElementName(it) }.sorted()
    }

    /** Every `type` of the parts (tool outputs included) and annotations in [conversations]. */
    fun typesIn(vararg conversations: Conversation): Pair<Set<String>, Set<String>> {
        val messages = conversations.flatMap { conversation -> conversation.messageNodes.flatMap { it.messages } }
        fun partsOf(parts: List<UIMessagePart>): List<UIMessagePart> =
            parts + parts.filterIsInstance<UIMessagePart.Tool>().flatMap { partsOf(it.output) }
        val parts = messages.flatMap { partsOf(it.parts) }.map { JsonInstant.encodeToJsonElement(UIMessagePart.serializer(), it) }
        val annotations = messages.flatMap { it.annotations }.map { JsonInstant.encodeToJsonElement(UIMessageAnnotation.serializer(), it) }
        fun typeOf(element: JsonElement) = ((element as JsonObject)["type"] as JsonPrimitive).content
        return parts.map(::typeOf).toSet() to annotations.map(::typeOf).toSet()
    }
}
