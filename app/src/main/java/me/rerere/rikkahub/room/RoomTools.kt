package me.rerere.rikkahub.room

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolEffect
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.ai.tools.withEffectField
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity

/** The tool a room member calls to stay quiet ([roomPassTool]). */
const val ROOM_PASS_TOOL = "room_pass"

/**
 * The room's own tools: the board tools and [ROOM_PASS_TOOL]. In a room they are always exposed,
 * even with tool search on: the room's rules tell every member to use them, and a tool that has
 * to be searched for first is a tool a member never uses.
 */
val ROOM_TOOL_NAMES: Set<String> = setOf("room_task", "room_board", "room_delegate", "room_claims", ROOM_PASS_TOOL)

/**
 * Staying quiet on a room turn: instead of writing a message, the member calls this, with one
 * emoji in `react` when a reaction says it all. The generation loop ends the turn once it has run,
 * and the room reads the call ([RoomPass.call]): no bubble, only a pass or a reaction on record.
 * It is offered on every turn of a room with company, whether or not the turn's cue lets the
 * member stay quiet, so a member's tool list stays the same from turn to turn (the cached prefix
 * holds). A turn that must answer and calls it anyway is read like a PASS there. It reads and
 * changes nothing, so someone else's turn in a bridged room may use it too.
 */
