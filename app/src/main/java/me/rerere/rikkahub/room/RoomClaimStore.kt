package me.rerere.rikkahub.room

import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.dao.RoomClaimDao
import me.rerere.rikkahub.data.db.entity.RoomClaimEntity
import kotlin.uuid.Uuid

/**
 * C3 - the room's claims list: claims with their author and source, who backs or disputes them,
 * and decisions. Free text is cut to size rather than refused, like the task board.
 */
class RoomClaimStore(
    private val dao: RoomClaimDao,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { Uuid.random().toString() },
) {

    fun claims(conversationId: String): Flow<List<RoomClaimEntity>> = dao.claimsFlow(conversationId)

    suspend fun read(conversationId: String): List<RoomClaimEntity> = dao.claimsOnce(conversationId)

    /** The full id for a short one ("a1b2c3") that matches exactly one row; else as written. */
    suspend fun resolveId(conversationId: String, raw: String): String {
        val written = raw.trim()
        val key = written.removePrefix("#").replace("-", "").lowercase()
        if (key.length < 4 || key.length >= 32) return written
        val matches = read(conversationId).filter { it.id.replace("-", "").lowercase().startsWith(key) }
        return if (matches.size == 1) matches[0].id else written
    }

    /** A claim (or, with [decision], a decision); null when blank or the list is full. */
    suspend fun add(
        conversationId: String,
        member: String,
        text: String,
        source: String?,
        decision: Boolean,
    ): String? {
        val clean = text.trim().replace(Regex("\\s+"), " ").take(TEXT_MAX)
        if (clean.isEmpty()) return null
        if (read(conversationId).count { it.status != RoomClaimEntity.Status.WITHDRAWN.wire } >= MAX_LIVE) return null
        val now = nowMs()
        val id = newId()
        dao.insert(
            RoomClaimEntity(
                id = id,
                conversationId = conversationId,
                kind = if (decision) RoomClaimEntity.KIND_DECISION else RoomClaimEntity.KIND_CLAIM,
                text = clean,
                author = member,
                source = source?.trim()?.take(SOURCE_MAX)?.takeIf { it.isNotEmpty() },
                status = if (decision) RoomClaimEntity.Status.DECIDED.wire else RoomClaimEntity.Status.STATED.wire,
                createdAtMs = now,
                updatedAtMs = now,
            ),
        )
        return id
    }

    suspend fun back(conversationId: String, id: String, member: String): Boolean =
        dao.back(id, conversationId, member, nowMs()) == 1

    suspend fun dispute(conversationId: String, id: String, member: String, reason: String): Boolean =
        dao.dispute(id, conversationId, member, reason.trim().take(REASON_MAX), nowMs()) == 1

    /** [member] null = the owner, from the room sheet. */
    suspend fun withdraw(conversationId: String, id: String, member: String?): Boolean =
        dao.withdraw(id, conversationId, member, nowMs()) == 1

    companion object {
        const val TEXT_MAX = 240
        const val SOURCE_MAX = 160
        const val REASON_MAX = 200
        /** Live rows a room may hold: a list that grows without one becomes the cue's biggest part. */
        const val MAX_LIVE = 40
    }
}

/** C3 - the claims list as a member's cue shows it. */
object RoomClaims {

    const val CUE_ROWS = 8
    private const val NOTE_MAX = 100

    private val ORDER = listOf(
        RoomClaimEntity.Status.DECIDED.wire,
        RoomClaimEntity.Status.DISPUTED.wire,
        RoomClaimEntity.Status.BACKED.wire,
        RoomClaimEntity.Status.STATED.wire,
    )

    /**
     * Whether a claim is still open (stated, or disputed): only then do the claims keep the board
     * rules in the members' shared rules. Decided and backed claims are settled; they still ride
     * the cue ([renderForCue]).
     */
    fun open(claims: List<RoomClaimEntity>): Boolean = claims.any {
        it.status == RoomClaimEntity.Status.STATED.wire || it.status == RoomClaimEntity.Status.DISPUTED.wire
    }

    /** Decisions first, then disputes, then the rest, each with its id; blank when there are none. */
    fun renderForCue(
        claims: List<RoomClaimEntity>,
        names: Map<String, String>,
        maxRows: Int = CUE_ROWS,
    ): String {
        val live = claims.filter { it.status in ORDER }
        if (live.isEmpty()) return ""
        val rows = live.sortedWith(compareBy<RoomClaimEntity> { ORDER.indexOf(it.status) }.thenByDescending { it.updatedAtMs })
            .take(maxRows)
        fun name(id: String?) = id?.let { names[it] } ?: "a member"
        return buildString {
            rows.forEach { claim ->
                append("- [").append(claim.status).append("] ").append(claim.text)
                val notes = listOfNotNull(
                    name(claim.author),
                    claim.source?.let { "source: ${it.take(NOTE_MAX)}" },
                    claim.backedBy?.split(',')?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() }
                        ?.joinToString(", ") { name(it) }?.let { "backed by $it" },
                    claim.dispute?.takeIf { claim.status == RoomClaimEntity.Status.DISPUTED.wire }
                        ?.let { "${name(claim.disputedBy)} disputes: ${it.take(NOTE_MAX)}" },
                )
                append(" (").append(notes.joinToString("; ")).append(')')
                append(" claim_id=").append(RoomTaskFlow.shortId(claim.id))
                appendLine()
            }
            if (live.size > rows.size) appendLine("+${live.size - rows.size} more: room_board shows all")
        }.trimEnd()
    }
}
