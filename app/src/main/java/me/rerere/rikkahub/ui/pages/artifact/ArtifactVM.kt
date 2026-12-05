package me.rerere.rikkahub.ui.pages.artifact

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.db.dao.ArtifactSummary
import me.rerere.rikkahub.data.db.entity.ArtifactEntity
import me.rerere.rikkahub.data.repository.ArtifactRepository

/**
 * Artifacts round - backs the gallery: the saved-artifact list (pinned first) plus the
 * pin / rename / delete actions.
 */
class ArtifactVM(
    private val artifactRepository: ArtifactRepository,
) : ViewModel() {
    /** Perf round - summaries: the gallery no longer keeps every document body in memory. */
    val artifacts = artifactRepository.listHeadsSummaries()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Full row on demand - open/share fetch the content only when needed. */
    suspend fun getById(id: String): ArtifactEntity? = artifactRepository.getById(id)

    fun setPinned(id: String, pinned: Boolean) {
        viewModelScope.launch { artifactRepository.setPinned(id, pinned) }
    }

    fun rename(id: String, title: String, onResult: (Throwable?) -> Unit = {}) {
        viewModelScope.launch {
            onResult(runCatching { artifactRepository.rename(id, title) }.exceptionOrNull())
        }
    }

    /**
     * Delete with an undo contract: the full revision chain is captured before the row
     * goes away and handed back so the caller can offer "Undo" (re-inserts the chain).
     */
    fun delete(id: String, onResult: (List<ArtifactEntity>?, Throwable?) -> Unit) {
        viewModelScope.launch {
            try {
                val chain = artifactRepository.chainOf(id)
                if (chain.isEmpty()) {
                    onResult(null, IllegalStateException("not_found"))
                } else {
                    // Delete the WHOLE chain: "delete permanently" must not leave the
                    // previous revision resurrecting as a new head in the gallery.
                    chain.forEach { artifactRepository.delete(it.id) }
                    onResult(chain, null)
                }
            } catch (t: Throwable) {
                onResult(null, t)
            }
        }
    }

    /** Undo of [delete]: re-inserts the previously captured chain verbatim. */
    fun restoreChain(rows: List<ArtifactEntity>) {
        viewModelScope.launch { artifactRepository.restoreChain(rows) }
    }

    /**
     * Delete every unpinned document (whole chains, versions included).
     * Returns the captured rows so the caller can offer one Undo for the batch.
     */
    suspend fun deleteAllUnpinned(): List<ArtifactEntity> {
        val unpinnedHeads = artifactRepository.listHeadsSummaries().first().filter { !it.pinned }
        val captured = mutableListOf<ArtifactEntity>()
        for (head in unpinnedHeads) {
            val chain = artifactRepository.chainOf(head.id)
            chain.forEach { artifactRepository.delete(it.id) }
            captured += chain
        }
        return captured
    }

    /** Revision chain of [id], newest first (for the version-history dialog). */
    suspend fun chainOf(id: String): List<me.rerere.rikkahub.data.db.entity.ArtifactEntity> =
        artifactRepository.chainOf(id)

    /** Restore an older revision: re-saving its content chains a new head from it. */
    fun restore(entity: me.rerere.rikkahub.data.db.entity.ArtifactEntity) {
        viewModelScope.launch {
            artifactRepository.save(
                kind = entity.kind,
                content = entity.content,
                source = entity.source,
                // Restoring a revision keeps the artifact's own
                // conversation: a copy that lost it would be invisible in the very list it came
                // from.
                conversationId = entity.conversationId,
            )
        }
    }
}
