package me.rerere.rikkahub.room

import kotlin.uuid.Uuid

/**
 * audit/rooms P3 - who gets a turn, in what order, and when the round stops.
 *
 * The caps are the cost model. A room is not "chat with N assistants"; it is at most
 * [MAX_WAKES_PER_ROUND] model turns per user message, with the mode deciding *which* turns:
 *
 * | mode          | wakes                                                     |
 * |---------------|-----------------------------------------------------------|
 * | `mention`     | the named members in mention order, else the host          |
 * | `host_invites`| the host, then at most one member the host names in reply  |
 * | `open_floor`  | every member, host first, capped                           |
 *
 * Invariants enforced here (and re-checked by [RoomRoundRunner] as defence in depth):
 * no member is woken twice in a round, nobody wakes themselves, and the total never exceeds
 * [MAX_WAKES_PER_ROUND].
 */
object RoomScheduler {

    /**
     * Hard cap per user message. Three is deliberate: the fourth turn of a room is almost
     * always an agent answering another agent, which the user can get more cheaply by asking
     * again. It also bounds the worst case of an `open_floor` room at 3x a 1:1 turn.
     */
    const val MAX_WAKES_PER_ROUND = 3

    /** Roster cap (matches the picker). The sheet recommends 2-3: transcripts get unreadable. */
    const val MAX_MEMBERS = 6

    /** Below two members a room is a chat with extra prompt cost. */
    const val MIN_MEMBERS = 2

    /**
     * The per-round token ceiling.
     *
     * [MAX_WAKES_PER_ROUND] bounds the NUMBER of turns; it cannot bound their size. A room with a
     * long transcript and three wide-context models can spend six figures of tokens on one user
     * message, and the wake cap would never notice. This is the second axis.
     *
     * It is generous on purpose - it should only ever fire on a runaway, never on an ordinary
     * round - and it stops the round rather than truncating a turn: a half-answer is worse than a
     * missing one, and the strip already reports how many members spoke.
     */
    const val MAX_ROUND_TOKENS = 60_000

    /** The room's roster: the host first, then the participants in the user's own order. */
    fun members(host: Uuid, participants: List<Uuid>): List<Uuid> =
        (listOf(host) + participants).distinct()

    /**
     * Participants that still exist.
     *
     * A deleted assistant stays in `participants` forever: the round cannot wake it (no name, no
     * model), so it is silently skipped, while the settings sheet keeps listing it as a member.
     * The room then claims a size it does not have. Pruning happens on the next round start,
     * because that is the first moment the roster is read anyway.
     */
    fun pruneMembers(host: Uuid, participants: List<Uuid>, names: Map<Uuid, String>): List<Uuid> =
        participants.filter { id -> id != host && names.containsKey(id) }

    /**
     * Whether this conversation gets a round at all.
     *
     * Headless senders are refused here as well as in the caller: cron, Telegram, the browser's
     * mini chat, sub-agents and workflows must keep driving the host with exactly one turn. A
     * scheduled job that fans out to a whole roster spends N times the tokens for an audience of
     * nobody, and there is no UI to stop it.
     */
    fun shouldRun(mode: RoomMode, isHeadless: Boolean, memberCount: Int): Boolean =
        mode.isRoom && !isHeadless && memberCount >= MIN_MEMBERS

    /**
     * The wakes for the first stage of a round.
     *
     * For `host_invites` this only returns the host: whether a second wake happens depends on
     * what the host writes, so [addressedBy] computes it afterwards.
     *
     * @param alreadySpoken members that already took their turn in this round; they are never
     *   woken again, and they shrink the remaining budget.
     * @param recentSpeakers the roster's most recent turns, newest first. Only `open_floor` reads
     *   it: it is the rotation state, derived from the transcript so that no cursor column (and no
     *   migration) is needed to remember who spoke last.
     */
    fun plan(
        userMessage: String,
        mode: RoomMode,
        host: Uuid,
        participants: List<Uuid>,
        names: Map<Uuid, String>,
        alreadySpoken: List<Uuid> = emptyList(),
        recentSpeakers: List<Uuid> = emptyList(),
    ): List<RoomWake> {
        if (!mode.isRoom) return emptyList()
        val roster = members(host, participants)
        // A room needs someone to talk to. With one member this is a 1:1 chat wearing a
        // room's clothes, and the caller falls back to the ordinary turn.
        if (roster.size < MIN_MEMBERS) return emptyList()
        val spoken = alreadySpoken.toSet()
        val budget = (MAX_WAKES_PER_ROUND - alreadySpoken.size).coerceAtLeast(0)
        if (budget == 0) return emptyList()

        val chosen: List<Pair<Uuid, WakeReason>> = when (mode) {
            RoomMode.MENTION -> {
                // "@Vera", and also "Leoni?" or "good night you guys" (the whole roster).
                val mentioned = (
                    RoomMention.parse(userMessage, roster, names) +
                        RoomVocative.addressed(userMessage, roster, names) +
                        (if (RoomVocative.toEveryone(userMessage)) roster else emptyList())
                    ).distinct()
                if (mentioned.isEmpty()) {
                    listOf(host to WakeReason.HOST)
                } else {
                    mentioned.map { it to WakeReason.MENTIONED }
                }
            }

            RoomMode.HOST_INVITES ->
                if (host in spoken) emptyList() else listOf(host to WakeReason.HOST)

            // Rotation, not roster order.
            //
            // `take(budget)` below keeps only three wakes, so the ORDER decided who never spoke:
            // the same first three members answered every round, and a six-seat room was really a
            // three-seat room (the rooms plan of 2026-10-27 promised "every member, capped at 6").
            // Least-recently-spoke first; a member who has never spoken outranks everyone. The sort
            // is stable, so never-spoken members keep the user's own order among themselves.
            RoomMode.OPEN_FLOOR -> {
                val lastSeen = recentSpeakers.withIndex().associate { (index, id) -> id to index }
                roster
                    // Descending: `lastSeen` is a RECENCY index (0 = most recent), so the oldest
                    // turn sorts first and a never-spoken member (MAX_VALUE) sorts ahead of all.
                    .sortedByDescending { member -> lastSeen[member] ?: Int.MAX_VALUE }
                    .map { it to WakeReason.OPEN_FLOOR }
            }

            // Panel: independent stances, then the host reconciles.
            //
            // The host speaks LAST here, the opposite of open_floor, because a synthesis before the
            // stances would anchor every one of them. One wake is reserved for it, so a full room
            // of six seats yields budget-1 stances rather than truncating the summary away.
            RoomMode.PANEL -> {
                val stances = roster
                    .filter { it != host }
                    .sortedByDescending { member ->
                        recentSpeakers.withIndex().associate { (i, id) -> id to i }[member] ?: Int.MAX_VALUE
                    }
                    .take((budget - 1).coerceAtLeast(1))
                    .map { it to WakeReason.PANEL_STANCE }
                stances + (host to WakeReason.PANEL_SYNTHESIS)
            }

            RoomMode.NONE -> emptyList()
        }

        val wakes = chosen
            .filter { (member, _) -> member !in spoken }
            .distinctBy { (member, _) -> member }
            .take(budget)

        // In host_invites the host's turn is only "last" when the round has no budget left for
        // an invitation; otherwise the invited member gets the wrapping-up cue instead.
        val canInviteLater = mode == RoomMode.HOST_INVITES && budget > wakes.size

        return wakes.mapIndexed { index, (member, reason) ->
            val isLast = index == wakes.lastIndex &&
                !(canInviteLater && reason == WakeReason.HOST)
            RoomWake(member = member, isLast = isLast, reason = reason)
        }
    }