fun roomPassTool(): Tool = Tool(
    name = ROOM_PASS_TOOL,
    description = """
        Stay quiet this turn instead of writing a message, as people in a group chat often just read
        along. To react rather than reply, put one emoji in react; it goes on the message you are
        answering. Call it on its own and write nothing else: it ends your turn.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("react", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional: one emoji to react with instead of a message, such as 👍 or 😂")
                })
            },
        )
    },
    execute = { listOf(UIMessagePart.Text(buildJsonObject { put("ok", true) }.toString())) },
)

/** The room's team task as the board tools see it. */
class RoomTeamAccess(
    val read: () -> TeamTaskState?,
    val update: ((TeamTaskState) -> TeamTaskState) -> Unit,
    /** The room's members (ids). */
    val roster: List<String>,
)

/**
 * The two tools a room member needs to work a board.
 *
 * `room_task` is action-dispatched rather than five separate tools: a model that can add, claim,
 * park and close from one call site is a model that does not have to guess which of six similarly
 * named tools applies.
 *
 * The room and the member come from [ToolInvocationContext], never from the arguments. A tool that
 * accepted a conversation id would let a model write onto another room's board - the context is
 * the only thing the model cannot forge.
 *
 * Everything the store refuses (someone else's claim, a closed task, a blank title) comes back as a
 * readable reason in the result, not as an exception: the model has one turn to react to it.
 */
fun createRoomTools(
    store: RoomTaskStore,
    invocation: ToolInvocationContext,
    memberNames: Map<String, String> = emptyMap(),
    /**
     * Hands a task to a background worker (a sub-agent). Null when the assistant has no worker -
     * sub-agents off, or no engine wired - and then no `room_delegate` tool exists at all.
     */
    delegate: (suspend (taskId: String, member: String, title: String, detail: String?) -> Boolean)? = null,
    /** The room's team task (plans and proofs); null outside a room. */
    team: RoomTeamAccess? = null,
    /** C3 - the room's claims list; null leaves out room_claims. */
    claims: RoomClaimStore? = null,
): List<Tool> {
    val conversationId = invocation.callerConversationId
    val member = invocation.callerAssistantId

    fun selfCheck(): String? = when {
        conversationId == null -> "not_in_a_room: no conversation in the tool context"
        member == null -> "not_in_a_room: no speaking member in the tool context"
        else -> null
    }

    fun ownerLabel(owner: String?): String =
        owner?.let { memberNames[it] ?: it } ?: "unassigned"

    val taskTool = Tool(
        name = "room_task",
        parallelSafe = false,
        description = """
            Work the room's board. A task is how work gets assigned, owned and reported in this
            group chat - use it instead of asking a colleague in prose.
            Actions: add (title, detail?) puts new work on the board; claim (task_id) takes the
            oldest unclaimed or unblocked task for yourself; assign (task_id, member) hands it to a
            named member; complete (task_id, result, evidence?) closes work you own, evidence being
            the ids of the tool calls that show it; block (task_id, reason) parks work you own with
            what you are waiting for; drop (task_id) removes work nobody will do; plan (items,
            drop_ids?) is the team task lead's plan. Only the owner can complete or block, and a
            task you do not own cannot be claimed twice - the refusal tells you who holds it.
            task_id may be the short id from the board.
        """.trimIndent().replace("\n", " "),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("action", buildJsonObject {
                        put("type", "string")
                        put(
                            "enum",
                            kotlinx.serialization.json.buildJsonArray {
                                add(kotlinx.serialization.json.JsonPrimitive("add"))
                                add(kotlinx.serialization.json.JsonPrimitive("claim"))
                                add(kotlinx.serialization.json.JsonPrimitive("assign"))
                                add(kotlinx.serialization.json.JsonPrimitive("complete"))
                                add(kotlinx.serialization.json.JsonPrimitive("block"))
                                add(kotlinx.serialization.json.JsonPrimitive("drop"))
                                add(kotlinx.serialization.json.JsonPrimitive("plan"))
                            },
                        )
                        put("description", "What to do with the task")
                    })
                    put("title", buildJsonObject {
                        put("type", "string")
                        put("description", "For add: the work as one line, starting with a verb")
                    })
                    put("detail", buildJsonObject {
                        put("type", "string")
                        put("description", "For add: what done looks like, constraints, inputs")
                    })
                    put("task_id", buildJsonObject {
                        put("type", "string")
                        put("description", "The task to act on (from room_board)")
                    })
                    put("member", buildJsonObject {
                        put("type", "string")
                        put("description", "For assign: the member's name as it appears in the room")
                    })
                    put("result", buildJsonObject {
                        put("type", "string")
                        put("description", "For complete: a short report of what was done")
                    })
                    put("reason", buildJsonObject {
                        put("type", "string")
                        put("description", "For block: what you are waiting for")
                    })
                    put("evidence", buildJsonObject {
                        put("type", "array")
                        put("items", buildJsonObject { put("type", "string") })
                        put("description", "For complete: ids of your tool calls that show the work is done")
                    })
                    put("items", buildJsonObject {
                        put("type", "array")
                        put("description", "For plan: 1-6 items, each one member's job")
                        put("items", buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject {
                                put("title", buildJsonObject { put("type", "string") })
                                put("assignee", buildJsonObject { put("type", "string"); put("description", "member name") })
                                put("goal", buildJsonObject { put("type", "string") })
                                put("done_when", buildJsonObject { put("type", "string"); put("description", "checkable from a tool result") })
                                put("kind", buildJsonObject {
                                    put("type", "string")
                                    put(
                                        "enum",
                                        kotlinx.serialization.json.buildJsonArray {
                                            add(kotlinx.serialization.json.JsonPrimitive("read"))
                                            add(kotlinx.serialization.json.JsonPrimitive("act"))
                                        },
                                    )
                                })
                            })
                        })
                    })
                    put("drop_ids", buildJsonObject {
                        put("type", "array")
                        put("items", buildJsonObject { put("type", "string") })
                        put("description", "For plan (a replan): items to drop")
                    })
                },
                required = listOf("action"),
            )
        },
        execute = {
            val refuse = selfCheck()
            if (refuse != null) {
                listOf(UIMessagePart.Text(fail(refuse).toString()))
            } else {
                val params = it.jsonObject
                val action = params["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
                val payload = runTaskAction(
                    store = store,
                    params = params,
                    action = action,
                    conversationId = conversationId!!,
                    member = member!!,
                    memberNames = memberNames,
                    ownerLabel = ::ownerLabel,
                    team = team,
                )
                // A successful action means a conditional UPDATE
                // reported one affected row (or the row was inserted): the store saw the change
                // it asked for, so the verdict is VERIFIED, not DISPATCHED. A refusal changed
                // nothing and carries no verdict.
                val withVerdict = if (payload["ok"]?.jsonPrimitive?.contentOrNull == "true") {
                    payload.withEffectField(ToolEffect.VERIFIED)
                } else {
                    payload
                }
                listOf(UIMessagePart.Text(withVerdict.toString()))
            }
        },
    )

    val boardTool = Tool(
        name = "room_board",
        parallelSafe = true,
        description = """
            Read the room's board: every task with its status, owner, and what a blocked owner is
            waiting for. Check it before you speak or claim anything, so you do not duplicate work
            somebody already owns, and so you know what is still open.
        """.trimIndent().replace("\n", " "),
        parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
        execute = {
            val refuse = selfCheck()
            if (refuse != null) {
                listOf(UIMessagePart.Text(fail(refuse).toString()))
            } else {
                val tasks = store.read(conversationId!!)
                val claimRows = claims?.read(conversationId).orEmpty()
                val claimText = RoomClaims.renderForCue(claimRows, memberNames, maxRows = RoomClaimStore.MAX_LIVE)
                val board = RoomTaskBoard.render(
                    tasks = tasks,
                    ownerNames = store.ownerNames(tasks, emptyMap()).mapValues { (raw, _) ->
                        memberNames[raw] ?: "unassigned"
                    },
                )
                val payload = buildJsonObject {
                    if (claimText.isNotBlank()) put("claims", claimText)
                    if (tasks.isEmpty()) {
                        put("board", "empty")
                        put("note", "no work on the board; add a task only if the user asked for work")
                    } else {
                        put("text", board)
                        put("open", tasks.count { it.status == RoomTaskEntity.Status.OPEN.wire })
                        put("claimed", tasks.count { it.status == RoomTaskEntity.Status.CLAIMED.wire })
                        put("blocked", tasks.count { it.status == RoomTaskEntity.Status.BLOCKED.wire })
                        put("done", tasks.count { it.status == RoomTaskEntity.Status.DONE.wire })
                    }
                }
                listOf(UIMessagePart.Text(payload.toString()))
            }
        },
    )

    // Delegation starts a sub-agent with this assistant's tools, so it is its own tool: gated like
    // subagent_dispatch (approval every time it is not already granted for the chat, never
    // unattended) and absent when the assistant has no worker. As a room_task action it rode on
    // whatever grant room_task had.
    val delegateTool = delegate?.let { seam ->
        Tool(
            name = "room_delegate",
            parallelSafe = false,
            description = """
                Hand a task you own on the room's board to a background worker that runs it and writes
                the result back on a later round. Claim the task with room_task first. The worker is a
                sub-agent with this assistant's tools, so the user is asked to approve it.
            """.trimIndent().replace("\n", " "),
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("task_id", buildJsonObject {
                            put("type", "string")
                            put("description", "The task to hand off (from room_board); you must own it")
                        })
                    },
                    required = listOf("task_id"),
                )
            },
            execute = {
                val refuse = selfCheck()
                val payload = if (refuse != null) fail(refuse) else {
                    val id = it.jsonObject["task_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val task = if (id.isBlank()) null else store.read(conversationId!!).firstOrNull { row -> row.id == id }
                    when {
                        id.isBlank() -> fail("task_id_required: read the board with room_board first")
                        task == null -> fail("unknown_task: $id is not on this board")
                        task.ownerMember != member -> fail("not_your_task: claim $id before delegating it")
                        // The claim comes first (inside the seam), so a second member cannot spawn a
                        // second run for one task.
                        seam(id, member!!, task.title, task.detail) -> ok("delegated", id).withEffectField(ToolEffect.VERIFIED)
                        else -> fail("delegate_refused: the worker could not be started")
                    }
                }
                listOf(UIMessagePart.Text(payload.toString()))
            },
        )
    }

    val claimsTool = claims?.let { claimStore ->
        Tool(
            name = "room_claims",
            parallelSafe = false,
            description = """
                The room's claims list: facts members rely on, who backs or disputes them, and what the
                room decided. Use it in a discussion instead of repeating an argument in prose.
                Actions: state (text, source) records a claim, with where it comes from; back (claim_id)
                agrees with a colleague's claim; dispute (claim_id, reason) challenges one, saying why;
                decide (text, source?) records what the room settled on; withdraw (claim_id) takes back
                your own. You cannot back or dispute your own claim. claim_id may be the short id.
            """.trimIndent().replace("\n", " "),
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("action", buildJsonObject {
                            put("type", "string")
                            put(
                                "enum",
                                kotlinx.serialization.json.buildJsonArray {
                                    listOf("state", "back", "dispute", "decide", "withdraw").forEach { name ->
                                        add(kotlinx.serialization.json.JsonPrimitive(name))
                                    }
                                },
                            )
                        })
                        put("text", buildJsonObject {
                            put("type", "string")
                            put("description", "For state and decide: the claim or decision as one sentence")
                        })
                        put("source", buildJsonObject {
                            put("type", "string")
                            put("description", "For state and decide: where it comes from (a link, a tool result, a document)")
                        })
                        put("claim_id", buildJsonObject {
                            put("type", "string")
                            put("description", "For back, dispute and withdraw: the claim (from the list)")
                        })
                        put("reason", buildJsonObject {
                            put("type", "string")
                            put("description", "For dispute: why it is wrong or doubtful")
                        })
                    },
                    required = listOf("action"),
                )
            },
            execute = {
                val refuse = selfCheck()
                val payload = if (refuse != null) fail(refuse) else {
                    runClaimAction(claimStore, it.jsonObject, conversationId!!, member!!)
                }
                val withVerdict = if (payload["ok"]?.jsonPrimitive?.contentOrNull == "true") {
                    payload.withEffectField(ToolEffect.VERIFIED)
                } else {
                    payload
                }
                listOf(UIMessagePart.Text(withVerdict.toString()))
            },
        )
    }

    return listOfNotNull(taskTool, boardTool, delegateTool, claimsTool)
}

/** C3 - one room_claims action; every refusal is a readable reason. */
private suspend fun runClaimAction(
    store: RoomClaimStore,
    params: JsonObject,
    conversationId: String,
    member: String,
): JsonObject {
    fun arg(name: String) = params[name]?.jsonPrimitive?.contentOrNull.orEmpty()
    fun done(action: String, id: String) = buildJsonObject {
        put("ok", true)
        put("action", action)
        put("claim_id", RoomTaskFlow.shortId(id))
    }
    val action = arg("action").trim().lowercase()
    if (action == "state" || action == "decide") {
        val id = store.add(conversationId, member, arg("text"), arg("source"), decision = action == "decide")
        return when {
            id != null -> done(if (action == "state") "stated" else "decided", id)
            arg("text").isBlank() -> fail("text_required: say the ${if (action == "state") "claim" else "decision"} in one sentence")
            else -> fail("list_full: withdraw claims that no longer matter first")
        }
    }
    val raw = arg("claim_id")
    if (raw.isBlank()) {
        return if (action in setOf("back", "dispute", "withdraw")) {
            fail("claim_id_required: read the list with room_board first")
        } else {
            fail("unknown_action: use state, back, dispute, decide or withdraw")
        }
    }
    val id = store.resolveId(conversationId, raw)
    return when (action) {
        "back" -> if (store.back(conversationId, id, member)) done("backed", id) else {
            fail("not_backable: $raw is yours, already backed by you, a decision, withdrawn or not on this list")
        }
        "dispute" -> when {
            arg("reason").isBlank() -> fail("reason_required: say why it is wrong or doubtful")
            store.dispute(conversationId, id, member, arg("reason")) -> done("disputed", id)
            else -> fail("not_disputable: $raw is yours (withdraw it instead), a decision, withdrawn or not on this list")
        }
        "withdraw" -> if (store.withdraw(conversationId, id, member)) done("withdrawn", id) else {
            fail("not_yours: only its author can withdraw $raw")
        }
        else -> fail("unknown_action: use state, back, dispute, decide or withdraw")
    }
}

private suspend fun runTaskAction(
    store: RoomTaskStore,
    params: JsonObject,
    action: String?,
    conversationId: String,
    member: String,
    memberNames: Map<String, String>,
    ownerLabel: (String?) -> String,
    team: RoomTeamAccess?,
): JsonObject = when (action) {
    "add" -> {
        val title = params["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val detail = params["detail"]?.jsonPrimitive?.contentOrNull
        val id = store.add(conversationId, title, detail, createdBy = member)
        if (id == null) fail("title_required: give the work a one-line title") else ok("added", id)
    }

    // Delegation moved to its own tool, room_delegate, which asks the user first.
    "delegate" -> fail("use_room_delegate: delegation is its own tool, room_delegate")

    "claim" -> {
        val id = store.resolveId(conversationId, params["task_id"]?.jsonPrimitive?.contentOrNull.orEmpty())
        if (id.isBlank()) {
            fail("task_id_required: read the board with room_board first")
        } else {

            val claimed = store.claim(id, member)
            if (claimed) ok("claimed", id) else {
                val holder = store.read(conversationId).firstOrNull { it.id == id }?.ownerMember
                fail("not_claimable: $id is ${if (holder != null) "held by ${ownerLabel(holder)}" else "closed, dropped or missing"}")
            }
        }
    }

    "assign" -> {
        val id = store.resolveId(conversationId, params["task_id"]?.jsonPrimitive?.contentOrNull.orEmpty())
        val target = params["member"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val targetId = memberNames.entries.firstOrNull { (_, name) ->
            name.equals(target.trim(), ignoreCase = true)
        }?.key
        when {
            id.isBlank() -> fail("task_id_required: read the board with room_board first")
            targetId == null -> fail("unknown_member: $target is not in this room")
            else -> if (store.claim(id, targetId)) ok("assigned", id) else {
                fail("not_claimable: $id is held or closed")
            }
        }
    }

    "complete" -> {
        val id = store.resolveId(conversationId, params["task_id"]?.jsonPrimitive?.contentOrNull.orEmpty())
        val result = params["result"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val evidence = stringList(params["evidence"])
        if (store.complete(id, member, result)) {
            // A team item keeps what the worker cites; the app checks it against the calls it made.
            if (evidence.isNotEmpty()) {
                team?.update { state ->
                    val item = state.items[id] ?: return@update state
                    state.copy(items = state.items + (id to item.copy(evidence = evidence.take(EVIDENCE_MAX))))
                }
            }
            ok("completed", id)
        } else {
            fail("not_your_task: only the owner can complete $id")
        }
    }

    "block" -> {
        val id = store.resolveId(conversationId, params["task_id"]?.jsonPrimitive?.contentOrNull.orEmpty())
        val reason = params["reason"]?.jsonPrimitive?.contentOrNull.orEmpty()
        when {
            reason.isBlank() -> fail("reason_required: say what you are waiting for")
            store.block(id, member, reason) -> ok("blocked", id)
            else -> fail("not_your_task: only the owner can park $id")
        }
    }

    "drop" -> {
        val id = store.resolveId(conversationId, params["task_id"]?.jsonPrimitive?.contentOrNull.orEmpty())
        if (store.drop(id)) ok("dropped", id) else fail("not_droppable: $id is already closed")
    }

    "plan" -> planTeamTask(store, params, conversationId, member, memberNames, team)

    else -> fail("unknown_action: use add, claim, assign, complete, block, drop or plan")
}

/** The lead's plan for the room's team task: board items with an assignee, a goal and a kind. */
private suspend fun planTeamTask(
    store: RoomTaskStore,
    params: JsonObject,
    conversationId: String,
    member: String,
    memberNames: Map<String, String>,
    team: RoomTeamAccess?,
): JsonObject {
    val access = team ?: return fail("no_team_task: plans are for a team task the owner started")
    val state = access.read()
    val lead = state?.lead
    return when {
        state == null || !state.active -> fail("no_team_task: plans are for a team task the owner started")
        member != lead -> fail("lead_only: only ${memberNames[lead] ?: "the lead"} plans this task")
        planPhase(state) == null -> fail("not_now: the plan is made while planning or checking")
        planPhase(state) == TeamPhase.CHECK && state.replansLeft <= 0 -> fail("no_replans_left: finish with what there is or ask the owner")
        planItems(params["items"]).none { !it["title"]?.jsonPrimitive?.contentOrNull.isNullOrBlank() } ->
            fail("items_required: give 1-${RoomTaskFlow.MAX_ITEMS} items, each with a title")
        else -> {
            stringList(params["drop_ids"]).forEach { raw ->
                val id = store.resolveId(conversationId, raw)
                if (id in state.items) store.drop(id)
            }
            val live = store.read(conversationId).count { row ->
                row.id in state.items && row.status != RoomTaskEntity.Status.DROPPED.wire && row.status != RoomTaskEntity.Status.DONE.wire
            }
            val room = memberNames.filterKeys { it in access.roster }
            val added = LinkedHashMap<String, TeamItem>()
            val shown = kotlinx.serialization.json.buildJsonArray {
                planItems(params["items"]).take((RoomTaskFlow.MAX_ITEMS - live).coerceAtLeast(0)).forEach { item ->
                    val title = item["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val goal = item["goal"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                    val doneWhen = item["done_when"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                    val named = item["assignee"]?.jsonPrimitive?.contentOrNull.orEmpty().trim().removePrefix("@")
                    val assignee = room.entries.firstOrNull { it.value.equals(named, ignoreCase = true) }?.key ?: member
                    val kind = if (item["kind"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase() == TeamItem.KIND_ACT) TeamItem.KIND_ACT else TeamItem.KIND_READ
                    val detail = listOfNotNull(
                        goal.takeIf { it.isNotEmpty() }?.let { "Goal: $it" },
                        doneWhen.takeIf { it.isNotEmpty() }?.let { "Done when: $it" },
                    ).joinToString("\n").ifEmpty { null }
                    val id = store.add(conversationId, title, detail, createdBy = member, roundId = state.id) ?: return@forEach
                    added[id] = TeamItem(assignee = assignee, kind = kind, goal = goal.take(300), doneWhen = doneWhen.take(300))
                    add(
                        buildJsonObject {
                            put("id", RoomTaskFlow.shortId(id))
                            put("title", title.trim().take(RoomTaskStore.TITLE_MAX))
                            put("assignee", memberNames[assignee] ?: "you")
                            put("kind", kind)
                        }
                    )
                }
            }
            if (added.isEmpty()) {
                fail("items_required: give 1-${RoomTaskFlow.MAX_ITEMS} items, each with a title")
            } else {
                access.update { current ->
                    current.copy(
                        items = current.items + added,
                        replansLeft = if (planPhase(current) == TeamPhase.CHECK) current.replansLeft - 1 else current.replansLeft,
                    )
                }
                buildJsonObject {
                    put("ok", true)
                    put("action", "planned")
                    put("items", shown)
                }
            }
        }
    }
}

/** The phase a plan counts for: planning, or a check (a replan); also while waiting to go back to one. */
private fun planPhase(state: TeamTaskState): TeamPhase? {
    val phase = if (state.phase == TeamPhase.ASK_OWNER) state.resumeTo else state.phase
    return phase?.takeIf { it == TeamPhase.PLANNING || it == TeamPhase.CHECK }
}

private fun stringList(element: kotlinx.serialization.json.JsonElement?): List<String> =
    (element as? kotlinx.serialization.json.JsonArray)?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
        ?: element?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
        ?: emptyList()

private fun planItems(element: kotlinx.serialization.json.JsonElement?): List<JsonObject> =
    (element as? kotlinx.serialization.json.JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

private const val EVIDENCE_MAX = 8

/**
 * Every `ok` here means a conditional UPDATE returned 1 (or the row was
 * inserted), which IS a readback: the store saw the change it asked for. Declaring it VERIFIED is
 * therefore honest, and it is what the effect-coverage ratchet demands of a mutating tool.
 */
private fun ok(action: String, id: String): JsonObject =
    buildJsonObject {
        put("ok", true)
        put("action", action)
        put("task_id", id)
    }

private fun fail(reason: String): JsonObject =
    buildJsonObject {
        put("ok", false)
        put("error", reason)
    }
