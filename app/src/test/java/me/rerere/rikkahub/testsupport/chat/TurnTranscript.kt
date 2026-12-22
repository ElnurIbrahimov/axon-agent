package me.rerere.rikkahub.testsupport.chat

import android.app.Notification
import android.app.NotificationManager
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.TurnDone
import me.rerere.rikkahub.testsupport.SourcePin
import me.rerere.rikkahub.utils.JsonInstant

/**
 * Writes down what a scripted chat did, stage by stage: every request the model got, the work after
 * the turn, the chat as it was saved, the error cards, the notices, the status line, the queue. The
 * same chat gives the same text on every run and every machine ([text]); what is left out or
 * replaced to get there is listed at [LEFT_OUT], [TIMES] and [stableText].
 *
 * It names only what the owner, the provider and the database see, so the code behind a turn can be
 * moved without touching a transcript.
 */
internal class TurnTranscript(private val rig: ChatEngineRig, private val chat: Uuid) {

    // Held as the open chat screen holds it: an idle session is dropped after five seconds, and its
    // queue and live state with it.
    private val session = rig.service.getOrCreateSession(chat).also { it.acquire() }
    private val turnsEnded = CopyOnWriteArrayList<TurnDone>()
    private val stages = mutableListOf<JsonElement>()

    private var requestsWritten = 0
    private var routerWritten = 0
    private var sideWritten = 0
    private var cardsWritten = 0
    private var turnsWritten = 0
    private var failuresSeen = 0
    private var changedAt = rig.service.getConversationFlow(chat).value.updateAt

    init {
        // The status line is written down as each request goes out: a watcher of the line itself
        // misses a value that is replaced before it looks, so its list would differ between runs.
        rig.provider.statusNow = { rig.service.sessions[chat]?.processingStatus?.value }
        rig.provider.diskNow = ::onDisk
        // A title that comes back while the turn saves for the last time may be written over on disk.
        rig.provider.sideWaits = { while (session.getJob() != null) kotlinx.coroutines.delay(5) }
        rig.scope.launch { rig.service.turnDoneFlow.collect { if (it.conversationId == chat) turnsEnded += it } }
        // Returns once the collector above listens.
        rig.drive { }
    }

    /**
     * Waits until [until] holds and the turn and the work after it are over, then writes down what
     * happened since the stage before. [finished]: a reply finished in this stage, so the wait
     * includes the mark behind the sidebar's unread dot (written on a thread of its own).
     */
    fun stage(name: String, finished: Boolean = true, until: (Conversation) -> Boolean = { true }) {
        rig.awaitState(chat, STAGE_TIMEOUT_MS, until)
        awaitQuiet()
        if (finished) {
            rig.awaitValue(STAGE_TIMEOUT_MS, { "$name: the finished reply was never marked for the unread dot" }) {
                rig.drive { rig.repo.readMarks(chat) }?.takeIf { it.replyDoneAt > 0 }
            }
        }
        val requests = rig.provider.requests.drop(requestsWritten).also { requestsWritten += it.size }
        val router = rig.provider.routerPrompts.drop(routerWritten).also { routerWritten += it.size }
        val side = rig.provider.sideRequests.drop(sideWritten).also { sideWritten += it.size }
        val cards = rig.service.errors.value.drop(cardsWritten).also { cardsWritten += it.size }
        val ended = turnsEnded.drop(turnsWritten).also { turnsWritten += it.size }
        val marks = rig.drive { rig.repo.readMarks(chat) }
        val row = checkNotNull(rig.persisted(chat)) { "$name: the chat is not in the database" }
        val movedUp = row.updateAt > changedAt
        changedAt = row.updateAt
        val saved = json(row)
        val live = json(rig.service.getConversationFlow(chat).value)
        val queue = session.messageQueue.state.value
        stages += buildJsonObject {
            put("stage", name)
            put("requests", JsonArray(requests.map(::request)))
            put("routerAsked", JsonArray(router.map { JsonPrimitive(it) }))
            put("workAfterTheTurn", sideWork(side))
            put("savedChat", saved)
            // When it changed last is left out; that it moves to the top of his list is not.
            put("movedUp", movedUp)
            // The chat in memory is what he sees; it is written only where it says something else.
            if (stable(live) != stable(saved)) put("chatOnScreen", live)
            put("cards", JsonArray(cards.filter { it.conversationId == chat || it.conversationId == null }.map(::card)))
            put("notices", notices())
            put("statusLeft", session.processingStatus.value)
            put("queuePaused", queue.paused)
            put("queued", JsonArray(queue.messages.map { message -> parts(message.parts) }))
            put("turnsEnded", JsonArray(ended.map(::turnEnd)))
            put("unread", marks != null && marks.replyDoneAt > marks.lastReadAt)
        }
    }

