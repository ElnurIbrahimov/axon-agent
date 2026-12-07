package me.rerere.rikkahub.room

import android.util.Log
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.ui.UIMessage
import kotlin.uuid.Uuid

/** How readily a member speaks when nobody named anyone. */
@Serializable
enum class RoomVoice {
    /** Only when @named (or @everyone). */
    @SerialName("named")
    NAMED_ONLY,

    /** Joins the wave, but answers only with something the others probably don't know. */
    @SerialName("quiet")
    QUIET,

    @SerialName("normal")
    NORMAL,

    /** Joins in freely: a light remark or a reaction is welcome. */
    @SerialName("chatty")
    CHATTY,
}

/** What a room spent today (local day, `yyyy-MM-dd`). */
@Serializable
data class RoomSpend(
    val day: String = "",
    val usd: Double = 0.0,
    /** Uncached input + output tokens of every turn and helper call, priced or not. */
    val tokens: Long = 0,
    /**
     * The part of [tokens] written by members whose model has no price (a sign-in or a local
     * server): only these count toward the room's token allowance ([RoomConfig.overBudget]).
     */
    val unpricedTokens: Long = 0,
)

/** How one member's turn ended in the last round (for the roster strip after a reload). */
@Serializable
data class RoomMemberOutcome(
    val member: String,
    /** spoke | passed | failed | parked | stopped | reacted */
    val outcome: String,
    /** A raised hand's one line ("PASS: museum is closed Mondays"). */
    val gist: String? = null,
)

/** One member's time and cost on a message, for the closing line's receipt. */
@Serializable
data class RoomMemberReceipt(
    val member: String,
    val ms: Long = 0,
    /** Null when its model has no price. */
    val costUsd: Double? = null,
)

@Serializable
data class RoomRoundRecord(
    val anchorId: String? = null,
    val outcomes: List<RoomMemberOutcome> = emptyList(),
    val hops: Int = 0,
    val costUsd: Double? = null,
    val endedAtMs: Long = 0,
    /** How long the room worked on the message, a sum-up or "let them continue" added; 0 = not recorded. */
    val workedMs: Long = 0,
    /** Each member's time and cost on the message. */
    val receipts: List<RoomMemberReceipt> = emptyList(),
    /** Stopped before the round could finish (Stop, or the round broke): it did not settle. */
    val stopped: Boolean = false,
) {
    /**
     * This round's record after [previous]: on the same message (a sum-up, a raised hand let in,
     * "let them continue", a team task's next step) the time and each member's receipt add up,
     * and each member keeps its latest outcome (one still waiting on an approval from an earlier
     * part stays waiting). A price missing on either side leaves that member with none, rather
     * than a figure that is quietly short.
     */
    fun after(previous: RoomRoundRecord?): RoomRoundRecord {
        if (previous == null || anchorId == null || previous.anchorId != anchorId) return this
        val receipts = (previous.receipts + receipts).groupBy { it.member }.map { (member, parts) ->
            val costs = parts.map { it.costUsd }
            RoomMemberReceipt(
                member = member,
                ms = parts.sumOf { it.ms },
                costUsd = if (costs.all { it != null }) costs.sumOf { it!! } else null,
            )
        }
        val latest = outcomes.map { it.member }.toSet()
        return copy(
            outcomes = previous.outcomes.filter { it.member !in latest } + outcomes,
            workedMs = previous.workedMs + workedMs,
            receipts = receipts,
        )
    }

    /**
     * [member] waited on his OK in this round and carried on: its outcome is now [outcome]
     * (spoke, passed, failed, or parked again), so a round it was holding open can settle and show
     * its closing line. Unchanged unless the member is recorded as parked here and [messageId] is
     * one of this round's messages ([messages]: after its anchor, before his next message).
     */
    fun resumed(member: Uuid, messageId: Uuid, outcome: String, messages: List<UIMessage>): RoomRoundRecord {
        val key = member.toString()
        if (outcomes.none { it.member == key && it.outcome == PARKED }) return this
        val start = messages.indexOfFirst { it.id.toString() == anchorId }
        if (start < 0) return this
        val round = messages.drop(start + 1).takeWhile { !RoomAside.opensRound(it) }
        if (round.none { it.id == messageId }) return this
        return copy(outcomes = outcomes.map { if (it.member == key && it.outcome == PARKED) it.copy(outcome = outcome) else it })
    }

    companion object {
        private const val PARKED = "parked"

        /**
         * One round's own working time, from its own start: a team task's next step starts its own
         * clock (the room's live state keeps the first step's start while the task runs).
         */
        fun workedMs(startedAtMs: Long, endedAtMs: Long): Long = (endedAtMs - startedAtMs).coerceAtLeast(0)
    }
}

