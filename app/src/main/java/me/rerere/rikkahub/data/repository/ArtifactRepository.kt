package me.rerere.rikkahub.data.repository

import me.rerere.common.crypto.sha256Hex
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.dao.ArtifactDAO
import me.rerere.rikkahub.data.db.dao.ArtifactSummary
import me.rerere.rikkahub.data.db.entity.ArtifactEntity
import me.rerere.rikkahub.utils.escapeLikeWildcards
import kotlin.uuid.Uuid

/**
 * Artifacts round - persistence for user-saved HTML/SVG documents (the gallery's store).
 *
 * Saving is hash-deduplicated: saving the same document twice bumps `updated_at` on the
 * existing row (keeping its pin and any rename) instead of creating a duplicate. Content
 * lives in the DB, so the database-file backup carries artifacts without extra plumbing.
 */
class ArtifactRepository(
    private val dao: ArtifactDAO,
) {
    fun listAll(): Flow<List<ArtifactEntity>> = dao.listAll()

    /** Gallery feed: chain heads only (latest revision of each document). */
    fun listHeads(): Flow<List<ArtifactEntity>> = dao.listHeads()

    /** Perf round - gallery feed without the content column (card metadata + size only). */
    fun listHeadsSummaries(): Flow<List<ArtifactSummary>> = dao.listHeadsSummaries()

    /** Search arm - title/kind/source match for the unified search page (escaped LIKE). */
    suspend fun searchSummaries(query: String, limit: Int = 30): List<ArtifactSummary> =
        dao.searchSummaries(escapeLikeWildcards(query), limit)

    /** SOTA plan 3.1 - artifacts created inside one conversation (newest first). */
    fun listForConversation(conversationId: String, limit: Int = 20): Flow<List<ArtifactEntity>> =
        dao.listForConversation(conversationId, limit)

    /** Walk the revision chain from [id] towards the first revision (newest first). */
    suspend fun chainOf(id: String): List<ArtifactEntity> {
        val out = ArrayList<ArtifactEntity>()
        // Cycle-safe via a visited set instead of an arbitrary 64-hop cap
        // (a >64-revision chain used to truncate silently).
        val seen = HashSet<String>()
        var current = dao.getById(id)
        while (current != null && seen.add(current.id)) {
            out += current
            current = current.parentId?.let { dao.getById(it) }
        }
        return out
    }

    suspend fun getById(id: String): ArtifactEntity? = dao.getById(id)

    /** U5 - the newest version of [id]'s chain (what a pinned shortcut opens); [id] itself when it has none. */
    suspend fun newestOf(id: String): ArtifactEntity? {
        val artifact = dao.getById(id) ?: return null
        val key = artifact.chainKey ?: return artifact
        return dao.findHeadByChainKey(key, artifact.source) ?: artifact
    }

    /** The row holding [content], if it was saved before (hash-deduped lookup). */
    suspend fun findByContent(content: String): ArtifactEntity? = dao.getByHash(sha256Hex(content))

    /**
     * Save [content] as an artifact. Re-saving identical content keeps the existing row's
     * id, title and pin (only `updated_at` moves); a new document inserts a fresh row.
     */
    suspend fun save(
        kind: String,
        content: String,
        source: String,
        conversationId: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): ArtifactEntity {
        val hash = sha256Hex(content)
        val latestByHash = dao.getByHash(hash)
        val title = deriveArtifactTitle(kind, content)
        // Head lookup keys on the STABLE chain key (== the derived title of
        // the chain's first save), not the mutable display title: renaming a saved
        // artifact used to fork the family on the next save (derive() re-derived the
        // ORIGINAL title and missed the renamed head).
        val head = if (title.isNotBlank()) dao.findHeadByChainKey(title, source) else null
        val plan = planSave(
            hash = hash,
            latestByHash = latestByHash,
            latestByHashIsHead = latestByHash != null && dao.isHead(latestByHash.id),
            headForTitle = head,
        )
        val entity = when (plan) {
            is SavePlan.Bump -> {
                // Re-saving the current revision (or identical content): bump in place.
                (latestByHash?.takeIf { it.id == plan.id } ?: head!!).copy(updatedAt = nowMs)
            }
            is SavePlan.Insert -> ArtifactEntity(
                id = Uuid.random().toString(),
                title = title,
                kind = kind,
                content = content,
                contentHash = hash,
                source = source,
                conversationId = conversationId,
                pinned = false,
                parentId = plan.parentId,
                chainKey = head?.chainKey ?: title,
                version = plan.version,
                createdAt = nowMs,
                updatedAt = nowMs,
            )
        }
        dao.upsert(entity)
        return entity
    }

    /**
     * Saves [content] as the next version of [parentId]'s chain. Unlike [save], the chain, the
     * title (renames included), kind, source and chat come from the chain itself, so an edit
     * that changes the document's <title> still lands in the same history. Content identical
     * to the newest version saves nothing and returns that version.
     */
    suspend fun saveRevision(parentId: String, content: String, nowMs: Long = System.currentTimeMillis()): ArtifactEntity? {
        val parent = dao.getById(parentId) ?: return null
        val head = parent.chainKey?.let { dao.findHeadByChainKey(it, parent.source) } ?: parent
        val hash = sha256Hex(content)
        if (!planRevision(head.contentHash, hash)) return head
        val entity = head.copy(
            id = Uuid.random().toString(),
            content = content,
            contentHash = hash,
            parentId = head.id,
            version = head.version + 1,
            pinned = false,
            createdAt = nowMs,
            updatedAt = nowMs,
        )
        dao.upsert(entity)
        return entity
    }

    suspend fun setPinned(id: String, pinned: Boolean, nowMs: Long = System.currentTimeMillis()): Boolean =
        dao.setPinned(id, pinned, nowMs) > 0

    suspend fun rename(id: String, title: String, nowMs: Long = System.currentTimeMillis()): Boolean =
        dao.rename(id, title, nowMs) > 0

    suspend fun delete(id: String): Boolean = dao.deleteById(id) > 0

    /**
     * Restore a previously captured chain (undo of [delete]): rows are re-inserted
     * verbatim - ids, versions, parent links and timestamps - so the gallery state comes
     * back exactly as it was.
     */
    suspend fun restoreChain(rows: List<ArtifactEntity>) {
        if (rows.isNotEmpty()) dao.upsertAll(rows)
    }
}