    /** The whole transcript: ids become counters in the order they first appear. */
    fun text(name: String): String {
        val whole = buildJsonObject {
            put("chat", name)
            put("stages", JsonArray(stages))
        }
        val pretty = PRETTY.encodeToString(JsonElement.serializer(), checkNotNull(stable(whole)))
        val counters = HashMap<String, String>()
        return ID.replace(pretty) { found -> counters.getOrPut(found.value.lowercase()) { "id-${counters.size + 1}" } } + "\n"
    }

    /** No turn runs, and nothing but this transcript holds the chat (a title or an extraction at work does). */
    private fun awaitQuiet() {
        var quiet = 0
        rig.awaitValue(STAGE_TIMEOUT_MS, { "the turn, or the work after it, never ended" }) {
            quiet = if (working()) 0 else quiet + 1
            quiet.takeIf { it >= QUIET_READS }
        }
    }

    private fun working(): Boolean {
        if (session.getJob() != null) return true
        val holders = session.acquire()
        session.release()
        return holders > 2
    }

    /**
     * What a restart would find if the app were killed as this request goes out, read straight from
     * the database (the rig's own reads wait behind the engine's work). It names only what the engine
     * has saved and waited for by then, so it is the same on every run: the messages, the reply's
     * words and stop mark (saved when a call starts and when an attempt ends), and after a failed
     * attempt its calls' results. In the middle of a turn a result follows within half a second, so
     * there it is left out.
     */
    private fun onDisk(): String {
        val failed = rig.provider.failedReplies.get()
        val afterFailure = failed > failuresSeen
        failuresSeen = failed
        val shown = rig.db.openHelper.readableDatabase
            .query(
                "SELECT messages, select_index FROM message_node WHERE conversation_id = ? AND branch_owner IS NULL ORDER BY node_index",
                arrayOf(chat.toString()),
            )
            .use { rows ->
                buildList {
                    while (rows.moveToNext()) {
                        val versions = JsonInstant.decodeFromString(ListSerializer(UIMessage.serializer()), rows.getString(0))
                        add(versions.getOrElse(rows.getInt(1)) { versions.first() })
                    }
                }
            }
        val last = shown.lastOrNull() ?: return "nothing"
        val calls = last.getTools()
        val results = if (afterFailure) ", ${calls.count { it.isExecuted }} of ${calls.size} calls with a result" else ""
        return "${shown.size} messages, the last by the ${last.role.name.lowercase()}: " +
            "${last.toText().length} characters, stop mark ${last.stopReason ?: "none"}$results"
    }

    private fun json(conversation: Conversation): JsonElement =
        JsonInstant.encodeToJsonElement(Conversation.serializer(), conversation)

    private fun parts(parts: List<UIMessagePart>): JsonElement =
        JsonInstant.encodeToJsonElement(ListSerializer(UIMessagePart.serializer()), parts)

    private fun request(sent: GatedScriptedProvider.Recorded): JsonObject = buildJsonObject {
        put("model", sent.modelId)
        put("streamed", sent.streamed)
        put("thinking", sent.reasoningLevel?.name)
        put("maxTokens", sent.maxTokens)
        put("temperature", sent.temperature)
        put("topP", sent.topP)
        put("cacheKey", sent.sessionId)
        put("statusLine", sent.status)
        put("onDisk", sent.onDisk)
        put("tools", sent.toolNames.joinToString(", "))
        put("providerTools", sent.builtInTools.map { it.toString() }.sorted().joinToString(", "))
        put("headers", sent.headers.joinToString(", ") { "${it.name}: ${it.value}" })
        put("body", JsonObject(sent.customBody.associate { it.key to it.value }))
        put(
            "messages",
            JsonArray(
                sent.messages.map { message ->
                    buildJsonObject {
                        put("role", message.role.name.lowercase())
                        put("parts", parts(message.parts))
                    }
                },
            ),
        )
    }

    /** Titles, extractions and checks run at the same time, so they are sorted. */
    private fun sideWork(sent: List<GatedScriptedProvider.Recorded>): JsonArray = JsonArray(
        sent.map { call ->
            val prompt = call.messages.joinToString("\n") { it.toText() }
            buildJsonObject {
                put("model", call.modelId)
                put("thinking", call.reasoningLevel?.name)
                put("maxTokens", call.maxTokens)
                // The rules of an extraction carry the clock: its first line and what it reads are kept.
                put("asks", if (EXCHANGE in prompt) prompt.lineSequence().first() + EXCHANGE + prompt.substringAfter(EXCHANGE) else prompt)
            }
        }.sortedBy { ID.replace(it.toString(), "") },
    )