/**
 * How the room answers a message that names nobody: the one choice behind [RoomConfig.parallel]
 * and [RoomConfig.leadFirst], which used to be two switches that contradicted each other.
 */
enum class RoomAnswers {
    /** One answers first (the one named, else the host); the others read it and add what is new. */
    LEAD_FIRST,

    /** Everyone answers on their own, without reading each other. */
    ALL_AT_ONCE,

    /** The older rounds: one after another. */
    TAKE_TURNS,
}

/**
 * What a room is for. A chat room (the default) talks like a group chat of characters; a work room
 * keeps the board, the team task and the closing line with its chips.
 */
@Serializable
enum class RoomKind {
    @SerialName("social")
    SOCIAL,

    @SerialName("work")
    WORK;

    companion object {
        /** WORK when [purpose] reads like a task or a goal, or work is live in the room ([liveWork]); else SOCIAL. */
        fun infer(purpose: String, liveWork: Boolean = false): RoomKind =
            if (liveWork || readsLikeWork(purpose)) WORK else SOCIAL

        fun readsLikeWork(purpose: String): Boolean {
            // "Board games night" is a chat: the board there is a game board.
            val text = BOARD_GAMES.replace(purpose.trim().lowercase(), " ").trim()
            return text.isNotEmpty() && (WORK_WORDS.containsMatchIn(text) || WORK_STEMS.containsMatchIn(text))
        }

        private val BOARD_GAMES = Regex("(?<![\\p{L}\\p{N}])board\\s+games?(?![\\p{L}\\p{N}])")

        // Whole words, so "planet" or "boardwalk" stay a chat. The old template rooms ("Sparring
        // pair", "Investment council", "Brainstorm") read as work too.
        private val WORK_WORDS = Regex(
            "(?<![\\p{L}\\p{N}])(plan|plans|planning|planned|planner|decide|decides|deciding|decision|decisions|project|projects|" +
                "advise|adviser|advisers|advisor|advisors|advisory|board|boards|research|researching|review|reviews|reviewing|" +
                "launch|launches|launching|budget|budgets|budgeting|strategy|strategies|strategic|task|tasks|goal|goals|" +
                "roadmap|roadmaps|deadline|deadlines|sprint|sprints|sparring|council|councils|brainstorm|brainstorming|coding)" +
                "(?![\\p{L}\\p{N}])",
        )

        // Russian and Azerbaijani: the start of a word is enough ("планируем", "layihələr"), but
        // never "планета" (planet) or "планшет" (tablet).
        private val WORK_STEMS = Regex(
            "(?<![\\p{L}\\p{N}])(план(?!ет|шет)|решени|решить|проект|совет|исследова|обзор|ревью|запуск|бюджет|стратег|задач|цель|цели|" +
                "дедлайн|спринт|qərar|layihə|məsləhət|şura|araşdır|tədqiq|icmal|başlat|büdcə|strategiya|tapşırıq|məqsəd)",
        )
    }
}