    /**
     * The second round, and the only place work can be finished without
     * the user saying anything.
     *
     * It exists because one round cannot both discuss and deliver: a three-wake `open_floor` round
     * spends its whole budget talking. The continuation is paid for only when the board says work
     * is outstanding, it wakes only the owners (never the whole roster), and the CONTROLLER runs it
     * at most once per user message - a member that creates a task while continuing does not get a
     * third round, or a room would never stop.
     *
     * Parked work is a decision, not a task, so a `blocked` row wakes the HOST instead of its owner:
     * the owner already said what it is waiting for, and repeating that is not progress.
     *
     * @param claimed owner + task title for work somebody holds.
     * @param blocked owner + what they are waiting for.
     * @param spokenThisRound members that already took a turn; the host is exempt when work is
     *   parked, because a decision is exactly what the host has not done yet.
     */
    fun planContinuation(
        claimed: List<Pair<Uuid, String>>,
        blocked: List<Pair<Uuid, String>>,
        host: Uuid,
        spokenThisRound: Set<Uuid>,
    ): List<RoomWake> {
        if (claimed.isEmpty() && blocked.isEmpty()) return emptyList()
        val members = buildList {
            if (blocked.isNotEmpty()) add(host to WakeReason.CONTINUED)
            claimed.map { it.first }
                .filter { owner -> owner != host && owner !in spokenThisRound }
                .distinct()
                .forEach { owner -> add(owner to WakeReason.CONTINUED) }
        }.distinctBy { it.first }
            .take(MAX_WAKES_PER_ROUND)
        return members.mapIndexed { index, (member, reason) ->
            RoomWake(member = member, isLast = index == members.lastIndex, reason = reason)
        }
    }

    /**
     * The second stage of any round: the first member the SPEAKER names in its own reply.
     *
     * This used to be `invite()`, gated on `host_invites` and on the
     * speaker being the host. The parser was always generic; only the gate was narrow, so a member
     * could not hand a point to a peer and a peer could not answer back. Any speaker may now
     * address any member, and `host_invites` keeps its own reason ([WakeReason.INVITED]) so the
     * transcript and the strip can still tell the host's hand-off apart from a peer's.
     *
     * Returns null when the budget is spent, or when the speaker named nobody new (naming itself or
     * an already-woken member is not an address).
     */
    fun addressedBy(
        speakerReply: String,
        mode: RoomMode,
        speaker: Uuid,
        host: Uuid,
        participants: List<Uuid>,
        names: Map<Uuid, String>,
        alreadySpoken: List<Uuid>,
    ): RoomWake? {
        if (alreadySpoken.size >= MAX_WAKES_PER_ROUND) return null
        val roster = members(host, participants)
        // "@Coder", or a bare name that asks something ("Leonie, what do you think?").
        val addressed = (RoomMention.parse(speakerReply, roster, names) + RoomHop.askedByName(speakerReply, speaker, roster, names).map { it.target })
            .firstOrNull { it != speaker && it !in alreadySpoken }
            ?: return null
        val reason = if (mode == RoomMode.HOST_INVITES && speaker == host) {
            WakeReason.INVITED
        } else {
            WakeReason.ADDRESSED
        }
        // The closing cue belongs to the round's final wake, not to every address: with a slot
        // still in hand an addressed peer is opening a conversation, not closing one. In
        // `host_invites` the host's hand-off IS the mode's closing move (host + one, by contract),
        // so it carries the cue even when the cap would allow a third turn.
        val isLast = (mode == RoomMode.HOST_INVITES && speaker == host) ||
            alreadySpoken.size + 1 >= MAX_WAKES_PER_ROUND
        return RoomWake(member = addressed, isLast = isLast, reason = reason, addressedBy = speaker)
    }
}