    private fun card(shown: ChatError): JsonObject = buildJsonObject {
        put("title", shown.title)
        put("says", generateSequence(shown.error) { it.cause }.take(4).joinToString(" <- ") { it.message ?: it.javaClass.simpleName })
        put("kind", shown.kind.name)
        put("origin", shown.origin.name)
        put("solution", shown.solution?.name)
    }

    private fun turnEnd(done: TurnDone): JsonObject = buildJsonObject {
        put("startedBy", if (done.startedInApp) "him, in the app" else "someone or something else")
        put("lastReplyBefore", done.replyBefore?.messageId?.toString())
    }

    /** What the shade shows now. */
    private fun notices(): JsonArray {
        val manager = rig.app.getSystemService(NotificationManager::class.java)
        return JsonArray(
            manager.activeNotifications.sortedBy { "${it.tag != null} ${it.id}" }.map { shown ->
                val notice: Notification = shown.notification
                fun words(extra: String): String? = notice.extras.getCharSequence(extra)?.toString()
                buildJsonObject {
                    put("id", shown.id)
                    put("tag", shown.tag)
                    put("channel", notice.channelId)
                    put("title", words(Notification.EXTRA_TITLE))
                    put("text", words(Notification.EXTRA_TEXT))
                    put("under", words(Notification.EXTRA_SUB_TEXT))
                    put("buttons", notice.actions?.joinToString(", ") { it.title.toString() })
                }
            },
        )
    }

    companion object {
        private const val STAGE_TIMEOUT_MS = 60_000L

        /** Quiet this many reads in a row: a job launched from another thread shows on the next one. */
        private const val QUIET_READS = 3

        private const val EXCHANGE = "\nExchange:\n"

        /** When something was written and how long it took: never the same twice. */
        private val LEFT_OUT = setOf("createdAt", "createAt", "updateAt", "builtAtMs", "sinceMs", "workedMs", "ms")

        /** Times that also say whether something happened at all: kept as "<time>". */
        private val TIMES = setOf("finishedAt", "executionStartedAt", "endedAtMs", "atMs")

        private val ID = Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
        private val TODAY = Regex("""Today is [^\n]*""")
        private val ISO_DAY = Regex("""\b\d{4}-\d{2}-\d{2}\b""")
        private val MINUTES_LEFT = Regex("""about \d+ minute\(s\)""")
        private val COMPACTION_CARD = Regex("""context_compaction_\d+_""")
        private val TOKEN_ESTIMATE = Regex(""""source_token_estimate":\d+""")

        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        private val PRETTY = Json {
            prettyPrint = true
            prettyPrintIndent = "  "
        }

        /**
         * [element] without what changes from run to run, and without what says nothing (null, false,
         * 0, "", an empty list or object: a field that gets a value, or loses it, still shows).
         * A text of several lines becomes a list of them, so a difference is one line. Null: nothing left.
         */
        private fun stable(element: JsonElement, name: String? = null): JsonElement? = when (element) {
            is JsonNull -> null
            is JsonObject -> element.entries
                .filterNot { it.key in LEFT_OUT }
                .mapNotNull { (key, value) -> stable(value, key)?.let { key to it } }
                .takeIf { it.isNotEmpty() }
                ?.let { JsonObject(it.toMap()) }
            is JsonArray -> element.takeIf { it.isNotEmpty() }?.let { list -> JsonArray(list.map { stable(it, name) ?: JsonNull }) }
            is JsonPrimitive -> when {
                element.isString && element.content.isEmpty() -> null
                !element.isString && (element.booleanOrNull == false || element.content.toDoubleOrNull() == 0.0) -> null
                name in TIMES -> JsonPrimitive("<time>")
                element.isString -> stableText(element.content).let { text ->
                    if ('\n' in text) JsonArray(text.split('\n').map { JsonPrimitive(it) }) else JsonPrimitive(text)
                }
                else -> element
            }
        }

        /**
         * The day a request names, the minutes a turn has left, and in a compaction's card its time
         * and its token estimate (the estimator learns from every earlier request in the process).
         */
        private fun stableText(text: String): String = text
            .replace("\r\n", "\n")
            .replace(TODAY, "Today is <day>")
            .replace(ISO_DAY, "<day>")
            .replace(MINUTES_LEFT, "about <n> minute(s)")
            .replace(COMPACTION_CARD, "context_compaction_<time>_")
            .replace(TOKEN_ESTIMATE, "\"source_token_estimate\":\"<n>\"")
    }
}