/**
 * Artifacts v2 - what a save is going to do, decided purely so chains are unit-testable:
 * - the document already matches the latest revision -> bump it in place;
 * - a different document with the same title+source -> insert a new revision of the chain;
 * - otherwise -> insert a fresh, first revision.
 */
internal sealed interface SavePlan {
    data class Bump(val id: String) : SavePlan
    data class Insert(val parentId: String?, val version: Int) : SavePlan
}

/** Whether an edit makes a new version: only when the content differs from the newest one. */
internal fun planRevision(headHash: String, newHash: String): Boolean = headHash != newHash

internal fun planSave(
    hash: String,
    latestByHash: ArtifactEntity?,
    latestByHashIsHead: Boolean,
    headForTitle: ArtifactEntity?,
): SavePlan = when {
    latestByHash != null && latestByHashIsHead -> SavePlan.Bump(latestByHash.id)
    headForTitle != null && headForTitle.contentHash == hash -> SavePlan.Bump(headForTitle.id)
    else -> SavePlan.Insert(
        parentId = headForTitle?.id,
        version = (headForTitle?.version ?: 0) + 1,
    )
}

/** Best-effort human title: the document's <title>, collapsed and capped; "" when absent. */
internal fun deriveArtifactTitle(kind: String, content: String): String {
    val title = TITLE_REGEX.find(content)
        ?.groupValues?.getOrNull(1)
        ?.replace(Regex("\\s+"), " ")
        ?.trim()
        .orEmpty()
    return title.take(80)
}

private val TITLE_REGEX = Regex(
    "<title[^>]*>(.*?)</title>",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
)