/**
 * A room's own settings, stored as one JSON column on the conversation (`room_config`), so a new
 * setting never needs a schema change. Unknown keys are ignored, so an older build keeps working.
 */
@Serializable
data class RoomConfig(
    /** Member id -> voice; missing = [RoomVoice.NORMAL]. */
    val voices: Map<String, RoomVoice> = emptyMap(),
    /** Member id -> model id used in this room only. */
    val models: Map<String, String> = emptyMap(),
    /** Daily spending limit for the room in USD; 0 or less = no limit (see [capUsd]). */
    val dailyCapUsd: Double = DEFAULT_DAILY_CAP_USD,
    /** Agents may hand work to each other (up to [MAX_HOPS] times per message). */
    val agentTalk: Boolean = true,
    val purpose: String = "",
    /** Everyone answers at once (the parallel engine); off = the older one-at-a-time rounds. */
    val parallel: Boolean = true,
    /**
     * Lead first: one member answers (the one named, else the host), then the others read it and
     * add something new, disagree, react or stay quiet. Off = everyone answers at once without
     * reading each other. @everyone and "Decide:" stay blind either way: there independence is
     * the point. A room saved before this setting existed reads the default.
     */
    val leadFirst: Boolean = true,
    /** A quick check picks who answers an unaddressed message (see [RoomSelector]); off = all. */
    val smartPick: Boolean = true,
    /**
     * After everyone answers at once, the members who answered read each other's answers and
     * react once (agree, disagree with a reason, or add). Off by default: one more turn each.
     */
    val reactRound: Boolean = false,
    val spend: RoomSpend = RoomSpend(),
    val lastRound: RoomRoundRecord? = null,
    /** The room's team task, running or the last one (see [RoomTaskFlow]). */
    val teamTask: TeamTaskState? = null,
    /** Today's minutes (the Today page shows them). */
    val minutes: RoomMinutes? = null,
    /** Where the room stood after its last round with several speakers ([RoomStanding]). */
    val standing: RoomStanding? = null,
    /** Morning standup hour (0-23); null = no standup. */
    val standupHour: Int? = null,
    /** The day the last standup ran (ISO date). */
    val lastStandupDay: String = "",
    /** An aside ([RoomAside]): the room it was taken from. Null for a room of its own. */
    val asideOf: Uuid? = null,
    /** An aside: the reply in [asideOf] that was taken aside. */
    val asideFrom: Uuid? = null,
    /**
     * How hard every member thinks in this room (a [ReasoningLevel] name), picked from the "+"
     * sheet. Null = each agent keeps its own level.
     */
    val reasoning: String? = null,
    /** What he picked the room to be (new-room sheet, room settings); null = read from the room ([kindOf]). */
    val kind: RoomKind? = null,
    /** He chose [dailyCapUsd] himself; until then a chat room gets [SOCIAL_CAP_FACTOR] times the default. */
    val capChosen: Boolean = false,
) {
    /**
     * Chat or work: his pick, else read once from the purpose and a team task, running or finished
     * (a room he ran one in was used for work). Nothing is stored until he picks. N4: open board
     * items no longer count (every room used to get the board tools, so a chat like "Night owls"
     * could have items on its board and read as work).
     */
    fun kindOf(): RoomKind = kind ?: RoomKind.infer(purpose, liveWork = teamTask != null)

    /** The board, claims and team-task tools (and their rules) ride a work room, or a team task while it runs. */
    fun carriesWork(): Boolean = kindOf() == RoomKind.WORK || teamTask?.active == true

    /** The daily limit, or null when the room has none. A chat room's default is looser. */
    val capUsd: Double?
        get() {
            val defaulted = !capChosen && dailyCapUsd == DEFAULT_DAILY_CAP_USD && kindOf() == RoomKind.SOCIAL
            return (if (defaulted) DEFAULT_DAILY_CAP_USD * SOCIAL_CAP_FACTOR else dailyCapUsd).takeIf { it > 0.0 }
        }

    /** The room with the daily limit he picked ([usd] 0 = none). */
    fun withCap(usd: Double): RoomConfig = copy(dailyCapUsd = usd, capChosen = true)

    /** The room's thinking level, or null when each agent keeps its own (or the name is unknown). */
    val reasoningLevel: ReasoningLevel?
        get() = reasoning?.let { name -> ReasoningLevel.entries.firstOrNull { it.name == name } }

    /** How the room answers, read from the two settings (a room saved with the old switches reads as what it meant). */
    val answers: RoomAnswers
        get() = when {
            !parallel -> RoomAnswers.TAKE_TURNS
            leadFirst -> RoomAnswers.LEAD_FIRST
            else -> RoomAnswers.ALL_AT_ONCE
        }

    /** The room set to answer as [choice]; the engine reads [parallel] and [leadFirst] as before. */
    fun withAnswers(choice: RoomAnswers): RoomConfig = when (choice) {
        RoomAnswers.LEAD_FIRST -> copy(parallel = true, leadFirst = true)
        RoomAnswers.ALL_AT_ONCE -> copy(parallel = true, leadFirst = false)
        RoomAnswers.TAKE_TURNS -> copy(parallel = false)
    }

    fun voiceOf(member: Uuid): RoomVoice = voices[member.toString()] ?: RoomVoice.NORMAL

    fun modelOf(member: Uuid): Uuid? = models[member.toString()]?.let(::parseUuid)

    /**
     * Whether today's limit is reached: money, or the unpriced members' own tokens against an
     * allowance of [DAILY_TOKEN_CAP] per [DEFAULT_DAILY_CAP_USD] of the limit, so raising the limit
     * raises both and "No limit" lifts both.
     */
    fun overBudget(day: String): Boolean {
        val cap = capUsd ?: return false
        val spent = spentToday(day)
        return spent.usd >= cap || spent.unpricedTokens >= unpricedTokenAllowance(cap)
    }

    /** Today's spend, or nothing when the stored day is another day. */
    fun spentToday(day: String): RoomSpend = if (spend.day == day) spend else RoomSpend(day = day)

    companion object {
        const val DEFAULT_DAILY_CAP_USD = 0.50

        /** A chat room's default limit is this many times the work default. */
        const val SOCIAL_CAP_FACTOR = 2.0

        /** Uncached tokens a day, per [DEFAULT_DAILY_CAP_USD] of the room's limit, for members whose model has no price. */
        const val DAILY_TOKEN_CAP = 400_000L

        /** The unpriced members' daily token allowance under a limit of [capUsd]. */
        fun unpricedTokenAllowance(capUsd: Double): Long = (DAILY_TOKEN_CAP * (capUsd / DEFAULT_DAILY_CAP_USD)).toLong()

        /** Agent-to-agent hand-offs per owner message before the room asks to continue. */
        const val MAX_HOPS = 3

        /** A chat room: member-to-member turns per owner message, free (he is never asked to let them go on). */
        const val SOCIAL_HOPS = 2

        /**
         * A chat room this size or smaller: after the first reply each other member takes its own
         * turn, with no read call deciding for it. Bigger chat rooms keep the read.
         */
        const val SOCIAL_OPEN_MAX = 5

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
            explicitNulls = false
        }

        fun decode(raw: String?): RoomConfig {
            if (raw.isNullOrBlank()) return RoomConfig()
            return try {
                json.decodeFromString(serializer(), raw)
            } catch (bad: Exception) {
                Log.w("RoomConfig", "unreadable room_config; using defaults", bad)
                RoomConfig()
            }
        }

        fun encode(config: RoomConfig): String = json.encodeToString(serializer(), config)

        private fun parseUuid(raw: String): Uuid? = try {
            Uuid.parse(raw)
        } catch (notAnId: IllegalArgumentException) {
            null
        }
    }
}