/**
 * The recorded transcripts (`app/src/test/resources/turn-transcripts/`), one JSON file per chat.
 *
 * Recording is a decision, never a side effect: only with the environment variable
 * `TURN_TRANSCRIPTS_RECORD=1` (Gradle's test worker inherits the environment; a `-D` or `-P` property
 * stays in the daemon). Without it a missing file fails and a different one fails with the first
 * difference. `TURN_TRANSCRIPTS_PLAYS=n` plays each chat n times and wants the same text every time;
 * recording plays it three times before it writes. `TURN_TRANSCRIPTS_LOOP=io` runs the loop on a
 * thread of its own as on the phone (never while recording): what he and the provider see must be
 * the same there.
 */
internal object TurnTranscripts {

    private const val RECORDED = "app/src/test/resources/turn-transcripts"
    private const val PLAYED = "app/build/reports/turn-transcripts"

    private val recording: Boolean get() = System.getenv("TURN_TRANSCRIPTS_RECORD") == "1"

    val loopDispatcher: CoroutineDispatcher
        get() = if (System.getenv("TURN_TRANSCRIPTS_LOOP") == "io" && !recording) Dispatchers.IO else Dispatchers.Main

    private val plays: Int
        get() = System.getenv("TURN_TRANSCRIPTS_PLAYS")?.toIntOrNull()?.coerceAtLeast(1) ?: if (recording) 3 else 1

    /** Compares what [play] did with the recorded transcript [name] (or records it, see above). */
    fun check(name: String, play: () -> String) {
        val first = play()
        for (again in 2..plays) {
            difference(first, play())?.let { throw AssertionError("$name: play $again is not the same as the first one\n$it") }
        }
        val recorded = SourcePin.file("$RECORDED/$name.json")
        if (recording) {
            recorded.parentFile?.mkdirs()
            recorded.writeText(first)
            println("turn transcript recorded: ${recorded.path}")
            return
        }
        if (!recorded.isFile) {
            throw AssertionError(
                "no transcript $RECORDED/$name.json. Record it on purpose, from code known to be right: " +
                    "TURN_TRANSCRIPTS_RECORD=1 and this test class",
            )
        }
        // A Windows checkout may hold CRLF.
        val expected = recorded.readBytes().decodeToString().replace("\r\n", "\n")
        val difference = difference(expected, first) ?: return
        val played = SourcePin.file("$PLAYED/$name.json")
        played.parentFile?.mkdirs()
        played.writeText(first)
        throw AssertionError("$name: the turn did something else than $RECORDED/$name.json says (this run: $PLAYED/$name.json)\n$difference")
    }

    /** The first place [actual] differs from [expected], or null when the two texts are the same. */
    internal fun difference(expected: String, actual: String): String? {
        if (expected == actual) return null
        return first(Json.parseToJsonElement(expected), Json.parseToJsonElement(actual), "")
            ?: "only the order of fields or the layout differs"
    }

    private fun first(expected: JsonElement, actual: JsonElement, at: String): String? = when {
        expected is JsonObject && actual is JsonObject -> (expected.keys + actual.keys).firstNotNullOfOrNull { key ->
            val was = expected[key]
            val now = actual[key]
            when {
                was == null -> "$at/$key is new:\n  ${short(now.toString())}"
                now == null -> "$at/$key is gone, it was:\n  ${short(was.toString())}"
                else -> first(was, now, "$at/$key")
            }
        }
        expected is JsonArray && actual is JsonArray ->
            (0 until maxOf(expected.size, actual.size)).firstNotNullOfOrNull { index ->
                val was = expected.getOrNull(index)
                val now = actual.getOrNull(index)
                val place = "$at[${index + 1}]"
                when {
                    was == null -> "$place is new:\n  ${short(now.toString())}"
                    now == null -> "$place is gone, it was:\n  ${short(was.toString())}"
                    else -> first(was, now, place)
                }
            }
        expected == actual -> null
        else -> {
            val was = expected.toString()
            val now = actual.toString()
            // Both from a little before the place they part.
            val from = (was.commonPrefixWith(now).length - 40).coerceAtLeast(0)
            "$at\n  was: ${short(was, from)}\n  now: ${short(now, from)}"
        }
    }

    private fun short(text: String, from: Int = 0): String {
        val shown = text.drop(from).take(SHOWN_CHARS)
        return (if (from > 0) "…" else "") + shown + (if (from + shown.length < text.length) "…" else "")
    }

    private const val SHOWN_CHARS = 300
}
